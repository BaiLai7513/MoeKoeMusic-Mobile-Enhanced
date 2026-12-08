import { AppState } from 'react-native';
import { useSyncExternalStore } from 'react';

import { getCurrentPlaybackRate, settingsActions } from '@/features/settings/store';

import {
  buildQueueItem,
  onNativeCommand,
  onNativeState,
  pendingUri,
  PlayerManager,
  type NativePlayerState,
  type NativeQueueItem,
} from './PlayerManager';
import { loadLyricLines } from './lyrics';
import type { PlaybackRate } from './playback-rate';
import { PlaybackUnavailableError, resolveSongSource } from './song-url';
import type { LyricLine, LyricsStatus, PlayMode, PlayerTrack } from './types';

export type PlayerState = {
  queue: PlayerTrack[];
  index: number;
  track: PlayerTrack | null;
  playing: boolean;
  buffering: boolean;
  loading: boolean;
  mode: PlayMode;
  error: string;
  lyrics: LyricLine[];
  lyricsStatus: LyricsStatus;
};

export type ProgressState = {
  positionMs: number;
  durationMs: number;
};

const INITIAL_PLAYER_STATE: PlayerState = {
  queue: [],
  index: -1,
  track: null,
  playing: false,
  buffering: false,
  loading: false,
  mode: 'sequence',
  error: '',
  lyrics: [],
  lyricsStatus: 'idle',
};

const INITIAL_PROGRESS_STATE: ProgressState = {
  positionMs: 0,
  durationMs: 0,
};

function createStore<T extends object>(initial: T) {
  let state = initial;
  const listeners = new Set<() => void>();

  return {
    getState: () => state,
    getInitialState: () => initial,
    setState(partial: Partial<T>) {
      let changed = false;
      for (const key of Object.keys(partial) as (keyof T)[]) {
        if (!Object.is(state[key], partial[key])) {
          changed = true;
          break;
        }
      }

      if (!changed) {
        return;
      }

      state = { ...state, ...partial };
      for (const listener of listeners) {
        listener();
      }
    },
    subscribe(listener: () => void) {
      listeners.add(listener);
      return () => {
        listeners.delete(listener);
      };
    },
  };
}

const playerStore = createStore(INITIAL_PLAYER_STATE);
const progressStore = createStore(INITIAL_PROGRESS_STATE);

// ---------------- 「开始播放歌曲」通知 ----------------
//
// 给「开播后要做一次」的副作用（目前是 VIP 自动补领）一个统一入口。
//
// 为什么用订阅而不是在 loadTrackAt 之类的 action 里塞回调：`playing` 变 true 有两条
// 互不相干的路径 —— `loadTrackAt`（点歌/切歌，JS 主动）和 `applyNativeState`
// （锁屏、耳机、通知栏、暂停后恢复，原生主动）。回调散在 action 里就必须每处都记得写，
// 漏一处就会出现「用系统按钮播放时永远不触发」这种只在特定操作下才复现的差异。
// 挂在 store 上，任何把 playing/曲目写成「正在播这首」的代码路径都自动覆盖。
//
// 去重键用「曲目 hash + 是否在播」：缓冲、歌词、进度这类同曲状态变化不重复通知，
// 而切歌（hash 变）与暂停后恢复（先清空键）都算一次新的开始播放。

const playbackStartListeners = new Set<() => void>();
let lastStartedHash = '';

playerStore.subscribe(() => {
  const { playing, track } = playerStore.getState();

  if (!playing || !track) {
    // 播完/暂停后清掉键，这样「暂停再播同一首」也算一次新的开始播放
    lastStartedHash = '';
    return;
  }

  if (track.hash === lastStartedHash) {
    return;
  }
  lastStartedHash = track.hash;

  for (const listener of playbackStartListeners) {
    try {
      listener();
    } catch (error) {
      // 订阅者（VIP 补领）属于锦上添花，异常绝不能冒泡回播放链路
      console.warn('[player] 开始播放回调异常:', error);
    }
  }
});

/**
 * 订阅「开始播放歌曲」。回调会在开播与切歌时触发，**频率由调用方自己去重** ——
 * 这里刻意不做节流，因为「多频繁算合理」是业务的事（见 vip-silent-claim 的三层节流）。
 *
 * 返回取消订阅函数。
 */
export function onPlaybackStart(listener: () => void): () => void {
  playbackStartListeners.add(listener);
  return () => {
    playbackStartListeners.delete(listener);
  };
}

// ---------------- 开播后重新贴一次倍速 ----------------
//
// playbackSpeed 是**媒体会话级**的属性，不是 MediaItem 的属性：服务被系统回收后重连、
// 播放列表重新下发、进程重启，它都会回到 1.0×；而用户存的倍速平时只在点档位时下发一次。
// 不在这里补一次，用户看到的就是「设置里明明是 1.5×，放出来的却是原速」，
// 且只在「第二首」「息屏被杀后重开」这类场景复现，很难自己归因。
//
// 为什么挂在「开始播放」而不是 loadTrackAt：系统侧切歌（锁屏/耳机/通知栏）走的是
// applyNativeState → adoptNativeIndex，**压根不经过 loadTrackAt**，只在那里贴会漏掉一半路径。
//
// 同一个钩子顺手把音量还原成 1：睡眠定时是「淡出到 0 再暂停」，
// 之后无论是系统拉起还是用户手动继续播，音量还停在 0 就是「在放但没声音」。
onPlaybackStart(() => {
  void PlayerManager.setRate(getCurrentPlaybackRate());
  void PlayerManager.setVolume(1);
});

let loadSequence = 0;
let failStreak = 0;

/**
 * 「硬失败」的连续计数：无版权、本地文件缺失。
 *
 * 这类失败重试没有意义（领不领 VIP 都一样放不了），所以不能和网络抖动共用同一个 6 次上限：
 * 前面几首网络失败把 failStreak 顶满后，后面遇到无版权的歌就会一直卡住不跳。
 * 单独计数、单独放宽上限，播到一首正常的歌就清零。
 */
let hardFailStreak = 0;

/** 切歌看门狗已经补救过的曲目 hash：同一首只补一次，避免反复重建。 */
let lastSkipWatchdogHash = '';

/** 切歌序号：连按下一首时，只有最后一次生效，避免多路解析互相抢播放器。 */
let skipSeq = 0;

/**
 * 已经下发给原生的播放模式。
 *
 * 重复设置同一个模式会让 media3 重新发布一次 MediaItem（通知栏封面就再刷一次），
 * 而 `loadTrackAt` 每次重建都会顺手调一次 setPlaybackMode —— 这就是「有的歌封面
 * 刷两次、有的只刷一次」的一个来源。这里记住当前已生效的模式，相同就跳过。
 */
let appliedPlaybackMode: PlayMode | null = null;

function applyPlaybackMode(mode: PlayMode): Promise<void> {
  if (appliedPlaybackMode === mode) {
    return Promise.resolve();
  }
  const previous = appliedPlaybackMode;
  appliedPlaybackMode = mode;
  return PlayerManager.setPlaybackMode(mode).catch((error: unknown) => {
    // 失败了要还原记录，否则之后同模式就再也不会下发了
    appliedPlaybackMode = previous;
    throw error;
  });
}



/** 失败原因的展示文案：日志里要能一眼看出是「无版权」还是「网络」，别再一律写成播放失败。 */
function failureReasonText(error: unknown): string {
  if (error instanceof PlaybackUnavailableError) {
    if (error.reason === 'copyright') {
      return '无版权';
    }
    if (error.reason === 'vip') {
      return '需要 VIP';
    }
    if (error.reason === 'local-missing') {
      return '本地文件缺失';
    }
  }
  return '解析失败';
}
let advanceTimer: ReturnType<typeof setTimeout> | null = null;
// 每次“建立新队列”都会自增；后台补齐歌单剩余曲目时靠它判断队列是否已被替换。
let queueGeneration = 0;
// 追加队列是否在进行中（进程内串行化，避免 JS 长度与原生长度错位）。
let appendingQueue = false;

// ---------------- 「因缺少 VIP 而播不了」通知 ----------------
//
// 与上面的 onPlaybackStart 同一个思路：播放链路不该知道 VIP 领取的存在，只负责把
// 「用户点到的这首歌被 VIP 挡住了」这个事实广播出去，由 account 侧决定要不要立刻补领。
//
// 为什么**只有** loadTrackAt（用户真正点到的当前曲目）广播，而不包括预解析失败：
// 每次开播后的 prefetchAround 都会把后面 8 首一次性铺开，队列里必然夹着 VIP 歌，
// 它们失败是常态。若那也算「用户被挡住」，随机延时就会在每次开播的瞬间被立刻收掉，
// 防风控的节奏设计等于白写 —— 通知的语义必须是「用户此刻听不了这首歌」，而不是
// 「我们刚刚探测到一首以后可能播不了的歌」。

