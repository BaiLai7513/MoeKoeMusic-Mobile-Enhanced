import { Ionicons } from '@expo/vector-icons';
import { Image } from 'expo-image';
import { LinearGradient } from 'expo-linear-gradient';
import { useEffect, useState } from 'react';
import { StyleSheet, Text, View } from 'react-native';

import { usePalette } from '@/hooks/use-palette';

type ArtworkProps = {
  uri: string | null | undefined;
  /** 固定边长；不传则铺满父容器（正方形）。 */
  size?: number;
  radius?: number;
  circle?: boolean;
  /**
   * 没有封面时用来生成占位封面的文字（一般传歌单/专辑名）。
   *
   * 为什么需要：新建的歌单服务端 `pic` 是空的，要等官方客户端打开一次才会生成默认封面；
   * 在这之前列表里只显示一张灰色音符图，看起来就像「封面没加载出来」。用名称首字 +
   * 由名称派生的渐变色，至少是一个稳定、可辨识、看起来是有意设计的封面。
   */
  fallbackLabel?: string;
  /**
   * 图片**加载失败**时的兜底地址（一般传所在歌单/专辑的封面）。
   *
   * 与 `fallbackLabel` 的区别：那个是「根本没有 URL」，这个是「URL 有但打不开」。
   * 酷狗对少数曲目会返回一个 404 的封面地址（官方客户端刷新后才修好），
   * 不兜底的话列表里就是一块灰。
   */
  fallbackUri?: string | null;
};

/** 从名称派生一对渐变色：同一个名字永远得到同一个封面，不随渲染顺序变化。 */
function gradientFor(name: string, palette: { placeholderStart: string; placeholderEnd: string }) {
  const seed = Array.from(name).reduce((acc, char) => (acc * 31 + char.charCodeAt(0)) % 360, 7);
  // 只做轻微色相偏移，仍然落在主题的占位色系里，不刺眼
  const tint = (color: string, shift: number) => {
    const hex = color.replace('#', '');
    if (hex.length !== 6) {
      return color;
    }
    const r = Math.min(255, Math.max(0, parseInt(hex.slice(0, 2), 16) + shift));
    const g = Math.min(255, Math.max(0, parseInt(hex.slice(2, 4), 16) + shift));
    const b = Math.min(255, Math.max(0, parseInt(hex.slice(4, 6), 16) + shift));
    return `#${[r, g, b].map((v) => v.toString(16).padStart(2, '0')).join('')}`;
  };
  const shift = Math.round((seed / 360) * 40) - 20;
  return [tint(palette.placeholderStart, shift), tint(palette.placeholderEnd, shift)] as const;
}

