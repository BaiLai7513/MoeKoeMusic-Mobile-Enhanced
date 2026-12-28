import { AppState } from 'react-native';
import { useSyncExternalStore } from 'react';

import { getCurrentAudioQuality, getCurrentPlaybackRate, settingsActions } from '@/features/settings/store';

import {
  buildQueueItem,
  onNativeState,
  pendingUri,
  PlayerManager,
  type NativePlayerState,
  type NativeQueueItem,
} from './PlayerManager';
import { loadLyricLines } from './lyrics';
import type { PlaybackRate } from './playback-rate';
import { PlaybackUnavailableError, resolveSongSource, syncNativeResolver } from './song-url';
import type { LyricLine, LyricsStatus, PlayMode, PlayerTrack } from './types';
import { remapByHashes, restoreQueueHashes, shuffleQueueHashes } from './queue-order';

/**
 * 播放状态 store —— 路线 A（原生状态机下沉）之后的权威分布：
 *
 * - 原生 Kotlin（PlayerModule / Media3）：直链解析与预取/重试调度、播放模式与固定随机顺序、
 *   队列顺序与当前下标、playWhenReady、terminal 失败状态；通过 `MoeKoePlayer:state` 快照事件回流。
 * - 本文件：快照镜像（playerStore / progressStore）+ 用户指令转发（playerActions）+ 业务钩子
 *   （onPlaybackStart / onVipBlockedPlayback / 回前台续补）+ 终止失败后的**一次** JS 自愈
 *   （retryTerminalFailureOnce：完整 JS 兜底链 + VIP 归因/领取，这是唯一保留的 JS 解析入口）。
 *
 * 快照带 `nativeOwnsWork: true` 时走原生路径。下面标注「旧 JS 路径」的分支只在快照未声明
 * nativeOwnsWork（探测失败 / 旧原生模块）时才走到，保留作回退；真机验证通过后可删。
 */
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

const appForegroundListeners = new Set<() => void>();

/**
 * 订阅「回到前台」（AppState 变为 active）。
 *
 * 与 onPlaybackStart 同款轻量回调：用于后台被冻结/断网中断后的续做
 * （如「播放全部」的分页补齐）。订阅方异常不影响回前台的状态对齐。
 */
export function onAppForeground(listener: () => void): () => void {
  appForegroundListeners.add(listener);
  return () => {
    appForegroundListeners.delete(listener);
  };
}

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
});

let loadSequence = 0;

/*
 * 用户「想不想让它出声」的意图。
 *
 * - 点歌 / 播全部 / 重试 / 恢复 → true；显式暂停或原生侧暂停（通知栏、锁屏、耳机）→ false；
 * - 切歌解析完成、真正下发 setPlaylist / seekToIndex 时按它决定 autoPlay：解析期间用户按了
 *   暂停，结果只加载不自动起播（对齐「暂停中切歌不意外开播」）；
 * - 只用原生 playWhenReady 的「变化」来同步，避免旧曲的暂停状态把刚点歌的意图冲掉。
 */
let wantPlay = false;
let lastNativePlayWhenReady: boolean | null = null;

let modeWrites = 0;
async function applyPlaybackMode(mode: PlayMode): Promise<void> {
  modeWrites++;
  try { await PlayerManager.setPlaybackMode(mode); } finally { modeWrites--; }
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
    if (error.reason === 'risk') {
      return '账号触发安全验证';
    }
    if (error.reason === 'timeout') {
      return '解析超时';
    }
    if (error.reason === 'network') {
      return '网络异常';
    }
  }
  return '解析失败';
}
// 每次“建立新队列”都会自增；后台补齐歌单剩余曲目时靠它判断队列是否已被替换。
let queueGeneration = 0;
let baseQueueHashes: string[] = [];
let shuffleActive = false;
let shuffleSeed = 0;
let queueComplete = false;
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
const resolvedUris = new Map<string, { uri: string; at: number }>();

/** 与 `uriByHash` 保持同一个 TTL，避免两套缓存口径不一致。 */
const RESOLVED_URI_TTL_MS = 20 * 60 * 1000;