/**
 * 最近一次「因缺少 VIP 而解析失败」的曲目 hash。**只在它仍是当前曲目时**用于
 * VIP 到手后的原地自愈（见 retryVipBlockedTrack），所以用户一换歌它就自然失效。
 */
let vipBlockedHash: string | null = null;

const vipBlockedListeners = new Set<() => void>();

/** 订阅「当前曲目因缺少 VIP 而无法播放」。返回取消订阅函数。 */
export function onVipBlockedPlayback(listener: () => void): () => void {
  vipBlockedListeners.add(listener);
  return () => {
    vipBlockedListeners.delete(listener);
  };
}

function notifyVipBlocked() {
  for (const listener of vipBlockedListeners) {
    try {
      listener();
    } catch (error) {
      // 同 onPlaybackStart：订阅者（VIP 补领）异常绝不能冒泡回播放链路
      console.warn('[player] VIP 受限回调异常:', error);
    }
  }
}

// ---------------- 原生播放器接线 ----------------
//
// 播放/暂停/seek 全交给原生 ExoPlayer（native/android/player/PlayerController.kt）；
// 锁屏与通知栏由 media3 的 MediaSessionService 托管，**播放进度也会自动同步给系统**，
// JS 侧不需要为了锁屏/通知栏做任何事。
//
// 应用内进度条才需要 JS 知道 position，这里以 500ms 轮询 getState()。
// 关键：**只在「前台 + 正在播放」时轮询** —— 退到后台后锁屏/通知栏的进度由 media3
// 自己推进，JS 侧再轮询纯属白耗电（实测后台播放时主线程占用明显）。

const PROGRESS_POLL_MS = 500;

let progressTimer: ReturnType<typeof setInterval> | null = null;
let nativeSubscriptions: { remove: () => void }[] = [];
let appInForeground = AppState.currentState === 'active';

// ---------------- 播放列表直链解析（让系统「上/下一首」可用） ----------------
//
// 系统媒体卡片的上一首/下一首是否可点，取决于 Player 有没有真正的播放列表。
// 但每首歌的直链都要单独调酷狗 /song/url（签名在 JS 侧），不可能一次全拿到，
// 所以：整条队列先以占位符建列表（保证长度 → 按钮可用），
// JS 提前把「当前 + 后面几首」替换成真实直链。

/** 播放列表下标 → 已解析的直链。 */
/**
 * 下标 → 已解析直链（带时间戳）。
 *
 * 必须记时间：酷狗直链是**带签名的**，会过期。而「随机优先选已解析的歌」这个策略
 * 依赖这张表判断「ready」—— 如果表里留着过期链接，就会选了首「看着 ready」的歌，
 * 切过去反而报错。超过 TTL 一律视为未解析。
 */
const resolvedUris = new Map<number, { uri: string; at: number }>();

/** 与 `uriByHash` 保持同一个 TTL，避免两套缓存口径不一致。 */
const RESOLVED_URI_TTL_MS = 20 * 60 * 1000;

/** 取下标对应的直链；过期或不存在返回 null。 */
function getResolvedUri(index: number): string | null {
  const entry = resolvedUris.get(index);
  if (!entry) {
    return null;
  }
  if (Date.now() - entry.at > RESOLVED_URI_TTL_MS) {
    resolvedUris.delete(index);
    return null;
  }
  return entry.uri;
}

/** 该下标是否有**未过期**的直链。 */
function hasFreshUri(index: number): boolean {
  return getResolvedUri(index) !== null;
}

/**
 * 歌曲 hash → 已解析直链（跨下标复用）。
 *
 * 随机模式下同一首歌可能被重复选中；另外拖动进度后重载、从「最近播放」再点回来时，
 * 下标全变了但歌是同一首。有这张表就不必再走一遍「特权 + /song/url」两次请求，
 * 能明显缩短「切歌后停一会儿才出声」的窗口。
 * 只在内存里，上限 300 条，防止长时间播放无限增长。
 */
const uriByHash = new Map<string, { uri: string; at: number }>();
const URI_BY_HASH_LIMIT = 300;

/**
 * 直链缓存有效期：酷狗直链是**带时间戳签名的**，过期后请求会 403。
 *
 * 缓存不设 TTL 的话，播过的歌过一段时间再回去就会拿到死链 —— 表现是
 * 「这首明明刚才能放，现在卡住不播/跳下一首」。20 分钟足够覆盖大多数切歌与回听，
 * 又不会长到让签名过期。
 */
const URI_CACHE_TTL_MS = 20 * 60 * 1000;

function readCachedUri(hash: string): string | null {
  const cached = uriByHash.get(hash);
  if (!cached) {
    return null;
  }
  if (Date.now() - cached.at > URI_CACHE_TTL_MS) {
    uriByHash.delete(hash);
    return null;
  }
  return cached.uri;
}
/** 播放列表下标 → 当时的歌曲 hash，用于判断缓存是否已因换队列而失效。 */
let playlistHashes: string[] = [];
/**
 * 正在解析中的下标 → 该次解析的 Promise。
 *
 * 存 Promise 而不是只存一个 Set：切歌时如果目标曲目正好被预解析占着，
 * 旧实现直接返回 null（等于「解析失败」），调用方于是退回 `loadTrackAt`
 * 整队重建 —— 表现就是「卡片先跳到下一首、又跳到随机那首、然后不出声」。
 * 现在直接复用同一个解析结果，不再重复请求、也不再误判失败。
 */
const resolvingIndexes = new Map<number, Promise<string | null>>();

/**
 * 解析失败的记录：hash → { 次数, 最近时间 }。
 *
 * 没有这个限制时，播放状态每上报一次就会重新尝试解析同一首失败曲目，
 * 一首解析不了的歌能持续制造请求、把 JS 线程拖死（表现就是「除了上划，
 * 界面所有操作都无响应」）。同一首 5 分钟内失败 2 次就不再重试，等窗口过去再说。
 */
const resolveFailures = new Map<string, { count: number; at: number }>();
const RESOLVE_FAIL_LIMIT = 2;
const RESOLVE_FAIL_WINDOW_MS = 5 * 60 * 1000;

function hasFailedTooOften(hash: string): boolean {
  const record = resolveFailures.get(hash);
  if (!record) {
    return false;
  }
  if (Date.now() - record.at > RESOLVE_FAIL_WINDOW_MS) {
    resolveFailures.delete(hash);
    return false;
  }
  return record.count >= RESOLVE_FAIL_LIMIT;
}

function recordResolveFailure(hash: string): void {
  const record = resolveFailures.get(hash);
  const now = Date.now();
  resolveFailures.set(hash, {
    count: (record && now - record.at <= RESOLVE_FAIL_WINDOW_MS ? record.count : 0) + 1,
    at: now,
  });
}
/** 预解析并发上限：同时最多几首在解析（防止一条队列瞬间打满请求）。 */
const PREFETCH_CONCURRENCY = 2;

/** 解析某一首的直链并写回播放列表；返回直链或 null。 */
async function resolveIndex(index: number): Promise<string | null> {
  const { queue } = playerStore.getState();
  const track = queue[index];
  if (!track || playlistHashes[index] !== track.hash) {
    return null;
  }

  const cached = getResolvedUri(index);
  if (cached) {
    return cached;
  }
  // 短时间内失败太多次：不再重试，直接当不可播（避免状态事件把请求打爆）
  if (hasFailedTooOften(track.hash)) {
    return null;
  }
  const pending = resolvingIndexes.get(index);
  if (pending) {
    // 已经有人在解析这一首：等它的结果，而不是当成失败
    return pending;
  }

  const task = (async (): Promise<string | null> => {
    try {
      // 这首之前解析过（同一首歌换了下标）：直接用现成直链，省掉两次请求
      const known = readCachedUri(track.hash);
      const source = known ? { uri: known } : await resolveSongSource(track);
      // 期间队列可能被替换
      if (playlistHashes[index] !== track.hash) {
        return null;
      }
      resolvedUris.set(index, { uri: source.uri, at: Date.now() });
      if (!known) {
        uriByHash.set(track.hash, { uri: source.uri, at: Date.now() });
        if (uriByHash.size > URI_BY_HASH_LIMIT) {
          const oldest = uriByHash.keys().next().value;
          if (oldest !== undefined) {
            uriByHash.delete(oldest);
          }
        }
      }
      await PlayerManager.replaceItem(index, track, source.uri);
      return source.uri;
    } catch (error) {
      recordResolveFailure(track.hash);
      console.warn(`[player] 第 ${index} 首直链解析失败:`, error);
      return null;
    } finally {
      resolvingIndexes.delete(index);
    }
  })();

  resolvingIndexes.set(index, task);
  return task;
}

