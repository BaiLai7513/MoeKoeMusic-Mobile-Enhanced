import {
  DeviceEventEmitter,
  NativeModules,
  PermissionsAndroid,
  Platform,
  type EmitterSubscription,
} from 'react-native';

import { sizedImage } from '@/lib/format';

import type { PlayerTrack } from './types';

/**
 * 原生播放器的 JS 门面（对应改造清单 §2.1 的 PlayerManager）。
 *
 * 职责边界：
 * - Media3 持有可播队列、循环和随机顺序；JS 提供元数据、直链及业务事件。
 * - 进度（position）刻意不走事件推送，而是 JS 在前台播放中按需 `getNativeState()` 轮询，
 *   避免高频过桥、也避免退到后台后白耗电。
 *
 * ## 稳定性约定（重要）
 *
 * 只有 [PlayerManager.play] 会把错误抛给调用方（调用方需要据此做失败提示与自动跳过）。
 * 其余指令类方法（pause/resume/stop/seekToMs/setVolume/setRate）以及 getState
 * **一律内部吞掉异常**，只打日志、绝不 reject ——
 * 否则调用方的 `void PlayerManager.pause()` 会变成未处理的 Promise 拒绝，
 * 造成状态错乱甚至闪退。
 *
 * 原生实现在 `native/android/player/PlayerModule.kt`，名字 `MoeKoePlayer`。
 */

export type NativePlayerState = {
  playing: boolean;
  buffering: boolean;
  positionMs: number;
  durationMs: number;
  mode: 'sequence' | 'shuffle' | 'single';
  mediaId: string | null;
  /** 当前在 ExoPlayer 播放列表中的下标；用于跟随系统切歌。 */
  index: number;
  /**
   * ExoPlayer 认定的「下一首/上一首」下标（-1 表示没有）。
   * **随机模式下这两个值才是真正会播到的曲目**，JS 必须照它们预解析直链，
   * 否则歌曲自然结束时原生会撞上未解析的占位符，表现为「一首放完卡住」。
   */
  nextIndex: number;
  previousIndex: number;
  error: string | null;
  epoch: number;
  jsOwnsWork: boolean;
  /**
   * 路线 A：原生自己调度直链解析 / 预取 / 失败重试（前台也跑）。
   * 为 true 时 JS 不再做前台预取、pending/错误恢复；缺省/false 保持旧的「前台 JS 负责」路径
   * （旧快照与现有单测兼容，也方便回退）。
   */
  nativeOwnsWork?: boolean;
  playWhenReady: boolean;
  pendingSource: boolean;
  /** 原生已把当前曲目标记为「终止失败」并暂停（后台失败 / 等待超时）；回前台可据此自愈一次。 */
  terminal?: boolean;
  failureId: number;
  targets: { index: number; hash: string }[];
  /** 路线 A Phase 2：模式/顺序权威在原生（JS 只做镜像标志）。 */
  shuffleActive?: boolean;
  queueComplete?: boolean;
};

type PlayerMetadataPayload = {
  mediaId: string;
  title: string;
  artist: string;
  albumTitle: string;
  artworkUrl: string;
  albumAudioId: string | null;
  local: boolean;
};

/** 一项播放列表条目：元数据 + 播放地址（可以是占位符，稍后 replaceItem 换成真链）。 */
export type NativeQueueItem = PlayerMetadataPayload & { url: string };

/**
 * 未解析直链时的占位 URI。
 *
 * 为什么要占位而不是直接不下发：系统媒体卡片的「上/下一首」是否可点取决于
 * `Player.hasNextMediaItem()/hasPreviousMediaItem()`，所以播放列表必须**先有长度**；
 * 而每首歌的直链要单独调酷狗 /song/url（签名在 JS 侧），不可能一次性全部拿到。
 * JS 会提前把「当前 + 后面几首」替换成真实直链，命中占位符时由自愈逻辑兜底。
 */
export const PENDING_URI_PREFIX = 'moekoe-pending://';

export function pendingUri(mediaId: string): string {
  return `${PENDING_URI_PREFIX}${mediaId}`;
}