/** 取下标对应的直链；过期或不存在返回 null。 */
function getResolvedUri(index: number): string | null {
  const track = playerStore.getState().queue[index];
  if (!track || playlistHashes[index] !== track.hash) return null;
  if (track.source === 'local' && track.localUri) return track.localUri;
  const entry = resolvedUris.get(track.hash);
  if (!entry) return null;
  if (Date.now() - entry.at > RESOLVED_URI_TTL_MS) {
    resolvedUris.delete(track.hash);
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
const resolvingIndexes = new Map<string, Promise<string | null>>();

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
async function resolveIndex(index: number, epoch: number, retry = false, issuedOnly = false): Promise<string | null> {
  const { queue } = playerStore.getState();
  const track = queue[index];
  if (!track || playlistHashes[index] !== track.hash) {
    return null;
  }

  const active = resolvingIndexes.get(track.hash);
  if (active) return active;
  const cached = getResolvedUri(index);
  if (cached && !retry) {
    return cached;
  }
  // 短时间内失败太多次：不再重试，直接当不可播（避免状态事件把请求打爆）
  if (hasFailedTooOften(track.hash)) {
    return null;
  }

  const generation = queueGeneration;
  // 当前曲 = 用户意图解析（会取消更旧的当前曲解析）。预取只跟随，不取消别人。
  const priority = playerStore.getState().index === index;
  const stale = () => generation !== queueGeneration || epoch !== workEpoch || playlistHashes[index] !== track.hash ||
    (issuedOnly && playerStore.getState().index !== index && !issuedTargets.has(index));
  const task = Promise.resolve().then(async (): Promise<string | null> => {
    try {
      // 这首之前解析过（同一首歌换了下标）：直接用现成直链，省掉两次请求
      const known = !retry && readCachedUri(track.hash);
      const source = known ? { uri: known } : await resolveSongSource(track, { priority, shouldAbort: stale });
      // 期间队列可能被替换
      if (stale()) {
        return null;
      }
      if (!known) {
        uriByHash.set(track.hash, { uri: source.uri, at: Date.now() });
        if (uriByHash.size > URI_BY_HASH_LIMIT) {
          const oldest = uriByHash.keys().next().value;
          if (oldest !== undefined) {
            uriByHash.delete(oldest);
          }
        }
      }
      // 用本次要替换的下标，而不是 indexOf(hash)：队列里同一首歌可能出现两次（同 hash 两个条目），
      // indexOf 永远命中第一项，第二项就会一直停在占位符、永远播不出来。
      const resolvedIndex = index;
      if (playlistHashes[resolvedIndex] !== track.hash || stale()) return null;
      const updated = await PlayerManager.replaceItem(resolvedIndex, track, source.uri, epoch);
      if (!updated || epoch !== workEpoch || generation !== queueGeneration || playlistHashes[resolvedIndex] !== track.hash) return null;
      resolvedUris.set(track.hash, { uri: source.uri, at: Date.now() });
      // 注意：不要在这里清掉「终止失败自动自愈」的冷却记录 —— 成功一次就清零会让
      // 「出错 → 自愈成功 → 又出错 → 再自愈」无限循环（每次自愈都从头开始）。
      return source.uri;
    } catch (error) {
      if (epoch !== workEpoch || generation !== queueGeneration) return null;
      // 被取消不是失败：不计入失败次数、不写错误态（旧解析被新切歌取代是常态）。
      if (error instanceof PlaybackUnavailableError && error.reason === 'aborted') return null;
      if (error instanceof PlaybackUnavailableError && error.reason === 'vip' && playerStore.getState().track === track) {
        vipBlockedHash = track.hash;
        playerStore.setState({ error: '此曲需要 VIP 权益，请确认后重试' });
        notifyVipBlocked();
      }
      recordResolveFailure(track.hash);
      console.warn(`[player] 第 ${index} 首直链解析失败:`, error);
      return null;
    } finally {
      if (resolvingIndexes.get(track.hash) === task) resolvingIndexes.delete(track.hash);
    }
  });

  resolvingIndexes.set(track.hash, task);
  return task;
}

// The host grants the active JS worker a timeline epoch and exact candidates.
// An old resolution may finish after the host pauses; Kotlin rejects its epoch.
let workEpoch = -1;
/** 最近一次原生快照是否声明「原生拥有解析与模式调度」（路线 A）。 */
let nativeOwnsWorkFlag = false;
let handledFailure = '';
/**
 * 终止失败「自动自愈」的冷却（hash → 上次自动重试时间）。
 *
 * 旧实现用 Set、解析成功后立即清除。错误反复出现时会变成「terminal → JS 自愈成功 → 几秒后
 * 又出错 → 再自愈…」的无限循环，每次自愈都 seek 回 0 —— 听起来就是越播越卡、反复从头开始。
 * 现在同一首在冷却窗口内最多自动自愈一次；用户主动重试（loadTrackAt 重建 / playIndex retry）会清掉记录。
 */
const TERMINAL_AUTO_RETRY_COOLDOWN_MS = 5 * 60 * 1000;
const terminalRetryAt = new Map<string, number>();
/** 正在进行中的终止失败自愈（状态事件与回前台两条路径可能同时触发，必须先占位）。 */
const terminalRetryPending = new Set<string>();
let issuedTargets = new Set<number>();
function applyWorkEpoch(state: NativePlayerState) {
  issuedTargets = new Set(state.targets.map(({ index }) => index));
  if (workEpoch !== state.epoch) {
    workEpoch = state.epoch;
    resolvingIndexes.clear();
  }
}
function serviceTargets(state: NativePlayerState) {
  if (!state.jsOwnsWork) return;
  // 路线 A：原生 refresh() 已接管预取调度（前台也跑），JS 不再并发抢着解析。
  if (state.nativeOwnsWork) return;
  for (const { index, hash } of state.targets) {
    if (resolvingIndexes.size >= PREFETCH_CONCURRENCY) break;
    if (playlistHashes[index] === hash && !hasFreshUri(index)) void resolveIndex(index, state.epoch, false, true);
  }
}

let nativeOwnsProbe: Promise<boolean> | null = null;
/**
 * 路线 A：第一次切歌前可能还没收到过原生快照（nativeOwnsWorkFlag 尚未置位）。
 * 用一次 getState 探测原生是否声明「原生拥有解析/模式调度」；失败/无声明时仍走旧 JS 路径。
 */
async function ensureNativeOwnsWorkKnown(): Promise<void> {
  if (nativeOwnsWorkFlag) return;
  if (!nativeOwnsProbe) {
    nativeOwnsProbe = PlayerManager.getState()
      .then((state) => {
        if (state && state.nativeOwnsWork === true) nativeOwnsWorkFlag = true;
        return nativeOwnsWorkFlag;
      })
      .catch(() => false)
      .finally(() => {
        nativeOwnsProbe = null;
      });
  }
  await nativeOwnsProbe;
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

  // 通知「回前台」订阅方（如「播放全部」在后台被冻结/断网中断后的分页续补）。
  for (const listener of [...appForegroundListeners]) {
    try {
      listener();
    } catch (error) {
      console.warn('[player] 回前台回调异常:', error);
    }
  }

  void PlayerManager.getState()
    .then((state) => {
      if (!state) {
        return;
      }
      applyNativeState(state);
      void retryTerminalFailureOnce(state).catch(() => undefined);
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
  if (state.epoch < workEpoch) return;
  applyWorkEpoch(state);
  nativeOwnsWorkFlag = state.nativeOwnsWork === true;
  // 原生 playWhenReady 真正翻转（用户暂停 / 通知栏暂停 / 恢复 / 自动暂停）→ 同步播放意图。
  if (lastNativePlayWhenReady !== null && lastNativePlayWhenReady !== state.playWhenReady) {
    wantPlay = state.playWhenReady;
  }
  lastNativePlayWhenReady = state.playWhenReady;
  const current = playerStore.getState();

  // 系统侧切歌（通知栏/锁屏/车机/耳机）时，ExoPlayer 自己在列表里前进，
  // JS 这边要跟着换指标与曲目 —— 否则 UI 会停留在上一首。
  //
  // 但**正在切换曲目/队列时必须禁止认领**：那时原生报的还是上一首的下标，
  // 认领会把 JS 侧曲目写歪（详见 loadTrackAt 里的说明）。
  if (state.mediaId && playlistHashes[state.index] === state.mediaId &&
      current.queue[state.index]?.hash === state.mediaId && state.index !== current.index) {
    adoptNativeIndex(state.index);
  }
  if (state.mediaId && playlistHashes[state.index] === state.mediaId && state.mode && !modeWrites && current.mode !== state.mode) {
    playerStore.setState({ mode: state.mode });
  }

  const latest = playerStore.getState();
  // 切歌瞬间原生可能还在报旧曲目，mediaId 对不上就忽略，避免状态写歪。
  if (state.mediaId && latest.track && state.mediaId !== latest.track.hash) {
    return;
  }

  if (latest.playing !== state.playing || latest.buffering !== state.buffering) {
    playerStore.setState({ playing: state.playing, buffering: state.buffering });
  }
  // 播放状态一变就同步进度轮询的启停：出错停播 / 等待音源时不再每 500ms 空打原生 getState。
  syncProgressPolling();

  if (state.pendingSource) {
    // Waiting source has no loader. Join its resolver; never seek or claim a transport retry.
    if (latest.error) playerStore.setState({ error: '' });
    if (!state.playWhenReady) handledFailure = ''; // allow resume after an interrupted wait
    const key = [state.epoch, state.failureId, state.index, state.mediaId].join(':');
    if (!state.nativeOwnsWork && state.jsOwnsWork && state.playWhenReady && state.mediaId && playlistHashes[state.index] === state.mediaId && handledFailure !== key) {
      handledFailure = key;
      void recoverFromPlaybackError(state);
    }
    return;
  }
  if (state.error) {
    if (state.error !== latest.error) {
      playerStore.setState({ error: state.error, loading: false, playing: false });
    }
    const key = state.epoch + ':' + state.failureId;
    if (state.nativeOwnsWork) {
      // 路线 A：瞬时的出错/等待由原生 refresh() 自己重试；只有「终止失败」才轮到 JS 的一次自愈
      // （走完整 JS 解析链：能识别 VIP 并触发领取，也能兜底原生解析不到的曲）。
      if (state.jsOwnsWork && state.terminal && state.mediaId && playlistHashes[state.index] === state.mediaId) {
        void retryTerminalFailureOnce(state).catch(() => undefined);
      }
    } else if (state.jsOwnsWork && state.playWhenReady && state.mediaId && playlistHashes[state.index] === state.mediaId && handledFailure !== key) {
      handledFailure = key;
      void recoverFromPlaybackError(state);
    }
    return;
  }

  // 播放恢复正常 → 清错误并复位自愈标记。
  // 原生没有当前曲（如加载失败后 stop 清空旧时间线）时保留失败提示，别把错误吞掉。
  if (latest.error && state.mediaId && (!latest.track || state.mediaId === latest.track.hash)) {
    playerStore.setState({ error: '' });
  }

  // 路线 A Phase 2：随机/完整性标志以原生为准（仅在无进行中切歌时同步，避免旧快照冲掉刚设的值）。
  if (state.nativeOwnsWork && !latest.loading) {
    if (typeof state.shuffleActive === 'boolean') shuffleActive = state.shuffleActive;
    if (typeof state.queueComplete === 'boolean') queueComplete = state.queueComplete;
  }

  writeProgress(state);
  syncProgressPolling();
  // 照原生认定的下一首/上一首预解析（随机模式下这才是真正会播到的曲目）
  serviceTargets(state);
}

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

// 旧 JS 路径：前台 pending/出错时的 JS 恢复（仅 nativeOwnsWork=false 的回退；Phase 1 后原生 refresh 常驻接管）。
async function recoverFromPlaybackError(state: NativePlayerState) {
  const { track, index } = playerStore.getState();
  const generation = queueGeneration;
  if (!track || (!state.pendingSource && !await PlayerManager.claimRetry(state))) return;
  const stillCurrent = () => generation === queueGeneration && state.epoch === workEpoch &&
    playerStore.getState().track === track && playerStore.getState().index === index;
  if (!stillCurrent()) return;
  resolvedUris.delete(track.hash);
  uriByHash.delete(track.hash);
  if (!await resolveIndex(index, state.epoch, true, true) && stillCurrent()) {
    const message = vipBlockedHash === track.hash ? '此曲需要 VIP 权益，请确认后重试' : '无法获取音频，请检查网络或手动切歌';
    await PlayerManager.finishFailure(state, message);
  }
}

/**
 * 后台失败后的回前台自愈。
 *
 * 锁屏/后台时原生只做「每首 10 分钟 1 次重试」，仍失败会 finishFailure 并暂停；
 * 那时 JS 可能被冻结，收不到事件，也做不了前台策略（权益提示 / 领取后重试）。
 * 回前台拿到原生状态后：若当前曲仍是「已终止的失败态」，自动重试一次（每首最多一次）：
 * 成功就原地接着播；失败保持暂停并给出原因。不重建队列、不改动 playlistHashes。
 */
async function retryTerminalFailureOnce(state: NativePlayerState) {
  if (!state.terminal || !state.error || state.playWhenReady || !state.mediaId) {
    return;
  }
  const { track, index } = playerStore.getState();
  if (!track || state.mediaId !== track.hash || state.index !== index || terminalRetryPending.has(track.hash)) {
    return;
  }
  // 同一首在冷却窗口内只自动自愈一次。成功也不清零 —— 否则「出错→自愈成功→又出错」会无限循环
  // （每次自愈都会把播放位置带回 0，听起来就是越播越卡、反复从头开始）。
  if (Date.now() - (terminalRetryAt.get(track.hash) ?? 0) < TERMINAL_AUTO_RETRY_COOLDOWN_MS) {
    return;
  }

  /*
   * 恢复位置：终端失败前播到哪，自愈成功后要接着播，而不是从头开始。
   * 优先用原生终端快照的 positionMs（出错那一刻），其次用前台轮询到的进度（最多落后 500ms）。
   * 太靠前（<1.5s）或已接近结尾就不折腾，直接从头 / 自然结束。
   */
  const snapshotPosition = Number.isFinite(state.positionMs) ? Math.max(0, Math.round(state.positionMs)) : 0;
  const polledPosition = Math.max(0, Math.round(progressStore.getState().positionMs));
  const durationMs = Math.max(progressStore.getState().durationMs || 0, state.durationMs || 0);
  let resumeAt = Math.max(snapshotPosition, polledPosition);
  // 只有 duration 看起来合理（比 resumeAt 大）才夹一下；列表给的 duration 偶尔偏小，不能因此把位置清零。
  if (durationMs > 0 && resumeAt < durationMs) resumeAt = Math.min(resumeAt, Math.max(0, durationMs - 1000));
  if (resumeAt < 1500) resumeAt = 0;

  // 同一首的终止失败可能同时由「状态事件」与「回前台」触发：先占位，确保只跑一次
  // （两份并发重试会各自解析/seek，浪费请求，还可能让 seek 抢跑）。
  terminalRetryPending.add(track.hash);
  try {
    // 等原生 owner(true) 提交新 epoch（replaceItem 只接受 foreground 下的当前 epoch）。
    await new Promise<void>((resolve) => setTimeout(resolve, 250));
    const current = await PlayerManager.getState();
    if (!current || !current.jsOwnsWork || current.mediaId !== track.hash || current.index !== index) {
      return;
    }
    terminalRetryAt.set(track.hash, Date.now());
    resolvedUris.delete(track.hash);
    uriByHash.delete(track.hash);
    resolveFailures.delete(track.hash);
    const uri = await resolveIndex(index, current.epoch, true, true);
    if (!uri) {
      if (workEpoch === current.epoch && playerStore.getState().track?.hash === track.hash) {
        const message = vipBlockedHash === track.hash ? '此曲需要 VIP 权益，请确认后重试' : '无法获取音频，请检查网络或手动切歌';
        playerStore.setState({ loading: false, playing: false, error: message });
      }
      return;
    }
    wantPlay = true;
    if (resumeAt > 0) {
      // 先跳回出错前的位置再恢复播放；seekToIndex(index, true) 会 seekToDefaultPosition → 0。
      await PlayerManager.seekToIndex(index, false);
      await PlayerManager.seekToMs(resumeAt);
      await PlayerManager.resume();
    } else {
      await PlayerManager.seekToIndex(index, true);
    }
    adoptNativeIndex(index);
    if (resumeAt > 0) progressStore.setState({ positionMs: resumeAt });
  } finally {
    terminalRetryPending.delete(track.hash);
  }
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
  const currentTrack = playerStore.getState().track;
    if (currentTrack) resolvedUris.delete(currentTrack.hash);
  uriByHash.delete(track.hash);
  resolveFailures.delete(track.hash);
  void loadTrackAt(playerStore.getState().index, true);
  return true;
}

function ensureNativeSubscriptions() {
  if (!nativeSubscriptions.length && PlayerManager.isAvailable()) {
    nativeSubscriptions = [onNativeState(applyNativeState)];
  }
}

/**
 * 跟随原生播放列表的下标切换（系统侧切歌）。
 * 与 [loadTrackAt] 的区别：**不重建播放列表**，因为 ExoPlayer 已经自己切过去了，
 * 重建会导致当前曲目重新加载。这里只同步 JS 侧状态并继续预解析。
 */
function adoptNativeIndex(index: number) {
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

  // Address preparation must never seek back to this item or override a later pause.
  // Resolution is scheduled only by the native timeline snapshot.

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

}

async function loadTrackAt(index: number, explicitRetry = false, autoPlay?: boolean, newQueue = false) {
  const { queue } = playerStore.getState();
  const track = queue[index];
  if (!track) {
    return;
  }

  /*
   * 记录本次加载的播放意图：
   * - 显式 autoPlay（点歌 / 播全部 / 下一首兜底）→ 用户要播放；
   * - explicitRetry（重试当前曲）→ 要播放；
   * - 未指定（队列内跳转 / 删除当前项）→ 沿用当前意图（暂停中就保持暂停）。
   * 解析期间用户若暂停（JS pause/toggle 或原生通知栏/锁屏暂停），wantPlay 会被置 false，
   * 最终 setPlaylist / seekToIndex 就不会把新曲自动播出来。
   */
  if (autoPlay !== undefined) {
    wantPlay = autoPlay;
  } else if (explicitRetry) {
    wantPlay = true;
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

    const state = await PlayerManager.getState();
    if (sequence !== loadSequence) return;
    if (!state || !state.jsOwnsWork) { playerStore.setState({ loading: false }); return; }
    applyWorkEpoch(state);

    if (nativeOwnsWorkFlag) {
      // 原生 resolver 读的是它自己的 session/音质镜像（playIndex 不经过 resolveSongSource）：
      // 先同步，否则 VIP 领取 / 换号 / 改音质后的第一次跳转可能还在用旧凭据解析。
      await syncNativeResolver(getCurrentAudioQuality());
      if (sequence !== loadSequence) return;
      // 路线 A Phase 3：原地跳转/重试交给原生一步完成（有新鲜直链→直接 seek；否则原生解析→
      // installAddress→seek→按意图播放）。原生解析失败才回落重建流程（完整 JS 兜底链 + VIP 归因）。
      const result = await PlayerManager.playIndex(index, wantPlay, explicitRetry);
      if (sequence !== loadSequence) return;
      if (result?.ok) {
        adoptNativeIndex(index);
        return;
      }
      // 被更新的意图/队列变化取代：不再继续重建（否则会把用户后点的歌拽回去）。
      if (result?.reason === 'aborted' || result?.reason === 'stale') {
        playerStore.setState({ loading: false });
        return;
      }
    } else {
      const uri = explicitRetry ? await resolveIndex(index, state.epoch, true) : getResolvedUri(index) ?? (await resolveIndex(index, state.epoch));
      if (sequence !== loadSequence) {
        return;
      }
      if (uri) {
        // wantPlay 反映用户此刻的意图：解析期间暂停了就保持暂停；暂停中点歌/重试则正常起播。
        const shouldPlay = wantPlay;
        await PlayerManager.seekToIndex(index, shouldPlay);
        adoptNativeIndex(index);

        return;
      }
    }
    // 解析失败：继续走下面原来的重建流程（换新身份重试）
  }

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
    if (!nativeOwnsWorkFlag) {
      await ensureNativeOwnsWorkKnown();
      if (sequence !== loadSequence) return;
    }

    if (nativeOwnsWorkFlag) {
      /*
       * 路线 A Phase 3b：整条队列（连当前曲）都以占位下发，由原生 refresh() 以 priority 解析
       * 当前曲并安装；JS 不再预解析当前曲、也不再等解析结果才 setPlaylist。
       * 解析失败 → 原生 terminal → JS 的一次性自愈（retryTerminalFailureOnce：完整 JS 兜底链 +
       * VIP 归因/领取）。terminalRetryAt 清掉，保证这次加载失败后还有一次 JS 自愈机会。
       */
      ensureNativeSubscriptions();
      // 用户主动重新加载这首（点歌 / 重试 / 换队列）→ 清掉自动自愈的冷却，允许这次失败后再自愈一次。
      terminalRetryAt.delete(track.hash);
      // 原生 resolver 用 session/音质；原生路径不再经过 resolveSongSource，这里必须显式同步。
      await syncNativeResolver(getCurrentAudioQuality());
      if (sequence !== loadSequence) return;

      playlistHashes = queue.map((item) => item.hash);
      resolvedUris.clear();
      resolvingIndexes.clear();
      const pendingItems: NativeQueueItem[] = queue.map((item) =>
        buildQueueItem(item, (item.source === 'local' && item.localUri) || pendingUri(item.hash))
      );
      await applyPlaybackMode(playerStore.getState().mode);
      if (sequence !== loadSequence) return;
      await PlayerManager.setPlaylist(pendingItems, index, wantPlay, queueComplete, newQueue);
      if (sequence !== loadSequence) return;

      vipBlockedHash = null;
      playerStore.setState({ loading: false });
      console.log(
        `[play] ▶ #${index + 1}/${queue.length} ${track.title} - ${track.artist ?? ''} · ${
          playerStore.getState().mode
        }（原生解析中）`
      );
      return;
    }

    // ---- 旧 JS 路径（nativeOwnsWork=false 回退）：JS 先解析当前曲，再带真链 setPlaylist ----
    const source = await resolveSongSource(track, {
      priority: true,
      shouldAbort: () => sequence !== loadSequence,
    });
    if (sequence !== loadSequence) {
      return;
    }

    ensureNativeSubscriptions();

    // 建立整条播放列表：当前项给真链，其余先占位。
    // 列表必须有「长度」，否则系统媒体卡片的上一首/下一首永远是灰的。
    playlistHashes = queue.map((item) => item.hash);
    resolvedUris.clear();
    resolvingIndexes.clear();
    resolvedUris.set(track.hash, { uri: source.uri, at: Date.now() });

    const items: NativeQueueItem[] = queue.map((item, k) =>
      buildQueueItem(item, k === index ? source.uri : (item.source === 'local' && item.localUri || pendingUri(item.hash)))
    );

    await applyPlaybackMode(playerStore.getState().mode);
    if (sequence !== loadSequence) return;
    // 解析/建列表期间用户可能已按暂停：按最新意图决定是否自动起播。
    await PlayerManager.setPlaylist(items, index, wantPlay, queueComplete, newQueue);
    if (sequence !== loadSequence) return;

    // 当前曲目真的播出来了 → 之前那条「缺 VIP」的记录已经过期作废
    vipBlockedHash = null;
    playerStore.setState({ loading: false });
    // 播放记录：排查「到底播到了哪一首 / 播放到第几页停了」时直接看这一行
    console.log(
      `[play] ▶ #${index + 1}/${queue.length} ${track.title} - ${track.artist ?? ''} · ${
        playerStore.getState().mode
      }`
    );
    if (source.durationMs > 0) {
      progressStore.setState({ durationMs: source.durationMs });
    }

  } catch (error) {
    if (sequence !== loadSequence) {
      return;
    }
    // 被新的切歌/队列替换取消：不是失败，静默退出，不写错误态。
    if (error instanceof PlaybackUnavailableError && error.reason === 'aborted') {
      playerStore.setState({ loading: false });
      return;
    }

    /*
     * 重建队列失败时，原生可能还在播「上一首 / 旧队列」：此时 JS 已切到新曲目标、
     * playlistHashes 已清空，旧曲的状态事件会被 mediaId 校验全部丢弃 —— 不处理的话
     * 声音还在放旧曲、界面却停在「新曲失败并暂停」，而且按播放/暂停只会重试新曲，停不掉旧曲。
     * 这里直接停掉原生会话（清空旧时间线/通知），让「失败并暂停」与真实状态一致；
     * 之后重试 / 上下一首会走重建流程恢复。不用 pause：暂停会留下旧队列，按播放又会响旧曲。
     */
    await PlayerManager.stop();
    playlistHashes = [];
    resolvedUris.clear();
    resolvingIndexes.clear();
    wantPlay = false;

    // 只有「缺 VIP」这一类值得记下来：领到 VIP 后重新解析它就可能成功。
    // 无版权/本地文件缺失就算领了 VIP 也一样放不了，记下来只会换来一次无意义的请求。
    const blockedByVip = error instanceof PlaybackUnavailableError && error.reason === 'vip';
    const reasonText = failureReasonText(error);
    vipBlockedHash = blockedByVip ? track.hash : null;

    playerStore.setState({
      loading: false,
      playing: false,
      buffering: false,
      lyricsStatus: 'empty',
      error: `${reasonText}，请重试或手动切歌`,
    });
    syncProgressPolling();

    if (blockedByVip) {
      // 放在 setState 之后：订阅方（VIP 补领）此刻读到的错误状态与 UI 一致
      notifyVipBlocked();
    }

    console.warn(`[play] ${reasonText}，保持当前曲目:`, error);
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

/** A relative command is executed once by Media3, against its live timeline. */
async function skip(step: 1 | -1): Promise<void> {
  const { queue, index } = playerStore.getState();
  if (!queue.length) return;
  if (!playlistHashes.length) {
    // No native timeline yet: recover a failed first URL before installing the queue.
    // 用户按了上/下一首 = 播放意图：恢复成功后应直接出声。
    await loadTrackAt((index + step + queue.length) % queue.length, false, true);
    return;
  }
  await PlayerManager.skip(step);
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
  async playTracks(tracks: PlayerTrack[], startIndex = 0, isCompleteQueue = true): Promise<number | null> {
    const playable = tracks.filter((track) => track.hash);
    if (!playable.length) {
      return null;
    }

    const targetHash = tracks[startIndex]?.hash;
    const index = Math.max(
      0,
      playable.findIndex((track) => track.hash === targetHash)
    );

    // 新队列不得复用旧下标的直链。
    resolvedUris.clear();

    const generation = ++queueGeneration;
    resolvingIndexes.clear();
    shuffleActive = false;
    baseQueueHashes = playable.map((track) => track.hash);
    queueComplete = isCompleteQueue;
    playerStore.setState({ queue: playable, mode: playerStore.getState().mode === 'shuffle' ? 'sequence' : playerStore.getState().mode });
    await loadTrackAt(index, false, true, true);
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
  async appendTracks(tracks: PlayerTrack[], generation: number, completeAfterAppend = false): Promise<boolean> {
    if (generation !== queueGeneration) {
      return false;
    }

    const { queue } = playerStore.getState();
    if (!queue.length) {
      return false;
    }

    const seen = new Set(queue.map((track) => track.hash));
    const fresh = tracks.filter((track) => track.hash && !seen.has(track.hash));
    if (shuffleActive && fresh.length) {
      playerStore.setState({ error: '随机队列正在播出，暂不支持追加分页' });
      return false;
    }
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
      const items = fresh.map((track) => buildQueueItem(track, (track.source === 'local' && track.localUri || pendingUri(track.hash))));
      const appended = await PlayerManager.appendItems(items, completeAfterAppend);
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
      baseQueueHashes = [...baseQueueHashes, ...fresh.map(track => track.hash)];
      queueComplete = completeAfterAppend;
      void PlayerManager.getState().then(state => { if (state && generation === queueGeneration) applyNativeState(state); });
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
      // 「点歌」是明确的播放意图：暂停中点同一队列里的歌也应开始播放。
      await loadTrackAt(existing, false, true);
      return;
    }

    // 插播只是把歌插到当前曲目之后，不改变队列归属：
    // 歌单的后台补齐继续追加到队尾，顺序仍与歌单一致。
    const nextQueue = [...queue];
    nextQueue.splice(index + 1, 0, track);
    playerStore.setState({ queue: nextQueue });
    await loadTrackAt(index + 1, false, true);
  },

  pause() {
    if (!playerStore.getState().track) {
      return;
    }
    wantPlay = false;
    void PlayerManager.pause();
  },

  toggle() {
    const { track, playing, loading, error } = playerStore.getState();
    if (!track) {
      return;
    }

    if (loading) {
      // 解析/切换中：只记录「用户要暂停」，并停掉还在响的旧曲；晚到的解析结果
      // 会按 wantPlay=false 只加载不起播（避免「点了暂停，结果自己又响了」）。
      wantPlay = false;
      void PlayerManager.pause();
      return;
    }

    if (error) {
      void loadTrackAt(playerStore.getState().index, true);
      return;
    }

    if (playing) {
      wantPlay = false;
      void PlayerManager.pause();
      return;
    }

    wantPlay = true;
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

  async setMode(mode: PlayMode): Promise<boolean> {
    const state = playerStore.getState();
    const queue = state.queue;
    if (mode === state.mode || !queue.length) return true;
    const current = queue[state.index];
    if (!current) return false;

    if (nativeOwnsWorkFlag) {
      // 路线 A Phase 2：模式切换 + 固定随机/恢复原序由原生统一规划并原子重排；
      // JS 只按原生返回的 hash 顺序重排自己的元数据镜像（不再自己算 shuffle）。
      const result = await PlayerManager.switchMode(mode);
      if (!result) return false;
      if (!result.ok) {
        if (result.reason === 'incomplete') playerStore.setState({ error: '随机模式需先加载完整播放列表' });
        return false;
      }
      if (result.order?.length) {
        let reordered;
        try {
          reordered = remapByHashes(queue, result.order);
        } catch {
          return false;
        }
        playlistHashes = [...result.order];
        if (result.base) baseQueueHashes = [...result.base];
        shuffleActive = result.shuffleActive === true;
        queueGeneration += 1;
        resolvingIndexes.clear();
        resolvedUris.clear();
        const nextIndex =
          typeof result.index === 'number' && result.index >= 0
            ? result.index
            : result.order.indexOf(current.hash);
        playerStore.setState({
          queue: reordered,
          index: nextIndex,
          track: current,
          mode: result.mode ?? mode,
          error: '',
        });
      } else {
        shuffleActive = result.shuffleActive === true;
        playerStore.setState({ mode: result.mode ?? mode, error: '' });
      }
      const latest = await PlayerManager.getState();
      if (latest) applyNativeState(latest);
      return true;
    }

    // ---- 旧 JS 路径：JS 自己规划随机顺序 / 调 reorderItems（仅 nativeOwnsWork=false 的回退）----
    if (mode === 'shuffle' && !shuffleActive) {
      // Do not claim the unseen paginated tail is shuffled. Fail closed until the
      // complete queue is loaded, leaving native and JS modes unchanged.
      const native = await PlayerManager.getState();
      if (!queueComplete || !native || playlistHashes.length !== queue.length || native.mediaId !== current.hash) {
        playerStore.setState({ error: '随机模式需先加载完整播放列表' });
        return false;
      }
      const base = baseQueueHashes.length ? [...baseQueueHashes] : queue.map(track => track.hash);
      let ids: string[];
      try { ids = shuffleQueueHashes(base, current.hash, ++shuffleSeed); }
      catch { return false; }
      if (ids.length !== queue.length || ids.some((id, i) => !playlistHashes.includes(id))) return false;
      const ok = await PlayerManager.reorderItems(ids, current.hash, native.epoch, 'shuffle');
      if (!ok) return false;
      const reordered = remapByHashes(queue, ids);
      baseQueueHashes = base;
      shuffleActive = true;
      playlistHashes = [...ids];
      queueGeneration += 1;
      resolvingIndexes.clear();
      resolvedUris.clear();
      playerStore.setState({ queue: reordered, index: ids.indexOf(current.hash), track: current, mode: 'shuffle', error: '' });
      const latest = await PlayerManager.getState();
      if (latest?.mediaId === current.hash) {
        workEpoch = latest.epoch;
        issuedTargets = new Set(latest.targets.map(target => target.index));
        writeProgress(latest);
        serviceTargets(latest);
      }
      return true;
    }

    if (mode === 'sequence' && shuffleActive) {
      const base = restoreQueueHashes(baseQueueHashes, current.hash);
      if (base.length !== queue.length) return false;
      const native = await PlayerManager.getState();
      if (!native) return false;
      const ok = await PlayerManager.reorderItems(base, current.hash, native.epoch, 'sequence');
      if (!ok) return false;
      const reordered = remapByHashes(queue, base);
      playlistHashes = [...base];
      shuffleActive = false;
      baseQueueHashes = [];
      queueGeneration += 1;
      resolvingIndexes.clear();
      resolvedUris.clear();
      playerStore.setState({ queue: reordered, index: base.indexOf(current.hash), track: current, mode: 'sequence', error: '' });
      const latest = await PlayerManager.getState();
      if (latest?.mediaId === current.hash) {
        workEpoch = latest.epoch;
        issuedTargets = new Set(latest.targets.map(target => target.index));
        writeProgress(latest);
        serviceTargets(latest);
      }
      return true;
    }

    await applyPlaybackMode(mode);
    playerStore.setState({ mode });
    return true;
  },

  cycleMode() {
    const { mode } = playerStore.getState();
    const order: PlayMode[] = ['sequence', 'shuffle', 'single'];
    const next = order[(order.indexOf(mode) + 1) % order.length];
    void playerActions.setMode(next);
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
    const { queue } = playerStore.getState();
    if (index < 0 || index >= queue.length) {
      return;
    }

    await loadTrackAt(index);
  },

  removeAt(index: number) {
    const { queue, index: currentIndex } = playerStore.getState();
    if (index < 0 || index >= queue.length) {
      return;
    }

    const nextQueue = queue.filter((_, itemIndex) => itemIndex !== index);

    if (shuffleActive) {
      playerStore.setState({ error: '随机播放期间暂不支持删除队列曲目' });
      return;
    }
    baseQueueHashes = nextQueue.map(track => track.hash);

    if (shuffleActive) {
      // Do not mutate one side of the Media3/base permutation until an ID-based delete transaction exists.
      playerStore.setState({ error: '随机播放期间暂不支持删除队列曲目' });
      return;
    }
    if (!shuffleActive) baseQueueHashes = nextQueue.map(track => track.hash);

    if (!nextQueue.length) {
      playerActions.clearQueue();
      return;
    }

    if (index === currentIndex) {
      playerStore.setState({ queue: nextQueue });
      void loadTrackAt(Math.min(index, nextQueue.length - 1));
      return;
    }

    const removed = queue[index];
    const generation = queueGeneration;
    void PlayerManager.removeItem(index, removed.hash).then((ok) => {
      if (!ok || generation !== queueGeneration || playerStore.getState().queue !== queue) return;
      const current = playerStore.getState();
      playlistHashes = nextQueue.map((item) => item.hash);
      resolvedUris.clear();
      resolvingIndexes.clear();
      playerStore.setState({ queue: nextQueue, index: nextQueue.findIndex((item) => item === current.track) });
      void PlayerManager.getState().then((state) => { if (state) applyNativeState(state); });
    });
  },

  clearQueue() {
    loadSequence += 1;
    queueGeneration += 1;

    playlistHashes = [];
    resolvedUris.clear();
    resolvingIndexes.clear();
    wantPlay = false;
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