/**
 * 只解析「马上会播到的那一两首」。
 *
 * ## 为什么要改
 *
 * 早先是「当前 + 顺序后 8 首」一次性铺开：一次开播就有 9–10 首在解析，而每首还要
 * 先查特权档位、再按降级链取直链 —— 实测日志里一天下来大半请求是给「不会被播到」
 * 的歌发的。用户的话是「听哪首解析哪首」。
 *
 * ## 四种模式怎么取舍
 *
 * | 模式 | 下一首能不能预测 | 解析几首 |
 * |---|---|---|
 * | 单曲循环 | 就是自己 | **0**（当前那首本来就有直链） |
 * | 顺序播放 | 确定是 index+1 | **2**（下一首 + 再下一首，连按两次也不卡） |
 * | 列表循环 | index+1，末尾回 0 | **2**（同上，末尾那次靠原生报的 nextIndex） |
 * | 随机 | 乱序，但原生知道 | **1**（只解原生报上来的 nextIndex） |
 *
 * 撞上没解析的曲目也不会卡死：原生推进后 `applyNativeState` 会带着新下标回来，
 * 这里再补解析即可 —— 代价是多一个网络往返，换来的是请求量下降一个数量级。
 */
let lastPrefetchAt = 0;

function prefetchAround(index: number, nativeNext?: number, nativePrevious?: number) {
  const { queue, mode } = playerStore.getState();
  const last = queue.length - 1;
  if (last < 0) {
    return;
  }

  /*
   * 节流：状态事件可能一秒来好几次，每次都触发一轮预取会把 JS 线程和接口占满。
   * 250ms 内的重复调用直接丢掉 —— 预取本来就是「提前准备」，差这 250ms 没有意义。
   */
  const now = Date.now();
  if (now - lastPrefetchAt < 250) {
    return;
  }
  lastPrefetchAt = now;

  const targets = new Set<number>();
  const add = (k?: number) => {
    if (typeof k === 'number' && k >= 0 && k <= last) {
      targets.add(k);
    }
  };

  // 当前曲目永远要解析（切歌时调用方已解析过，这里是兜底）
  add(index);

  /*
   * 预取 **5 首**：当前 + 原生认定的下一首 + 顺序后续 3 首。
   *
   * 顺序模式下后 3 首就是真会播到的，连按下一首也不用等解析；
   * 随机模式下多备的几首虽然不一定是原生 shuffle 的走向，
   * 但它们按 hash 进缓存，之后被选中时依然是零等待。
   * 并发仍然限制在 2，避免一次性把 JS 线程和接口占满（那会让切歌卡顿）。
   * 单曲循环没有「下一首」，只备当前。
   */
  if (mode !== 'single') {
    // 顺序模式：后 3 首就是真会播到的
    for (let offset = 1; offset <= 3 && index + offset <= last; offset += 1) {
      add(index + offset);
    }
    if (mode === 'shuffle' && queue.length > 1) {
      /*
       * 随机模式：下一首由洗牌袋决定，**是确定的**，直接按它预取。
       * 这是随机模式也能「零等待切歌」的关键 —— 以前预取的是原生 shuffle 的
       * nextIndex，而原生顺序会被 replaceItem 打乱，经常预取错目标。
       */
      // 预取袋里前 3 首：即使第 1 首解析失败，第 2/3 首也已在「已解析未播」池里，
      // 「优先选已解析」的策略才能真的拿到现成地址
      for (const peeked of peekShuffleBag(queue.length, index, 3)) {
        if (peeked >= 0) {
          add(peeked);
        }
      }
    } else {
      // 顺序/列表循环：原生认定的下一首最准，拿不到就 +1
      add(typeof nativeNext === 'number' && nativeNext >= 0 ? nativeNext : index + 1);
    }
  }

  let started = 0;
  targets.forEach((k) => {
    const track = queue[k];
    if (!track || playlistHashes[k] !== track.hash || hasFreshUri(k)) {
      return;
    }
    if (started >= PREFETCH_CONCURRENCY) {
      return;
    }
    started += 1;
    void resolveIndex(k);
  });
}

/**
 * 主动向原生要一次当前状态，按**原生认定的下一首**预解析。
 *
 * 为什么需要它：切到随机模式的那一刻，原生 shuffle 顺序刚建立，JS 手里的
 * `nextIndex` 还是旧的（或压根没有）。如果用户这时切后台，JS 被冻结，
 * 媒体卡片按下一首就会落到没有直链的占位条目上，一直卡到进程被唤醒（3–5 秒）。
 * 切模式后立刻拉一次状态、把真正会播的那首解析好，后台切歌才有东西可播。
 */
async function prefetchNativeNext(reason: string): Promise<void> {
  try {
    const state = await PlayerManager.getState();
    if (!state) {
      return;
    }
    console.log(
      `[play] ${reason}：原生下一首 #${(state.nextIndex ?? -1) + 1}，提前解析`
    );
    prefetchAround(state.index, state.nextIndex, state.previousIndex);
  } catch {
    // 拿不到状态就算了，不影响播放
  }
}

AppState.addEventListener('change', (next) => {
  const foreground = next === 'active';
  if (foreground === appInForeground) {
    return;
  }
  appInForeground = foreground;
  if (foreground) {
    // 诊断用：回前台时打一条心跳基准，便于对照卡死前后的时间差（后续移除）
    console.log('[hb] 回前台');
  }
  // 回到前台立刻恢复轮询；退到后台停掉，并补一次位置让进度条不落后
  syncProgressPolling();

  if (!foreground) {
    // 进后台前尽量把「原生下一首」解析好：之后 JS 会被冻结，
    // 媒体卡片切歌就完全靠已替换好的条目，没预取到就会卡到进程被唤醒。
    void prefetchNativeNext('进入后台');
    return;
  }

  /*
   * 回前台主动拉一次原生状态并对齐。
   *
   * 后台（尤其锁屏）时 Android 会冻结 JS：媒体卡片切换了歌，原生状态事件可能根本没送达，
   * 于是 JS 还以为在上一首，要等某个事件（比如进播放页触发的刷新）才追上 ——
   * 用户看到的就是「后台切歌后不播，进了详细页才跳过去」。
   * 这里回前台就主动同步一次：认领当前曲目（必要时补解析）并在需要时续播。
   */
  /*
   * 先作废后台期间残留的异步任务。
   *
   * 后台被冻结时可能有一个 loadTrackAt/skip 停在 await 上，回前台它会继续跑完，
   * 用**过期的目标下标**去 seek —— 于是原生（媒体卡片）在播 A，JS 恢复后却把
   * 播放器拽到 B，界面和卡片就对不上了。递增 loadSequence 让旧任务自行放弃。
   */
  loadSequence += 1;
  if (advanceTimer) {
    clearTimeout(advanceTimer);
    advanceTimer = null;
  }

  void PlayerManager.getState()
    .then((state) => {
      if (!state) {
        return;
      }
      applyNativeState(state);
      if (state.playing && !playerStore.getState().playing) {
        void PlayerManager.resume().catch(() => undefined);
      }
    })
    .catch(() => undefined);
});

function writeProgress(state: NativePlayerState) {
  const current = progressStore.getState();
  const duration = state.durationMs > 0 ? state.durationMs : current.durationMs;
  if (state.positionMs === current.positionMs && duration === current.durationMs) {
    return;
  }
  progressStore.setState({ positionMs: state.positionMs, durationMs: duration });
}

/** 只有「前台且在播放」才值得轮询；停止时补一次最终位置，避免进度条停在旧值。 */
function syncProgressPolling() {
  const shouldPoll = appInForeground && playerStore.getState().playing;

  if (shouldPoll) {
    if (progressTimer) {
      return;
    }
    progressTimer = setInterval(() => {
      void PlayerManager.getState().then((state) => {
        if (state) writeProgress(state);
      });
    }, PROGRESS_POLL_MS);
    return;
  }

  if (progressTimer) {
    clearInterval(progressTimer);
    progressTimer = null;
  }
  void PlayerManager.getState().then((state) => {
    if (state) writeProgress(state);
  });
}