/** 原生解析直链的返回：成功（含直链信息）、风控拦截（risk=true）、或失败（null）。 */
export type NativeResolveResult =
  | { risk: true }
  | { aborted: true }
  | { uri: string; quality: string; extName: string; durationMs: number; fileSize: number };

/** 路线 A Phase 2：原生 switchMode 的返回（无 order = 只改了循环模式，无重排）。 */
export type SwitchModeResult = {
  ok: boolean;
  mode: 'sequence' | 'shuffle' | 'single';
  reason?: string;
  order?: string[];
  base?: string[];
  index?: number;
  shuffleActive?: boolean;
  queueComplete?: boolean;
};

/** 路线 A Phase 3：原生 playIndex（原地跳转/重试事务）的返回。 */
export type PlayIndexResult = {
  ok: boolean;
  reason?: string;
  index?: number;
};

type MoeKoePlayerModule = {
  setPlaylist(items: NativeQueueItem[], startIndex: number, autoPlay: boolean, complete: boolean, newQueue: boolean): Promise<boolean>;
  replaceItem(index: number, url: string, metadata: PlayerMetadataPayload, epoch: number): Promise<boolean>;
  claimRetry(epoch: number, id: number, index: number, hash: string): Promise<boolean>;
  finishFailure(epoch: number, id: number, index: number, hash: string, message: string): Promise<boolean>;
  appendItems(items: NativeQueueItem[], completeAfterAppend: boolean): Promise<boolean>;
  seekToIndex(index: number, autoPlay?: boolean): Promise<boolean>;
  setPlaybackMode(repeatMode: number, shuffleEnabled: boolean, mode: 'sequence' | 'shuffle' | 'single'): Promise<boolean>;
  reorderItems(mediaIds: string[], currentMediaId: string, epoch: number, mode: 'sequence' | 'shuffle' | 'single'): Promise<boolean>;
  switchMode(mode: 'sequence' | 'shuffle' | 'single'): Promise<SwitchModeResult>;
  playIndex(index: number, autoPlay: boolean, retry: boolean): Promise<PlayIndexResult>;
  skip(step: number): Promise<boolean>;
  removeItem(index: number, hash: string): Promise<boolean>;
  pause(): Promise<boolean>;
  resume(): Promise<boolean>;
  stop(): Promise<boolean>;
  seekTo(positionMs: number): Promise<boolean>;
  setRate(rate: number): Promise<boolean>;
  setVolume(volume: number): Promise<boolean>;
  sleepTimer(action: 'duration' | 'track' | 'cancel' | 'refresh', minutes: number): Promise<boolean>;
  getState(): Promise<NativePlayerState | null>;
  /** 同步登录态给原生兜底解析（JS 冻结时原生自己解析直链）。 */
  setResolverSession(session: Record<string, string>): Promise<boolean>;
  /** 同步目标音质给原生兜底解析。 */
  setPreferredQuality(quality: string): Promise<boolean>;
  /** 原生解析直链；风控返回 { risk: true }；不可用/失败返回 null。 */
  resolveUrl(
    hash: string,
    albumAudioId: string | null,
    quality: string,
    priority: boolean
  ): Promise<NativeResolveResult | null>;
  /** 原生拉取歌词，返回原始 LRC 文本或 null；解析仍由 JS parseLrc 完成。 */
  fetchLyrics(hash: string, albumAudioId: string | null): Promise<string | null>;
};

/**
 * 播放模式到 ExoPlayer 的映射。
 *
 * 有了原生播放列表后，**曲目推进由 ExoPlayer 负责**，所以循环/随机必须交给它，
 * 否则「单曲循环」会变成顺序播放、「随机」会退化成顺序。
 * ExoPlayer 的 REPEAT_MODE：0=OFF、1=ONE、2=ALL。
 *
 * 这三个符号只在本文件内部使用（[PlayerManager.setPlaybackMode]），不对外导出。
 */
const NATIVE_REPEAT_MODE = { off: 0, one: 1, all: 2 } as const;

