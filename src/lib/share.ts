import { NativeModules, Platform, Share } from 'react-native';

import type { PlayerTrack } from '@/features/player/types';

type NativeShareBridge = {
  /** 原生分享（Intent.ACTION_SEND chooser）；成功回 true。 */
  openShare?: (hash: string, title: string, artist: string) => Promise<boolean>;
};

/** 分享链接口径与桌面版一致(music.moekoe.cn 的 H5 播放页)。 */
export async function shareTrack(track: PlayerTrack): Promise<boolean> {
  // 优先走原生分享（MoeKoeLibrary.openShare）：系统分享面板由原生侧直接拉起，
  // 不依赖 RN Share；原生模块不可用、返回非 true 或抛错时回退现有 RN Share。
  if (Platform.OS === 'android') {
    try {
      const bridge = NativeModules.MoeKoeLibrary as NativeShareBridge | undefined;
      if ((await bridge?.openShare?.(track.hash, track.title, track.artist)) === true) {
        return true;
      }
    } catch {
      // 原生分享失败：继续走下面的 RN Share 回退。
    }
  }

  const url = `https://music.moekoe.cn/share/?hash=${track.hash}`;
  const message = `分享歌曲《${track.artist} - ${track.title}》,快来听听吧! ${url}`;

  try {
    const result = await Share.share({ message }, { dialogTitle: '分享歌曲' });
    return result.action !== Share.dismissedAction;
  } catch {
    return false;
  }
}