function applyNativeState(state: NativePlayerState) {
  bumpRate('applyNativeState');
  const current = playerStore.getState();

  // 系统侧切歌（通知栏/锁屏/车机/耳机）时，ExoPlayer 自己在列表里前进，
  // JS 这边要跟着换指标与曲目 —— 否则 UI 会停留在上一首。
  //
  // 但**正在切换曲目/队列时必须禁止认领**：那时原生报的还是上一首的下标，
  // 认领会把 JS 侧曲目写歪（详见 loadTrackAt 里的说明）。
  if (typeof state.index === 'number' && state.index >= 0 && state.mediaId != null) {
    const mapped = playlistHashes[state.index] === state.mediaId;

    if (mapped && state.index !== current.index) {
      adoptNativeIndex(state.index);
    } else if (!mapped) {
      /*
       * 兜底：整队重建（`playlistHashes` 被清空）期间，媒体卡片可以继续切歌，
       * 但下标映射暂时是空的 —— 旧逻辑这时整段认领都被跳过，详细页就停在旧歌，
       * 要等 1–2 秒重建完成才追上来（用户看到的「卡住一会儿再刷新」）。
       * 这里直接按 mediaId（歌曲 hash）在当前队列里找下标，天然不受重建影响。
       */
      const byHash = current.queue.findIndex((item) => item.hash === state.mediaId);
      if (byHash >= 0 && byHash !== current.index) {
        adoptNativeIndex(byHash);
      }
    }
  }

  const latest = playerStore.getState();
  // 切歌瞬间原生可能还在报旧曲目，mediaId 对不上就忽略，避免状态写歪。
  if (state.mediaId && latest.track && state.mediaId !== latest.track.hash) {
    return;
  }

  if (latest.playing !== state.playing || latest.buffering !== state.buffering) {
    playerStore.setState({ playing: state.playing, buffering: state.buffering });
  }

  if (state.error) {
    if (state.error !== latest.error) {
      playerStore.setState({ error: state.error, loading: false, playing: false });
    }
    recoverFromPlaybackError();
    return;
  }

  // 播放恢复正常 → 清错误并复位自愈标记
  if (latest.error) {
    playerStore.setState({ error: '' });
  }
  if (state.playing) {
    recoveryTrackHash = null;
    failStreak = 0;
  }

  writeProgress(state);
  syncProgressPolling();
  // 照原生认定的下一首/上一首预解析（随机模式下这才是真正会播到的曲目）
  prefetchAround(playerStore.getState().index, state.nextIndex, state.previousIndex);
}

/**
 * 播放中出错的自愈。
 *
 * 酷狗直链带时效（路径里那串时间戳），暂停久了或缓存过期后继续播就会失败。
 * 策略：**同一首首次失败先重新解析直链重试**（位置会回到 0，但比直接跳过体验好），
 * 再失败才跳下一首，并且用 failStreak 限流，避免整队列疯狂跳歌。
 */
let recoveryTrackHash: string | null = null;

/**
 * 错误恢复的熔断窗口。
 *
 * 真机抓到的卡死现场：`播放出错 → 重新解析 → 连续认领 → JS 自动切歌` 反复触发，
 * JS 线程（mqt_v_js）被打到 100% CPU 长达数分钟，界面完全无响应
 * （只有系统级的上划手势还能用）。
 *
 * 正常一首歌失败最多恢复一两次；10 秒内超过 8 次必定是死循环，直接停手并报错，
 * 让用户可以手动操作，而不是把整个 App 拖死。
 */
const RECOVERY_WINDOW_MS = 10_000;
const RECOVERY_MAX_IN_WINDOW = 8;
let recoveryTimes: number[] = [];
/** 熔断后的静默期：期间一律不重试。 */
const BREAKER_COOLDOWN_MS = 30_000;
let breakerUntil = 0;
/** 每首曲目最近一次「重试」的时间：同一首 10 分钟内只重试一次。 */
const RECOVERY_RETRY_WINDOW_MS = 10 * 60 * 1000;
const recoveryFailures = new Map<string, number>();

/**
 * 调用频率探针（临时诊断用）。
 *
 * 卡死时 JS 线程 100% CPU，但日志里看不出是谁在狂跑 —— 这里给几个热点函数计数，
 * 2 秒窗口内超过阈值就打一行 `[loop?]`，直接指出循环发生在哪。
 */
const rateCounters = new Map<string, { count: number; at: number }>();

function bumpRate(name: string): void {
  const now = Date.now();
  const record = rateCounters.get(name) ?? { count: 0, at: now };
  if (now - record.at >= 2000) {
    if (record.count > 40) {
      console.warn(`[loop?] ${name} 在 2 秒内调用了 ${record.count} 次`);
    }
    record.count = 0;
    record.at = now;
  }
  record.count += 1;
  rateCounters.set(name, record);
}

function recoverFromPlaybackError() {
  bumpRate('recoverFromPlaybackError');
  const { track, index, queue } = playerStore.getState();
  if (!track) {
    return;
  }

  /*
   * 出错先重试**当前这一首一次**，仍失败才跳过。
   *
   * 原因：后台随机切歌时，新曲目偶尔会落到「占位地址」上被 ExoPlayer 判错，
   * 其实解析一下就能播。之前的「出错直接跳过」会白丢这首，还要再切一次 ——
   * 用户听到的就是「卡两秒、歌还换了」。
   *
   * 重试有严格限流：同一首 10 分钟只重试一次（`recoveryFailures`），且**绝不重建播放列表**，
   * 因此不会重演之前那种「出错→重建→再出错」的死循环。
   */
  const now = Date.now();
  const retriedAt = recoveryFailures.get(track.hash) ?? 0;
  const retriedRecently = now - retriedAt < 10 * 60 * 1000;

  if (!retriedRecently && playlistHashes[index] === track.hash) {
    recoveryFailures.set(track.hash, now);
    console.warn(`[player] 播放出错，重试当前曲目一次: ${track.title}`);
    resolvedUris.delete(index);
    void resolveIndex(index).then((uri) => {
      if (uri) {
        void PlayerManager.seekToIndex(index, true);
        return;
      }
      // 解析不出来：确实不可播，走下面的跳过逻辑
      console.warn(`[player] 重试仍失败，跳过: ${track.title}`);
      skipAfterError();
    });
    return;
  }

  console.warn(`[player] 播放出错，直接跳过: ${track.title}`);
  skipAfterError();
}

/** 出错后的跳过流程（与限流/上限判断放在一起，避免和重试分支重复代码）。 */
function skipAfterError() {
  const { queue } = playerStore.getState();
  recoveryTrackHash = null;

  if (queue.length <= 1) {
    playerStore.setState({
      loading: false,
      playing: false,
      buffering: false,
      error: '这首歌无法播放',
    });
    return;
  }

  failStreak += 1;
  if (failStreak >= Math.min(queue.length, 6)) {
    console.warn('[player] 连续多首播放失败，停止自动跳过');
    return;
  }

  if (advanceTimer) {
    clearTimeout(advanceTimer);
  }
  advanceTimer = setTimeout(() => {
    advanceTimer = null;
    void skip(1, true);
  }, 400);
}

/**
 * VIP 到手后的自愈：如果**当前曲目**还停在「因缺少 VIP 而失败」上，就重新解析它并播放。
 *
 * 为什么必须限定「当前曲目 = 那条失败记录」：从失败到 VIP 到手中间隔着一次查状态 + 一次
 * 领取请求（几百毫秒到几秒），而且失败后播放器还会自动跳歌。这段里用户完全可能已经在听
 * 别的歌了，那时把他切回去，是最招人烦的一种「贴心」。用户一换歌，`vipBlockedHash`
 * 就对不上当前曲目，这里自然什么都不做。
 *
 * 为什么不直接调 loadTrackAt：自愈策略（丢掉直链 → 原地重新解析 → 再失败才跳歌）
 * 项目里只有 recoverFromPlaybackError 一份实现，复用它可以白拿「同一首二次失败才跳歌」
 * 的限流，不必再写一套跳歌逻辑。解析失败那次 playlistHashes 已被清空，所以它会走
 * `loadTrackAt` 那条路 —— 正是我们要的「拿新身份（已领到 VIP）重新解析整首」。
 *
 * 返回是否真的发起了重试（供日志/测试判断，正常路径不需要看）。
 */
export function retryVipBlockedTrack(): boolean {
  const { track, error } = playerStore.getState();
  // 没有错误态说明当前曲目并不处于「播不了」的状态：可能已经在放了，
  // 此时再重试等于把歌从头开始，纯属倒退
  if (!track || !error || track.hash !== vipBlockedHash) {
    return false;
  }

  // 必须清掉自愈标记：否则会命中上面「同一首二次失败」那条分支，
  // 用户刚领到 VIP，等来的却是自己的歌被跳过
  recoveryTrackHash = null;
  console.log(`[player] VIP 已到账，重新解析当前曲目: ${track.title}`);
  recoverFromPlaybackError();
  return true;
}