type NativePlaybackMode = {
  repeatMode: number;
  shuffleEnabled: boolean;
};

function toNativePlaybackMode(mode: 'sequence' | 'shuffle' | 'single'): NativePlaybackMode {
  switch (mode) {
    case 'single':
      return { repeatMode: NATIVE_REPEAT_MODE.one, shuffleEnabled: false };
    case 'shuffle':
      // The visible Media3 queue is already a fixed Fisher-Yates permutation.
      // Keep native shuffle disabled so cards, UI and automatic advance share one order.
      return { repeatMode: NATIVE_REPEAT_MODE.all, shuffleEnabled: false };
    case 'sequence':
    default:
      return { repeatMode: NATIVE_REPEAT_MODE.all, shuffleEnabled: false };
  }
}

/** 只在本文件内部用于注册事件监听，不对外导出。 */
const PLAYER_STATE_EVENT = 'MoeKoePlayer:state';

const native = NativeModules.MoeKoePlayer as MoeKoePlayerModule | undefined;

/**
 * 原生模块是否可用。
 * Expo Go / Web / 未经过原生构建时会为 false，调用方需自行降级（不要直接崩）。
 */
export function isNativePlayerAvailable(): boolean {
  return Boolean(native);
}

/** 指令类调用的统一兜底：失败只记日志，绝不让 Promise 拒绝逃逸出去。 */
async function guarded(action: string, run: () => Promise<unknown>): Promise<void> {
  if (!native) {
    return;
  }
  try {
    await run();
  } catch (error) {
    console.warn(`[PlayerManager] ${action} 失败:`, error);
  }
}

function metadataFor(track: PlayerTrack): PlayerMetadataPayload {
  return {
    mediaId: track.hash,
    albumAudioId: track.albumAudioId ?? null,
    local: track.source === 'local',
    title: track.title ?? '',
    artist: track.artist ?? '',
    albumTitle: track.album ?? '',
    artworkUrl: sizedImage(track.coverUrl, 480) ?? '',
  };
}

/** 把一首歌 + 播放地址组装成播放列表条目（供 store 建立列表 / 替换单项用）。 */
export function buildQueueItem(track: PlayerTrack, url: string): NativeQueueItem {
  return { ...metadataFor(track), url };
}

/**
 * Android 13+ 的 POST_NOTIFICATIONS 是**运行时权限**，只在 manifest 里声明不够。
 * media3 的 MediaSessionService 发的媒体通知同样受它限制（未授权时通知不显示、
 * 渠道 importance 会被压成 NONE），所以首次播放前请求一次。
 * 只请求一次，避免每次播放都弹窗；失败不影响播放本身。
 */
let notificationPermissionAsked = false;

async function ensureNotificationPermission(): Promise<void> {
  if (Platform.OS !== 'android') {
    return;
  }

  const apiLevel =
    typeof Platform.Version === 'number' ? Platform.Version : Number(Platform.Version);
  if (!Number.isFinite(apiLevel) || apiLevel < 33) {
    // Android 13 以下没有这个运行时权限
    return;
  }

  if (notificationPermissionAsked) {
    return;
  }
  notificationPermissionAsked = true;

  try {
    const result = await PermissionsAndroid.request(
      PermissionsAndroid.PERMISSIONS.POST_NOTIFICATIONS
    );
    console.log('[PlayerManager] POST_NOTIFICATIONS 请求结果:', result);
  } catch (error) {
    console.warn('[PlayerManager] 请求通知权限失败:', error);
  }
}

/** 状态变化事件（播放/暂停/缓冲/错误/切曲）。进度不在此列，需另取。 */
export function onNativeState(
  listener: (state: NativePlayerState) => void
): EmitterSubscription {
  return DeviceEventEmitter.addListener(PLAYER_STATE_EVENT, listener);
}

