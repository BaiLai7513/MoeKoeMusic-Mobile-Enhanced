import { Ionicons } from '@expo/vector-icons';
import { memo } from 'react';
import { Text, XStack, YStack } from 'tamagui';

import { Artwork } from '@/components/ui/artwork';
import type { PlayerTrack } from '@/features/player/types';
import { usePalette } from '@/hooks/use-palette';
import { formatClock } from '@/lib/format';

type SongListItemProps = {
  track: PlayerTrack;
  active?: boolean;
  rank?: number;
  onPress: () => void;
  /** 打开歌曲操作面板(收藏/分享等);同时作为长按行为。 */
  onMore?: () => void;
  /**
   * 歌曲自己没有封面时的兜底图（一般传所在歌单/专辑的封面）。
   *
   * 为什么需要：酷狗返回的曲目里，少数歌（多为其他来源加入歌单的）`cover` 字段是空的，
   * 列表里就是一块灰色占位；用所属集合的封面兜底，视觉上连贯得多。
   */
  fallbackCover?: string | null;
  /**
   * 多选模式：进入后点击整行是「勾选/取消」而不是播放，
   * 右侧的时长与 ⋮ 按钮也会换成勾选框。
   */
  selectMode?: boolean;
  /** 当前是否被勾选（仅多选模式有意义）。 */
  selected?: boolean;
  /** 多选模式下点击整行的回调。 */
  onToggleSelect?: () => void;
};

export const SongListItem = memo(function SongListItem({
  track,
  active = false,
  rank,
  onPress,
  onMore,
  fallbackCover,
  selectMode = false,
  selected = false,
  onToggleSelect,
}: SongListItemProps) {
  const palette = usePalette();

  return (
    <XStack
      alignItems="center"
      gap="$3"
      paddingHorizontal="$3"
      paddingVertical={10}
      borderRadius={16}
      backgroundColor={
        selectMode && selected
          ? palette.accentSoft
          : active && !selectMode
            ? palette.accentSoft
            : 'transparent'
      }
      transition="quickest"
      pressStyle={{ opacity: 0.65, scale: 0.985 }}
      onPress={selectMode ? onToggleSelect : onPress}
      onLongPress={selectMode ? undefined : onMore}>
      {typeof rank === 'number' ? (
        <Text
          /*
           * 序号列必须永远是**一行**：三位数（100+）在 15 号字下比 26 还宽，
           * 会被折成两行，列表看起来就忽高忽低。固定宽度 34 + 不换行，
           * 三位数再缩一号字，保证「100」「101」…都排在同一行里。
           */
          width={34}
          textAlign="center"
          numberOfLines={1}
          /* 序号统一用次要文字色：前三名也上强调色会让列表看起来颜色杂乱 */
          color={palette.textTertiary}
          fontSize={rank >= 100 ? 12.5 : 15}
          fontWeight="700">
          {String(rank).padStart(2, '0')}
        </Text>
      ) : null}

      <Artwork
        uri={track.coverUrl ?? fallbackCover}
        fallbackUri={fallbackCover}
        size={48}
        radius={12}
      />

      <YStack flex={1} gap={3}>
        <XStack alignItems="center" gap={6}>
          <Text
            flexShrink={1}
            color={active && !selectMode ? palette.accent : palette.text}
            fontSize={15}
            fontWeight="600"
            numberOfLines={1}>
            {track.title}
          </Text>
          {track.quality ? (
            <Text
              color={track.quality === 'sq' ? palette.vip : palette.textTertiary}
              borderWidth={1}
              borderColor={track.quality === 'sq' ? palette.vip : palette.textTertiary}
              opacity={track.quality === 'sq' ? 1 : 0.85}
              fontSize={8.5}
              fontWeight="800"
              paddingHorizontal={4}
              paddingVertical={1}
              borderRadius={4}
              overflow="hidden">
              {track.quality.toUpperCase()}
            </Text>
          ) : null}
          {track.vip ? (
            <Text
              color={palette.vip}
              backgroundColor={palette.vipSoft}
              fontSize={9.5}
              fontWeight="800"
              paddingHorizontal={5}
              paddingVertical={1.5}
              borderRadius={5}
              overflow="hidden">
              VIP
            </Text>
          ) : null}
        </XStack>
        <Text color={palette.textSecondary} fontSize={12.5} numberOfLines={1}>
          {track.artist || '未知歌手'}
          {track.album ? ` · ${track.album}` : ''}
        </Text>
      </YStack>

      {selectMode ? (
        <XStack width={30} height={34} alignItems="center" justifyContent="center">
          <Ionicons
            name={selected ? 'checkmark-circle' : 'ellipse-outline'}
            size={22}
            color={selected ? palette.accent : palette.textTertiary}
          />
        </XStack>
      ) : (
        <>
          {active ? (
            <Ionicons name="pulse" size={18} color={palette.accent} />
          ) : track.durationMs ? (
            <Text color={palette.textTertiary} fontSize={12} fontVariant={['tabular-nums']}>
              {formatClock(track.durationMs)}
            </Text>
          ) : null}

          {onMore ? (
            <XStack
              width={30}
              height={34}
              marginLeft={-6}
              alignItems="center"
              justifyContent="center"
              transition="quickest"
              pressStyle={{ opacity: 0.5, scale: 0.9 }}
              onPress={(event) => {
                event.stopPropagation();
                onMore();
              }}>
              <Ionicons name="ellipsis-vertical" size={16} color={palette.textTertiary} />
            </XStack>
          ) : null}
        </>
      )}
    </XStack>
  );
});