/**
 * 通知栏/锁屏/耳机的切歌命令。
 *
 * **不要在这里自己 skip**：真机日志显示，媒体卡片按下「下一首」后原生会话已经把
 * `currentMediaItemIndex` 推进了（一次命令能看到 5 个不同的原生下标），我们再随机
 * `skip()` 一次就是两次决策叠加 —— 用户看到的就是「先到某首、不播、再跳到另一首」。
 *
 * 现在的做法：跟随原生的推进（`applyNativeState` → `adoptNativeIndex` 会补解析并播放）；
 * 但如果原生其实没动（命令被会话吞掉），500ms 后兜底由 JS 切歌。
 */
function handleNativeCommand(command: 'next' | 'previous') {
  /*
   * 随机顺序现在由 JS 的洗牌袋决定，原生**不再自己推进**，所以这里直接切歌，
   * 不再有「等 500ms 看原生有没有动」的窗口 —— 那 1.2 秒正是后台按键卡顿的来源。
   * 下一首在袋里是确定的，直链也已提前预取，切过去即可播。
   */
  console.log(`[play] 原生切歌命令（${command}），由 JS 选下一首`);
  void skip(command === 'next' ? 1 : -1);
}

function ensureNativeSubscriptions() {
  if (nativeSubscriptions.length || !PlayerManager.isAvailable()) {
    return;
  }
  // 重新订阅意味着可能是新的原生会话（服务重建/热重载），之前记住的模式不再可信
  appliedPlaybackMode = null;
  nativeSubscriptions = [
    onNativeState(applyNativeState),
    onNativeCommand(handleNativeCommand),
  ];
}

/**
 * 随机播放的「洗牌袋」：一轮内不重复。
 *
 * 规则（用户指定）：把整张列表打乱，播过一首就从袋里移除；袋空了再重洗一轮
 * （重洗时排除当前这首，避免「刚播完又立刻播同一首」）。
 * 袋里存的是队列下标；队列增删（后台补齐）时会自动补齐新下标。
 */
let shuffleBag: number[] = [];
let shuffleBagLength = 0;

/** 随机模式下「已播顺序」：上一首沿它回退，而不是按列表顺序。 */
let shuffleHistory: number[] = [];
/** 当前曲目在 shuffleHistory 中的位置。 */
let shuffleCursor = -1;

/** 重置随机历史（换队列 / 重新进入随机模式 / 手动点歌时调用）。 */
function resetShuffleHistory(currentIndex: number): void {
  shuffleHistory = currentIndex >= 0 ? [currentIndex] : [];
  shuffleCursor = shuffleHistory.length - 1;
}

function reshuffle(queueLength: number, currentIndex: number): void {
  const candidates: number[] = [];
  for (let i = 0; i < queueLength; i += 1) {
    if (i !== currentIndex) {
      candidates.push(i);
    }
  }
  // Fisher-Yates
  for (let i = candidates.length - 1; i > 0; i -= 1) {
    const j = Math.floor(Math.random() * (i + 1));
    [candidates[i], candidates[j]] = [candidates[j], candidates[i]];
  }
  shuffleBag = candidates;
  shuffleBagLength = queueLength;
}

/**
 * 保证袋子与当前队列长度一致。
 *
 * - 队列**变长**（后台补齐歌单剩余曲目）：新下标单独打乱后**追加到袋尾**，
 *   已有的随机顺序保持不变 —— 这就是「一次洗牌、顺序锁定」；
 * - 队列**变短/换成别的列表**：整体重洗。
 */
function ensureShuffleBag(queueLength: number, currentIndex: number): void {
  if (shuffleBagLength > queueLength) {
    reshuffle(queueLength, currentIndex);
    return;
  }
  if (shuffleBagLength === queueLength) {
    return;
  }

  const extra: number[] = [];
  for (let i = shuffleBagLength; i < queueLength; i += 1) {
    if (i !== currentIndex) {
      extra.push(i);
    }
  }
  for (let i = extra.length - 1; i > 0; i -= 1) {
    const j = Math.floor(Math.random() * (i + 1));
    [extra[i], extra[j]] = [extra[j], extra[i]];
  }
  shuffleBag.push(...extra);
  shuffleBagLength = queueLength;
}

/**
 * 传统伪随机：**进入随机时一次洗牌，顺序锁定**。
 *
 * 已播过的按下标移除，一轮内不重复；袋空后重新洗牌（排除当前这首）。
 * 不再「优先挑已解析的歌」—— 那会让顺序随解析状态变化，
 * 出现「前面像有序、后面又乱跳」的观感。想快就靠**预取**解决，而不是改顺序。
 */
function takeFromShuffleBag(queueLength: number, currentIndex: number): number {
  ensureShuffleBag(queueLength, currentIndex);
  if (!shuffleBag.length) {
    reshuffle(queueLength, currentIndex);
  }
  return shuffleBag.shift() ?? (currentIndex + 1) % queueLength;
}

/** 预测袋里的前 n 首（不消耗袋子），供预取使用。 */
function peekShuffleBag(queueLength: number, currentIndex: number, count = 1): number[] {
  ensureShuffleBag(queueLength, currentIndex);
  if (!shuffleBag.length) {
    reshuffle(queueLength, currentIndex);
  }
  return shuffleBag.slice(0, count);
}

function pickNextIndex(step: 1 | -1, auto: boolean): number {
  const { queue, index, mode } = playerStore.getState();
  if (!queue.length) {
    return -1;
  }

  if (mode === 'shuffle' && queue.length > 1) {
    /*
     * 随机模式的两个方向语义不同（用户指定）：
     * - **下一首**：继续沿洗牌序列往下走（一轮内不重复）；
     * - **上一首**：沿「已播历史」回退 —— 刚才听过什么就倒着回去什么，
     *   而不是按列表顺序往前一首（那样会跳到完全没播过的歌）。
     *
     * 用一个 history + cursor 模拟：next 到头才从洗牌袋取新歌；
     * 回退过之后按 next 会沿历史前进，不会重新洗牌。
     */
    if (step === -1) {
      if (shuffleCursor > 0) {
        shuffleCursor -= 1;
        return shuffleHistory[shuffleCursor];
      }
      // 已经是本次随机的第一首：停在当前，不跳
      return index;
    }

    if (shuffleCursor >= 0 && shuffleCursor < shuffleHistory.length - 1) {
      shuffleCursor += 1;
      return shuffleHistory[shuffleCursor];
    }

    const picked = takeFromShuffleBag(queue.length, index);
    if (shuffleCursor >= 0) {
      // 丢弃 cursor 之后被「回退」作废的历史，再追加新歌
      shuffleHistory = shuffleHistory.slice(0, shuffleCursor + 1);
    }
    shuffleHistory.push(picked);
    shuffleCursor = shuffleHistory.length - 1;
    return picked;
  }

  return (index + step + queue.length) % queue.length;
}

/**
 * 跟随原生播放列表的下标切换（系统侧切歌）。
 * 与 [loadTrackAt] 的区别：**不重建播放列表**，因为 ExoPlayer 已经自己切过去了，
 * 重建会导致当前曲目重新加载。这里只同步 JS 侧状态并继续预解析。
 */
/** 最近一次认领的 (index,mediaId) 指纹：同一次切换被重复回调时只处理一次。 */
let lastAdoptFingerprint = '';
let lastAdoptAt = 0;

