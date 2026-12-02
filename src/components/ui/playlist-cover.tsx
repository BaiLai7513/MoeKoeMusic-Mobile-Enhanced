import { useEffect, useState } from 'react';

import { Artwork } from '@/components/ui/artwork';
import { fetchPlaylistCover } from '@/features/playlist/playlist-api';

/**
 * 歌单封面：服务端没给 `pic` 时，用**第一首歌的专辑封面**兜底。
 *
 * 背景：自己新建的歌单，服务端返回的 `pic` 是空的，要等官方客户端打开一次才会生成
 * 默认封面；在那之前列表里只有一张灰音符图，看起来就是「封面没加载出来」。
 *
 * ## 缓存策略（这里踩过一次坑）
 *
 * 取不到封面（歌单还是空的）时**不能**把 `null` 长期缓存 —— 那样等用户加完歌，
 * 卡片仍然显示旧结果，只有重启 App 清掉内存缓存才会更新（用户的实际反馈就是这样）。
 * 现在的规则：
 * - 成功拿到封面 → 长期缓存（同一首歌的封面不会变）；
 * - 没取到 → 只做 60 秒冷却，避免每次渲染都打接口，但过一会儿或加歌后会重新取；
 * - `addToPlaylist` 成功后调用 [invalidatePlaylistCover] 主动失效，立刻重新取。
 */

const coverCache = new Map<string, string>();
const cooldownUntil = new Map<string, number>();
const inflight = new Map<string, Promise<string | null>>();
/** 失效通知：让已经挂载的卡片重新走一次请求。 */
const listeners = new Set<() => void>();

/** 没取到封面时的冷却时间：足够避免抖动，又不至于让封面「永远不出现」。 */
const NEGATIVE_COOLDOWN_MS = 60 * 1000;

/**
 * 让某个歌单的封面缓存失效（不传 = 全部失效）。
 *
 * 加歌、删歌之后调用：封面可能从「没有」变成「第一首歌的专辑封面」。
 */
export function invalidatePlaylistCover(gid?: string): void {
  if (gid) {
    coverCache.delete(gid);
    cooldownUntil.delete(gid);
  } else {
    coverCache.clear();
    cooldownUntil.clear();
  }
  for (const listener of listeners) {
    try {
      listener();
    } catch {
      // 单个订阅者异常不影响其它卡片
    }
  }
}

/**
 * 直接把已知的封面写进缓存。
 *
 * 用途：刚把一个空歌单填上第一批歌时，我们手里已经有那首歌的封面 URL，
 * 没必要再为它发一次「取首曲」请求 —— 立即显示，随后再按需刷新。
 */
export function primePlaylistCover(gid: string, cover: string): void {
  if (!gid || !cover) {
    return;
  }
  coverCache.set(gid, cover);
  cooldownUntil.delete(gid);
  for (const listener of listeners) {
    try {
      listener();
    } catch {
      // 同上：单个订阅者异常不影响其它卡片
    }
  }
}

/** 订阅失效通知，返回一个随失效自增的版本号（放进 effect 依赖里即可触发重取）。 */function useCoverVersion(): number {
  const [version, setVersion] = useState(0);
  useEffect(() => {
    const listener = () => setVersion((current) => current + 1);
    listeners.add(listener);
    return () => {
      listeners.delete(listener);
    };
  }, []);
  return version;
}

export function PlaylistCover({
  gid,
  name,
  uri,
  size = 46,
  radius = 12,
}: {
  gid: string;
  name: string;
  uri: string | null | undefined;
  size?: number;
  radius?: number;
}) {
  const [resolved, setResolved] = useState<string | null>(() => uri || coverCache.get(gid) || null);
  const version = useCoverVersion();

  useEffect(() => {
    if (uri) {
      setResolved(uri);
      return;
    }

    const cached = coverCache.get(gid);
    if (cached) {
      setResolved(cached);
      return;
    }

    // 刚失败过：先显示占位，冷却结束后的下一次渲染/失效再重试
    const until = cooldownUntil.get(gid) ?? 0;
    if (until > Date.now()) {
      return;
    }

    let alive = true;
    let task = inflight.get(gid);
    if (!task) {
      task = fetchPlaylistCover(gid);
      inflight.set(gid, task);
    }

    void task
      .then((cover) => {
        inflight.delete(gid);
        if (cover) {
          coverCache.set(gid, cover);
          if (alive) {
            setResolved(cover);
          }
          return;
        }
        // 没取到：只做短期冷却，绝不长期缓存 null（否则加完歌也不会更新）
        cooldownUntil.set(gid, Date.now() + NEGATIVE_COOLDOWN_MS);
      })
      .catch(() => {
        inflight.delete(gid);
      });

    return () => {
      alive = false;
    };
  }, [gid, uri, version]);

  return (
    <Artwork uri={resolved ?? uri ?? undefined} size={size} radius={radius} fallbackLabel={name} />
  );
}