export function Artwork({
  uri,
  size,
  radius = 14,
  circle = false,
  fallbackLabel,
  fallbackUri,
}: ArtworkProps) {
  const palette = usePalette();
  const [failed, setFailed] = useState(false);

  // 换了地址就重置失败标记，否则同一张卡片换歌后永远停在兜底图上
  useEffect(() => {
    setFailed(false);
  }, [uri]);

  const resolvedUri = failed && fallbackUri ? fallbackUri : uri;
  const frameStyle = size
    ? { width: size, height: size, borderRadius: circle ? size / 2 : radius }
    : { width: '100%' as const, aspectRatio: 1, borderRadius: radius };
  const iconSize = size ? Math.max(16, Math.round(size * 0.38)) : 34;

  if (!resolvedUri) {
    const label = (fallbackLabel ?? '').trim();
    const initial = label ? Array.from(label)[0] : '';
    return (
      <LinearGradient
        colors={
          label
            ? gradientFor(label, palette)
            : [palette.placeholderStart, palette.placeholderEnd]
        }
        start={{ x: 0, y: 0 }}
        end={{ x: 1, y: 1 }}
        style={[styles.placeholder, frameStyle]}>
        {initial ? (
          <Text style={[styles.initial, { color: palette.textSecondary, fontSize: iconSize }]}>
            {initial}
          </Text>
        ) : (
          <Ionicons name="musical-notes" size={iconSize} color={palette.textTertiary} />
        )}

      </LinearGradient>
    );
  }

  return (
    <View style={[styles.frame, frameStyle, { backgroundColor: palette.cardAlt }]}>
      {/*
       * 占位层是"常驻垫底"，不是加载失败的兜底。
       * 原因：切歌瞬间新封面还没进到原生 view，而 expo-image 的淡入是从 alpha=0 开始的，
       * 中间那几帧如果底下什么都没有，就会看到一圈空白 —— 用户对这种现象的描述就是
       * 「卡片没渲染出来」。垫一层和"无封面"时同样的渐变+音符，任何时刻都有东西可看，
       * 也顺便让"正在换封面"和"没封面"两种状态长得一致。
       */}
      <LinearGradient
        colors={[palette.placeholderStart, palette.placeholderEnd]}
        start={{ x: 0, y: 0 }}
        end={{ x: 1, y: 1 }}
        style={[styles.placeholder, StyleSheet.absoluteFill]}>
        <Ionicons name="musical-notes" size={iconSize} color={palette.textTertiary} />
      </LinearGradient>
      <Image
        /*
         * key 必须跟着 uri 变：Android 上 expo-image 换 source 时如果间隔小于 transition
         * 时长，前一次淡出动画会被打断，而它的清理回调（57.0.1 里仍是 withEndAction，
         * 被 cancel 时不会执行）跑不到，内部那两个 Glide target 就回收不了；
         * 两个 target 都卡在 isUsed 之后，这个原生 image view 会一直画不出新图
         * （现象：控件还在、动画还在转，封面永远是空的，只有整个 view 重挂载才恢复）。
         * 官方记录：expo/expo#46703（修复 PR #49283 已进主线，但 57.0.1 尚未包含）。
         * 给原生 view 一个随 uri 变化的 key = 每次换封面都换一个干净的原生 view，
         * 坏状态最多影响一次切换、不会在长驻实例（比如迷你播放条）上累积；
         * transition 保留，新封面该淡入还是淡入。
         */
        key={resolvedUri}
        source={{ uri: resolvedUri as string }}
        style={StyleSheet.absoluteFill}
        contentFit="cover"
        /*
         * 加载失败（酷狗偶尔给 404 的封面地址）→ 换用 fallbackUri（所属歌单/专辑封面）。
         * 只在「当前用的不是兜底图」时切一次，避免兜底图也坏时来回抖动。
         */
        onError={(event) => {
          /*
           * 诊断日志：只打末尾一段，避免把整条签名 URL 写进日志。
           * 排查「歌单里部分封面是灰的」时，看到底是 URL 打不开、还是兜底图也打不开、
           * 还是压根没走到这里（说明图片其实"加载成功"了，只是服务端给的就是灰图）。
           */
          console.warn(
            '[artwork] 封面加载失败:',
            String(resolvedUri).slice(-64),
            `fallback=${fallbackUri ? '有' : '无'}`,
            JSON.stringify(event ?? {})
          );
          if (!failed && fallbackUri && fallbackUri !== uri) {
            setFailed(true);
          }
        }}
        /*
         * 显式声明缓存策略，不要依赖默认值。
         * memory-disk = 内存 + 磁盘两级缓存，封面下载一次后断网仍能显示。
         * 专辑封面在列表里会大量重复出现，磁盘缓存对离线和流量都有明显收益。
         */
        cachePolicy="memory-disk"
        transition={200}
      />
    </View>
  );
}

const styles = StyleSheet.create({
  frame: {
    overflow: 'hidden',
  },
  placeholder: {
    alignItems: 'center',
    justifyContent: 'center',
    overflow: 'hidden',
  },
  /** 无封面时用歌单名首字代替音符图标：更像「一张封面」而不是加载失败。 */
  initial: {
    fontWeight: '700',
  },
});