function adoptNativeIndex(index: number) {
  const fingerprint = String(index);
  const now = Date.now();
  if (fingerprint === lastAdoptFingerprint && now - lastAdoptAt < 300) {
    return;
  }
  lastAdoptFingerprint = fingerprint;
  lastAdoptAt = now;
  const { queue } = playerStore.getState();
  const track = queue[index];
  if (!track) {
    return;
  }

  playerStore.setState({
    index,
    track,
    error: '',
    /*
     * 认领原生下标时必须结束 loading：
     * 之前只要有一次 loadTrackAt 还在跑，loading 就是 true，而 applyNativeState 又用
     * `!current.loading` 挡住认领 —— 结果原生已经切到新歌、媒体卡片也对，
     * 详细页却停在上一首，等那次解析跑完（几秒）才跳过去。
     */
    loading: false,
    lyrics: [],
    lyricsStatus: 'idle',
  });
  progressStore.setState({ positionMs: 0, durationMs: track.durationMs ?? 0 });

  console.log(
    `[play] ▶ #${index + 1}/${queue.length} ${track.title} - ${track.artist ?? ''} · ${
      playerStore.getState().mode
    }（原生推进）`
  );

  /*
   * 兜底：原生自己推进到的这一首如果还没解析（预解析只备了后面一两首，跨越「换页」或
   * 连按两次下一首时可能撞上），立刻补解析并原地跳过去。
   *
   * 不补的话，ExoPlayer 会拿占位符去加载 → 报错 → 走 recoverFromPlaybackError 的
   * 「重新解析当前曲目」分支，中间要多绕一到两个往返，表现就是「卡一下」。
   */
  if (!hasFreshUri(index)) {
    /*
     * 原生推进到一首还没有直链的歌 —— 后台（JS 被冻结）时这里无法及时解析，
     * ExoPlayer 会先报错，用户看到的就是「媒体卡片切歌卡住，进软件才恢复」。
     * 记一行日志，便于统计到底有多少次是「没预取到」造成的。
     */
    console.warn(
      `[play] 原生推进到未解析曲目 #${index + 1} ${track.title}（预取未命中）`
    );
    void resolveIndex(index).then((uri) => {
      if (uri && playerStore.getState().index === index) {
        /*
         * 只「补地址」，不改播放状态：用户在媒体卡片暂停后进 App 时，
         * 这里如果无条件 seek+play 就会自己响起来。传当前 playing 保持一致。
         */
        void PlayerManager.seekToIndex(index, playerStore.getState().playing);
      }
    });
  }

  void loadLyricLines(track)
    .then((lines) => {
      if (playerStore.getState().track?.hash !== track.hash) {
        return;
      }
      playerStore.setState({
        lyrics: lines,
        lyricsStatus: lines.length ? 'ready' : 'empty',
      });
    })
    .catch(() => {
      if (playerStore.getState().track?.hash === track.hash) {
        playerStore.setState({ lyrics: [], lyricsStatus: 'empty' });
      }
    });

  prefetchAround(index);
}

async function loadTrackAt(index: number) {
  const { queue } = playerStore.getState();
  const track = queue[index];
  if (!track) {
    return;
  }

  if (advanceTimer) {
    clearTimeout(advanceTimer);
    advanceTimer = null;
  }

  const sequence = ++loadSequence;

  /*
   * 队列没变、只是这一首还没直链（例如跳到了没预取到的下标）：
   * 走「就地解析 + seek」，**不要 setPlaylist 整队重建**。
   *
   * 重建会让原生把整批 MediaItem 重新发布一次，媒体卡片的封面就会再刷一遍 ——
   * 这正是「部分歌曲封面黑两次」的第二下。
   */
  const queueUnchanged =
    playlistHashes.length > 0 &&
    playlistHashes.length === queue.length &&
    queue.every((item, i) => playlistHashes[i] === item.hash);

  if (queueUnchanged) {
    playerStore.setState({
      index,
      track,
      loading: true,
      error: '',
      lyrics: [],
      lyricsStatus: 'idle',
    });

    const uri = getResolvedUri(index) ?? (await resolveIndex(index));
    if (sequence !== loadSequence) {
      return;
    }
    if (uri) {
      // 同上：保持当前暂停/播放状态，不因为「换了地址」就自己开播
      const shouldPlay = playerStore.getState().playing;
      await PlayerManager.seekToIndex(index, shouldPlay);
      adoptNativeIndex(index);
      prefetchAround(index);
      return;
    }
    // 解析失败：继续走下面原来的重建流程（换新身份重试）
  }

  /*
   * 走到这里说明队列/曲目已经变了（`queueUnchanged` 不成立），
   * 除了清空下标映射，也必须清掉「下标→直链」与洗牌袋 ——
   * 否则新队列里同下标的歌会沿用旧直链/旧随机池，播出来是别的列表的歌。
   */
  shuffleBag = [];
  shuffleBagLength = 0;

  // 队列/曲目正在切换：先作废旧的原生下标映射。
  //
  // 这是「点了别的歌单却不切换」的根因：切换期间原生播放器仍在播旧曲并持续
  // 上报状态，而那时 playlistHashes 还是旧队列的映射，于是 applyNativeState 会
  // 按旧下标把 JS 侧曲目认领成新队列里的**错误一首**；紧接着 mediaId 校验又会
  // 拒绝后续所有事件，导致播放/暂停/切歌全部对不上。
  playlistHashes = [];
  resolvedUris.clear();
  resolvingIndexes.clear();

  playerStore.setState({
    index,
    track,
    loading: true,
    error: '',
    lyrics: [],
    lyricsStatus: 'idle',
  });
  progressStore.setState({ positionMs: 0, durationMs: track.durationMs ?? 0 });

  try {
    const source = await resolveSongSource(track);
    if (sequence !== loadSequence) {
      return;
    }

    ensureNativeSubscriptions();

    // 建立整条播放列表：当前项给真链，其余先占位。
    // 列表必须有「长度」，否则系统媒体卡片的上一首/下一首永远是灰的。
    playlistHashes = queue.map((item) => item.hash);
    resolvedUris.clear();
    resolvingIndexes.clear();
    resolvedUris.set(index, { uri: source.uri, at: Date.now() });

    const items: NativeQueueItem[] = queue.map((item, k) =>
      buildQueueItem(item, k === index ? source.uri : pendingUri(item.hash))
    );

    await PlayerManager.setPlaylist(items, index);
    // 有了原生播放列表，曲目由 ExoPlayer 推进 → 循环/随机必须同步给原生
    await applyPlaybackMode(playerStore.getState().mode);

    failStreak = 0;
    hardFailStreak = 0;
    // 当前曲目真的播出来了 → 之前那条「缺 VIP」的记录已经过期作废
    vipBlockedHash = null;
    playerStore.setState({ loading: false, playing: true, buffering: false });
    // 播放记录：排查「到底播到了哪一首 / 播放到第几页停了」时直接看这一行
    console.log(
      `[play] ▶ #${index + 1}/${queue.length} ${track.title} - ${track.artist ?? ''} · ${
        playerStore.getState().mode
      }`
    );
    if (source.durationMs > 0) {
      progressStore.setState({ durationMs: source.durationMs });
    }

    // 提前解析：先按顺序铺开，随后原生状态事件会带着真实「下一首」下标过来，
    // applyNativeState 里再按它精确补齐（随机模式靠这一步）
    prefetchAround(index);
  } catch (error) {
    if (sequence !== loadSequence) {
      return;
    }

    failStreak += 1;
    // 只有「缺 VIP」这一类值得记下来：领到 VIP 后重新解析它就可能成功。
    // 无版权/本地文件缺失就算领了 VIP 也一样放不了，记下来只会换来一次无意义的请求。
    const blockedByVip = error instanceof PlaybackUnavailableError && error.reason === 'vip';
    const hardFailure =
      error instanceof PlaybackUnavailableError &&
      (error.reason === 'copyright' || error.reason === 'local-missing');
    hardFailStreak = hardFailure ? hardFailStreak + 1 : 0;
    const reasonText = failureReasonText(error);
    vipBlockedHash = blockedByVip ? track.hash : null;

    playerStore.setState({
      loading: false,
      playing: false,
      buffering: false,
      lyricsStatus: 'empty',
      error: error instanceof Error ? error.message : '播放失败，请稍后重试',
    });

    if (blockedByVip) {
      // 放在 setState 之后：订阅方（VIP 补领）此刻读到的错误状态与 UI 一致
      notifyVipBlocked();
    }

    const { queue: currentQueue } = playerStore.getState();
    const maxStreak = Math.min(currentQueue.length, 6);
    /*
     * 无版权 / 本地缺失属于「重试也不会好」的失败：跳过上限放宽到 20 首，
     * 免得被前面几首网络失败顶满 failStreak 后，后面这类歌一直卡住不跳。
     */
    const limit = hardFailure ? Math.min(currentQueue.length, 20) : maxStreak;
    const streak = hardFailure ? hardFailStreak : failStreak;
    if (currentQueue.length > 1 && streak < limit) {
      // 日志里写清原因：用户反馈「歌放不了」时，一眼能区分是无版权还是网络
      console.warn(`[play] ⏭ 无法播放（${reasonText}），自动跳过：${track.title} - ${track.artist}`);
      // 无版权/本地缺失不重试，尽快跳过；网络类留 1.4 秒给用户看清提示
      const delay = hardFailure ? 500 : 1400;
      advanceTimer = setTimeout(() => {
        advanceTimer = null;
        void skip(1, true);
      }, delay);
    } else {
      console.warn(
        `[play] ✕ 无法播放（${reasonText}）：${track.title} - ${track.artist}，已停止自动跳过`
      );
    }
  }
}