export const PlayerManager = {
  isAvailable: isNativePlayerAvailable,

  /**
   * 建立**整条播放列表**（长度 = 队列长度），让系统媒体卡片的「上/下一首」变为可点。
   *
   * 只有 [startIndex] 那一项必须是真实直链，其余可以先给 [pendingUri] 占位；
   * JS 随后会用 [replaceItem] 提前把「当前 + 后面几首」换成真链。
   * 这是**会抛错**的方法（列表为空 / 原生失败），调用方需处理。
   */
  async setPlaylist(
    items: NativeQueueItem[],
    startIndex: number,
    autoPlay = true,
    complete = true,
    newQueue = false
  ): Promise<void> {
    if (!native) {
      throw new Error('原生播放器模块 MoeKoePlayer 不可用（需经过原生构建，Expo Go 不支持）');
    }

    await ensureNotificationPermission();

    await native.setPlaylist(items, startIndex, autoPlay, complete, newQueue);
  },

  /** 把已解析出直链的曲目写回播放列表（预解析后调用）。失败只记日志。 */
  async replaceItem(index: number, track: PlayerTrack, url: string, epoch: number): Promise<boolean> {
    try { return await native?.replaceItem(index, url, metadataFor(track), epoch) ?? false; }
    catch (error) { console.warn('[PlayerManager] replaceItem', error); return false; }
  },

  async claimRetry(state: NativePlayerState): Promise<boolean> {
    try { return await native?.claimRetry(state.epoch, state.failureId, state.index, state.mediaId!) ?? false; }
    catch { return false; }
  },

  finishFailure(state: NativePlayerState, message: string): Promise<void> {
    return guarded('finishFailure', () => native!.finishFailure(state.epoch, state.failureId, state.index, state.mediaId!, message));
  },

  async removeItem(index: number, hash: string): Promise<boolean> {
    try { return await native?.removeItem(index, hash) ?? false; }
    catch (error) { console.warn('[PlayerManager] removeItem', error); return false; }
  },

  skip(step: 1 | -1): Promise<void> {
    return guarded('skip', () => native!.skip(step));
  },

  /**
   * 追加后续分页的曲目到**原生**播放列表末尾。
   *
   * 必须与 JS 队列同步：只加 JS 队列的话，播到已下发部分的末尾时原生的
   * `hasNextMediaItem()` 仍是 false —— 表现就是「播放全部到第一页末尾卡住，不进第二页」。
   *
   * 返回 false = 没有原生模块 / 追加失败（调用方应保持队列不变，避免 JS 与原生错位）。
   */
  async appendItems(items: NativeQueueItem[], completeAfterAppend = false): Promise<boolean> {
    if (!native || !items.length) {
      return false;
    }
    try {
      const ok = await native.appendItems(items, completeAfterAppend);
      return ok !== false;
    } catch (error) {
      console.warn('[PlayerManager] appendItems 失败:', error);
      return false;
    }
  },

  /** 按播放列表下标跳转；调用方需确保该下标已解析出直链。 */
  seekToIndex(index: number, autoPlay = true): Promise<void> {
    return guarded('seekToIndex', () => native!.seekToIndex(index, autoPlay));
  },

  /** 同步循环/随机到 ExoPlayer（模式变化时调用）。 */
  setPlaybackMode(mode: 'sequence' | 'shuffle' | 'single'): Promise<void> {
    const nativeMode = toNativePlaybackMode(mode);
    return guarded('setPlaybackMode', () =>
      native!.setPlaybackMode(nativeMode.repeatMode, nativeMode.shuffleEnabled, mode)
    );
  },

  /** Atomically apply an identity-based Media3 queue order without rebuilding or seeking. */
  async reorderItems(mediaIds: string[], currentMediaId: string, epoch: number, mode: 'sequence' | 'shuffle' | 'single'): Promise<boolean> {
    if (!native || !mediaIds.length || !currentMediaId) return false;
    try {
      return await native.reorderItems(mediaIds, currentMediaId, epoch, mode);
    } catch (error) {
      console.warn('[PlayerManager] reorderItems 失败:', error);
      return false;
    }
  },

  /**
   * 路线 A Phase 2：由原生规划并执行「模式切换 + 固定随机 / 恢复原序」。
   * 返回 order/base/index 供 JS 按 hash 重排队列镜像；失败返回 null（调用方保持原状态）。
   */
  async switchMode(mode: 'sequence' | 'shuffle' | 'single'): Promise<SwitchModeResult | null> {
    if (!native?.switchMode) return null;
    try {
      return await native.switchMode(mode);
    } catch (error) {
      console.warn('[PlayerManager] switchMode 失败:', error);
      return null;
    }
  },

  /**
   * 路线 A Phase 3：切到队列中已存在的下标（新鲜直链→seek；否则原生解析→install→seek→按意图播放）。
   * 返回 null（模块不可用/桥异常）或 { ok:false, reason } 时调用方继续走 JS 兜底链。
   */
  async playIndex(index: number, autoPlay: boolean, retry = false): Promise<PlayIndexResult | null> {
    if (!native?.playIndex) return null;
    try {
      return await native.playIndex(index, autoPlay, retry);
    } catch (error) {
      console.warn('[PlayerManager] playIndex 失败:', error);
      return null;
    }
  },

  pause(): Promise<void> {
    return guarded('pause', () => native!.pause());
  },

  resume(): Promise<void> {
    return guarded('resume', () => native!.resume());
  },

  stop(): Promise<void> {
    return guarded('stop', () => native!.stop());
  },

  seekToMs(positionMs: number): Promise<void> {
    return guarded('seekTo', () => native!.seekTo(positionMs));
  },

  /**
   * 倍速播放。
   *
   * 换歌**不会**自动保留倍速：playbackSpeed 是媒体会话级的属性，服务重建 / 播放列表
   * 重新下发后可能回到 1.0×，所以 `store.ts` 在「开始播放」时会再调一次这里。
   */
  setRate(rate: number): Promise<void> {
    return guarded('setRate', () => native!.setRate(rate));
  },

  async sleepTimer(action: 'duration' | 'track' | 'cancel' | 'refresh', minutes = 0): Promise<boolean> {
    if (!native?.sleepTimer) return false;
    try { return await native.sleepTimer(action, minutes); } catch { return false; }
  },

  /**
   * 音量（0~1）。目前只给睡眠定时的淡出用 —— 淡出到 0 之后一定要记得还原成 1，
   * 否则下一次播放就是「在放但没声音」。
   */
  setVolume(volume: number): Promise<void> {
    return guarded('setVolume', () => native!.setVolume(volume));
  },

  /** 冷启对齐 / 进度轮询用；原生不可用或出错时一律返回 null，不抛错。 */
  /** 同步登录态给原生兜底解析（登录/启动后调用一次即可）。 */
  async setResolverSession(session: Record<string, string>): Promise<boolean> {
    if (!native?.setResolverSession) {
      return false;
    }
    try {
      return await native.setResolverSession(session);
    } catch {
      return false;
    }
  },

  /** 同步目标音质给原生兜底解析。 */
  async setPreferredQuality(quality: string): Promise<boolean> {
    if (!native?.setPreferredQuality) {
      return false;
    }
    try {
      return await native.setPreferredQuality(quality);
    } catch {
      return false;
    }
  },

  /** 原生解析直链；风控返回 { risk: true }；被更新意图取代返回 { aborted: true }；不可用返回 null。 */
  async resolveUrl(
    hash: string,
    albumAudioId: string | null,
    quality: string,
    priority = false
  ): Promise<NativeResolveResult | null> {
    if (!native?.resolveUrl) {
      return null;
    }
    try {
      return await native.resolveUrl(hash, albumAudioId, quality, priority);
    } catch {
      return null;
    }
  },

  async fetchLyrics(hash: string, albumAudioId: string | null): Promise<string | null> {
    if (!native?.fetchLyrics) {
      return null;
    }
    try {
      return await native.fetchLyrics(hash, albumAudioId);
    } catch {
      return null;
    }
  },

  async getState(): Promise<NativePlayerState | null> {
    if (!native) {
      return null;
    }
    try {
      return await native.getState();
    } catch (error) {
      console.warn('[PlayerManager] getState 失败:', error);
      return null;
    }
  },
};