async function loadLyricsFor(track: PlayerTrack, sequence: number) {
  try {
    const lines = await loadLyricLines(track);
    if (sequence !== loadSequence) {
      return;
    }

    playerStore.setState({
      lyrics: lines,
      lyricsStatus: lines.length ? 'ready' : 'empty',
    });
  } catch {
    if (sequence === loadSequence) {
      playerStore.setState({ lyrics: [], lyricsStatus: 'empty' });
    }
  }
}

/**
 * 切歌。
 *
 * 有了原生播放列表后，切歌可以交给 ExoPlayer（会遵循循环/随机设置），
 * 但必须**先把目标曲目的直链解析好**，否则原生会撞上占位符而失败。
 * 所以：按 JS 队列算出目标下标 → 解析直链 → replaceItem → 再让原生跳过去。
 * 解析不到时回退到「重建播放列表」的路径（那里有错误提示与自动跳过）。
 */
/**
 * 切歌串行化：同时只跑一次 skip，期间新来的请求只记下「最后一次方向」。
 *
 * 以前连按下一首会并发起 N 路「解析 → replaceItem → seek」，每路都会触发
 * 原生状态事件、又反过来驱动认领/预取 —— 快速切换时 JS 线程被这些来回打断占满，
 * 表现就是「全面屏返回手势失效、按钮点不动」（其它逻辑并没有崩，只是没机会跑）。
 */
let skipActive = false;
let skipQueued: 1 | -1 | null = null;

async function skip(step: 1 | -1, auto = false): Promise<void> {
  bumpRate('skip');
  if (skipActive) {
    // 连按只保留最后一次的方向，中间那些丢掉——它们本来也会被覆盖
    skipQueued = step;
    return;
  }

  /*
   * 「上一首」的行业惯例：已经播了 3 秒以上，先回到本曲开头，而不是直接切上一首。
   * 用户按上一首绝大多数时候是想重听开头，直接切走反而丢上下文。
   * 只有用户主动按（!auto）才这样，失败跳转之类的自动回退保持原样。
   */
  if (step === -1 && !auto && progressStore.getState().positionMs > 3000) {
    console.log('[play] ⏮ 已播放超过 3 秒，回到本曲开头');
    void PlayerManager.seekToMs(0);
    return;
  }

  skipActive = true;
  try {
    await doSkip(step, auto);
  } finally {
    skipActive = false;
    const pending = skipQueued;
    skipQueued = null;
    if (pending !== null) {
      void skip(pending, true);
    }
  }
}

async function doSkip(step: 1 | -1, auto = false, depth = 0) {
  const { queue } = playerStore.getState();
  if (queue.length === 0) {
    return;
  }

  /*
   * 快速连按下一首：每次 skip 都自增令牌，解析回来时如果已经被更晚的一次接管，
   * 就直接放弃这次 seek。否则几路解析回来会互相把播放器往回拽，
   * 表现就是「连按几下之后卡住好几秒才恢复」。
   */
  const skipToken = ++skipSeq;

  // 队列只有一首：交给原生 repeat 处理
  if (queue.length === 1) {
    await PlayerManager.seekToMs(0);
    if (step === 1) {
      await PlayerManager.resume();
    }
    return;
  }

  const targetIndex = pickNextIndex(step, auto);
  if (targetIndex < 0) {
    return;
  }

  let uri = getResolvedUri(targetIndex);
  if (!uri) {
    await resolveIndex(targetIndex);
    uri = getResolvedUri(targetIndex);
  }

  if (!uri) {
    /*
     * 目标曲目拿不到直链（无版权等）。
     *
     * 这里**不重建播放列表**：`loadTrackAt` 会清空并重新 setPlaylist，
     * 原生会话会把整批条目重新发布一遍 —— 媒体卡片/通知栏就会短暂显示别的歌
     * （用户反馈的「先跳一下再跳回来」）。直接继续往后找能播的，
     * 连跳 5 首都失败才退回重建兜底。
     */
    if (depth >= 5) {
      await loadTrackAt(targetIndex);
      return;
    }
    console.warn(`[player] 第 ${targetIndex} 首没有可用直链，继续跳过`);
    await doSkip(step, true, depth + 1);
    return;
  }

  if (skipToken !== skipSeq) {
    console.log('[play] 切歌已被更晚的操作接管，放弃本次 seek');
    return;
  }

  // JS 主动切歌要和自己"跟原生推进"区分开：两者都会进 adoptNativeIndex，
  // 日志里看起来一模一样，排查「随机模式先跳一下」时分不清是谁动的。
  console.log(
    `[play] ⏭ JS 切歌 → #${targetIndex + 1} ${queue[targetIndex]?.title ?? ''} · ${
      playerStore.getState().mode
    }（${auto ? '自动' : '手动'}）`
  );
  await PlayerManager.seekToIndex(targetIndex);
  adoptNativeIndex(targetIndex);
  prefetchAround(targetIndex);

  /*
   * 切歌看门狗：通知栏/锁屏切歌时，原生会话可能自己先动了一下（随机模式下尤其明显），
   * 我们再 seek 到目标下标后，偶尔会落在一条还没换成真实直链的占位条目上 ——
   * 表现为「卡片、歌名都换了，但一直不出声，也没有报错」。
   *
   * 2.5 秒后如果当前曲目还是它、却既没在播也没在缓冲、也没有错误，就重建这一首再播。
   * 每首歌只补救一次，避免死循环；用户手动暂停不会被误判（pause 后 playing 为 false，
   * 但这里同时要求 loading/buffering 都为 false 且无错误，才判定为「卡住」）。
   */
  const expectedHash = queue[targetIndex]?.hash;
  /** 切歌时是否在播：暂停状态下切歌不该被看门狗「救」成自动播放。 */
  const expectedPlaying = playerStore.getState().playing;
  setTimeout(() => {
    const state = playerStore.getState();
    if (
      expectedPlaying &&
      expectedHash &&
      state.track?.hash === expectedHash &&
      !state.playing &&
      !state.buffering &&
      !state.loading &&
      !state.error &&
      lastSkipWatchdogHash !== expectedHash
    ) {
      lastSkipWatchdogHash = expectedHash;
      /*
       * 只「重新 seek + 开播」，**不要 loadTrackAt**。
       *
       * loadTrackAt 会 setPlaylist 整队重建，媒体卡片会在这一刻再刷新一次封面 ——
       * 这正是「有些歌黑两下」的来源：第一下是占位→直链的 replaceItem，
       * 第二下就是看门狗触发的整队重建。条目地址早就换好了，seek 一下就能放。
       */
      console.warn('[play] ⚠ 切歌后未开始播放，重新 seek 当前曲目');
      /*
       * 必须**以原生为准**再 seek：JS 的 index 可能已经过期（后台冻结期间媒体卡片
       * 切过歌）。直接按 JS 下标 seek 会把正在播的那首换成另一首 —— 用户看到的就是
       * 「媒体卡片播 A，进软件却播 B」。原生下标和 JS 不一致时，先认领再决定。
       */
      void PlayerManager.getState()
        .then((native) => {
          if (!native) {
            return;
          }
          if (native.index !== playerStore.getState().index) {
            applyNativeState(native);
            return;
          }
          return PlayerManager.seekToIndex(native.index).then(() => PlayerManager.resume());
        })
        .catch(() => undefined);
    }
  }, 1500);
}

/** 当前队列的 generation 是否仍是 expected（供后台补齐判断队列是否已被替换/清空）。 */
export function isCurrentQueueGeneration(expected: number): boolean {
  return expected === queueGeneration;
}

export const playerActions = {
  async loadLyrics() {
    const { track, lyricsStatus } = playerStore.getState();
    if (!track || lyricsStatus !== 'idle') {
      return;
    }

    const sequence = loadSequence;
    playerStore.setState({ lyricsStatus: 'loading' });
    await loadLyricsFor(track, sequence);
  },

  /**
   * 用一批曲目建立新队列并从 startIndex 开始播放。
   * 返回本次队列的 generation，供 appendTracks 后台补齐时校验队列未被替换；
   * 无可播曲目时返回 null。
   */
  async playTracks(tracks: PlayerTrack[], startIndex = 0): Promise<number | null> {
    const playable = tracks.filter((track) => track.hash);
    if (!playable.length) {
      return null;
    }

    const targetHash = tracks[startIndex]?.hash;
    const index = Math.max(
      0,
      playable.findIndex((track) => track.hash === targetHash)
    );

    // 新队列 = 新一轮随机：历史从当前这首开始
    resetShuffleHistory(index);
    // 新队列 = 新一轮随机：洗牌袋和「下标→直链」缓存都必须清空。
    // 只清袋子不清缓存会串歌：新队列里同样下标的歌会被旧的直链缓存判成「已解析」，
    // 结果播出来的是上一条队列的歌（用户反馈「显示是歌单，播的却像每日推荐」）。
    shuffleBag = [];
    shuffleBagLength = 0;
    resolvedUris.clear();

    failStreak = 0;
    const generation = ++queueGeneration;
    playerStore.setState({ queue: playable });
    await loadTrackAt(index);
    return generation;
  },

  /**
   * 把后续分页的曲目追加到当前队列末尾（按 hash 去重）。
   * generation 与当前队列不一致（队列已被替换/清空）时不追加并返回 false。
   *
   * **原生播放列表必须一起长**：`setPlaylist` 只在开播那一刻下发一次，只加 JS 队列的话，
   * 播到已下发部分末尾时 `hasNextMediaItem()` 仍是 false —— 这就是「每日推荐第一页放完
   * 卡住、进不了第二页」的根因。
   */
  async appendTracks(tracks: PlayerTrack[], generation: number): Promise<boolean> {
    if (generation !== queueGeneration) {
      return false;
    }

    const { queue } = playerStore.getState();
    if (!queue.length) {
      return false;
    }

    const seen = new Set(queue.map((track) => track.hash));
    const fresh = tracks.filter((track) => track.hash && !seen.has(track.hash));
    if (!fresh.length) {
      return true;
    }

    // 串行化：并发追加会让「JS 队列长度」和「原生列表长度」错开
    if (appendingQueue) {
      return false;
    }
    appendingQueue = true;

    try {
      // 先让原生列表长出来，成功之后才改 JS 队列：两边一旦错开，index→hash 映射就会串位
      const items = fresh.map((track) => buildQueueItem(track, pendingUri(track.hash)));
      const appended = await PlayerManager.appendItems(items);
      if (!appended) {
        console.warn('[player] 原生播放列表追加失败，队列保持原长度（下次重建队列时会补齐）');
        return false;
      }

      // await 期间队列可能已被替换（用户点了别的歌单）：此时不要再写 JS 状态
      if (generation !== queueGeneration) {
        return false;
      }
      const current = playerStore.getState().queue;
      if (current.length !== queue.length) {
        return false;
      }

      // playlistHashes 负责把原生下标映射回 JS 曲目，必须跟着一起长
      playlistHashes = [...playlistHashes, ...fresh.map((track) => track.hash)];
      playerStore.setState({ queue: [...current, ...fresh] });
      console.log(
        `[player] 队列已补齐：${current.length} → ${current.length + fresh.length} 首（原生列表同步追加）`
      );
      return true;
    } finally {
      appendingQueue = false;
    }
  },

  async playTrackNow(track: PlayerTrack) {
    if (!track.hash) {
      return;
    }

    const { queue, index } = playerStore.getState();
    const existing = queue.findIndex((item) => item.hash === track.hash);
    if (existing >= 0) {
      await loadTrackAt(existing);
      return;
    }

    // 插播只是把歌插到当前曲目之后，不改变队列归属：
    // 歌单的后台补齐继续追加到队尾，顺序仍与歌单一致。
    const nextQueue = [...queue];
    nextQueue.splice(index + 1, 0, track);
    failStreak = 0;
    playerStore.setState({ queue: nextQueue });
    await loadTrackAt(index + 1);
  },

  pause() {
    if (!playerStore.getState().track) {
      return;
    }
    void PlayerManager.pause();
  },

  toggle() {
    const { track, playing, loading, error } = playerStore.getState();
    if (!track || loading) {
      return;
    }

    if (error) {
      void loadTrackAt(playerStore.getState().index);
      return;
    }

    if (playing) {
      void PlayerManager.pause();
      return;
    }

    const { positionMs, durationMs } = progressStore.getState();
    if (durationMs > 0 && positionMs >= durationMs - 300) {
      void PlayerManager.seekToMs(0);
    }
    void PlayerManager.resume();
  },

  next() {
    void skip(1);
  },

  previous() {
    void skip(-1);
  },

  seekToMs(positionMs: number) {
    const { track } = playerStore.getState();
    if (!track) {
      return;
    }

    const { durationMs } = progressStore.getState();
    const clamped = Math.max(0, durationMs > 0 ? Math.min(positionMs, durationMs) : positionMs);
    progressStore.setState({ positionMs: clamped });
    void PlayerManager.seekToMs(clamped);
  },

  setMode(mode: PlayMode) {
    playerStore.setState({ mode });
    if (mode === 'shuffle') {
      // 刚进入随机：历史从当前这首开始，向后才是新洗的序列
      resetShuffleHistory(playerStore.getState().index);
    }
    // 曲目由原生播放列表推进 → 循环/随机必须同步过去
    void applyPlaybackMode(mode).then(() => {
      /*
       * 模式切换后**按新模式重新预取**。
       *
       * 之前预取的「下一首」是按旧模式的 nextIndex 算的（例如顺序 → 随机），
       * 切完模式立刻按下一首，原生会用新顺序走、而缓存里备好的是旧的下一首，
       * 于是先停在别的歌上再跳。这里等原生模式真正生效后再重算一次。
       */
      console.log(`[play] 播放模式切换为 ${mode}，按新模式预取下一首`);
      void prefetchNativeNext(`模式切换为 ${mode}`);
    });
  },

  cycleMode() {
    const { mode } = playerStore.getState();
    const order: PlayMode[] = ['sequence', 'shuffle', 'single'];
    const next = order[(order.indexOf(mode) + 1) % order.length];
    playerStore.setState({ mode: next });
    if (next === 'shuffle') {
      resetShuffleHistory(playerStore.getState().index);
    }
    void applyPlaybackMode(next).then(() => {
      console.log(`[play] 播放模式切换为 ${next}，按新模式预取下一首`);
      void prefetchNativeNext(`模式切换为 ${next}`);
    });
    return next;
  },

  /**
   * 切换播放倍速。
   *
   * 设置与原生必须一起写：只写设置的话当前这首不会变速（用户以为没生效），
   * 只调原生的话下次启动就丢了。两者都不抛错（guarded），所以这里是同步返回。
   */
  setRate(rate: PlaybackRate) {
    settingsActions.setPlaybackRate(rate);
    void PlayerManager.setRate(rate);
  },

  async jumpTo(index: number) {
    const { queue, mode } = playerStore.getState();
    if (index < 0 || index >= queue.length) {
      return;
    }

    // 手动点歌 = 新的一段随机历史起点（上一首应从这首往前回退）
    if (mode === 'shuffle') {
      resetShuffleHistory(index);
    }
    await loadTrackAt(index);
  },

  removeAt(index: number) {
    const { queue, index: currentIndex } = playerStore.getState();
    if (index < 0 || index >= queue.length) {
      return;
    }

    const nextQueue = queue.filter((_, itemIndex) => itemIndex !== index);

    if (!nextQueue.length) {
      playerActions.clearQueue();
      return;
    }

    if (index === currentIndex) {
      playerStore.setState({ queue: nextQueue });
      void loadTrackAt(Math.min(index, nextQueue.length - 1));
      return;
    }

    playerStore.setState({
      queue: nextQueue,
      index: index < currentIndex ? currentIndex - 1 : currentIndex,
    });
  },

  clearQueue() {
    loadSequence += 1;
    queueGeneration += 1;
    if (advanceTimer) {
      clearTimeout(advanceTimer);
      advanceTimer = null;
    }

    // 原生 stop() 会一并清掉 MediaSession 的曲目与通知，无需再清锁屏控制。
    playerStore.setState({
      ...INITIAL_PLAYER_STATE,
      mode: playerStore.getState().mode,
    });
    progressStore.setState(INITIAL_PROGRESS_STATE);
    void PlayerManager.stop();
    // 放到 setState 之后：此时 playing=false，轮询会正确停掉
    syncProgressPolling();
  },
};

export function usePlayer(): PlayerState {
  return useSyncExternalStore(
    playerStore.subscribe,
    playerStore.getState,
    playerStore.getInitialState
  );
}

/** 仅订阅“是否有曲目”这一布尔值，供布局类组件使用，避免高频重渲染。 */
export function useHasTrack(): boolean {
  return useSyncExternalStore(
    playerStore.subscribe,
    () => Boolean(playerStore.getState().track),
    () => false
  );
}

export function usePlayerProgress(): ProgressState {
  return useSyncExternalStore(
    progressStore.subscribe,
    progressStore.getState,
    progressStore.getInitialState
  );
}

type ProgressSelection = string | number | boolean | null | undefined;

export function usePlayerProgressSelector<T extends ProgressSelection>(
  selector: (state: ProgressState) => T
): T {
  return useSyncExternalStore(
    progressStore.subscribe,
    () => selector(progressStore.getState()),
    () => selector(progressStore.getInitialState())
  );
}
