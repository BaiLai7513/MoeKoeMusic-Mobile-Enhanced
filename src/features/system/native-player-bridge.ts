import { DeviceEventEmitter, Platform } from 'react-native';

import { libraryActions } from '@/features/library/store';
import { isAudioQuality } from '@/features/player/audio-quality';
import { isPlaybackRate } from '@/features/player/playback-rate';
import { PlayerManager } from '@/features/player/PlayerManager';
import { playerActions } from '@/features/player/store';
import { sleepTimerActions } from '@/features/player/sleep-timer';
import { settingsActions } from '@/features/settings/store';

/**
 * 原生 → JS 事件桥（Phase 1）。
 *
 * Compose 全屏播放页是原生页面，它不直接改 JS store，而是通过 PlayerModule.sendUiCommand
 * 发 `MoeKoePlayer:uiCommand` 事件，由这里分发到现有 JS actions —— 这样「固定伪随机重排」
 * 仍由 JS 执行，队列镜像不会和原生失同步；音质/倍速/定时也走同一条权威链路。
 *
 * 另一个方向：原生意向 / 歌单变更（NativeLibrary）完成后发 `MoeKoeLibrary:changed`，
 * 这里去抖后刷新 JS 歌单与「我喜欢」映射，让旧 React 页/我的页立即看到最新状态。
 *
 * 注意：
 * - 只在 Android RN 环境订阅；非 Android / 非 RN 环境静默跳过；
 * - 不记录事件 payload（避免把用户数据写进日志），处理失败一律静默；
 * - 重复调用 init 或开发期 Fast Refresh 重新执行模块都不会重复订阅。
 */

const UI_COMMAND_EVENT = 'MoeKoePlayer:uiCommand';
const LIBRARY_CHANGED_EVENT = 'MoeKoeLibrary:changed';

/** 歌单变更事件去抖窗口：原生写完接口后给服务端索引留一点时间，再刷新 JS 状态。 */
const LIBRARY_REFRESH_DEBOUNCE_MS = 400;

/** 第二次补刷的延迟：酷狗歌单索引实测约 1~2 秒才更新，只刷第一拍可能拿到旧列表。 */
const LIBRARY_REFRESH_FOLLOW_UP_MS = 2000;

/** 挂在 globalThis 上的订阅句柄键，用于 Fast Refresh 重载时先摘掉旧订阅。 */
const SUBSCRIPTIONS_KEY = '__moekoeNativePlayerBridgeSubscriptions__';

type Subscription = { remove?: () => void };

function asRecord(value: unknown): Record<string, unknown> | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : null;
}

/**
 * 处理 `MoeKoePlayer:uiCommand`：payload 为 `{ command, ...extras }`。
 * 所有字段都做运行时类型守卫，非法 payload 直接忽略（不抛错、不打印内容）。
 */
function handleUiCommand(payload: unknown): void {
  try {
    const data = asRecord(payload);
    if (!data) {
      return;
    }

    const command = data.command;
    if (command === 'cycleMode') {
      playerActions.cycleMode();
      return;
    }

    if (command === 'rate') {
      const rate = data.rate;
      // 只接受 PLAYBACK_RATES 里的档位，挡住 NaN/越界值污染设置与原生播放器。
      if (isPlaybackRate(rate)) {
        playerActions.setRate(rate);
      }
      return;
    }

    if (command === 'sleepTimer') {
      const action = data.action;
      if (action === 'duration') {
        const minutes = data.minutes;
        // 范围校验与 Toast 由 sleepTimerActions.start 自己负责，这里只挡非数值。
        if (typeof minutes === 'number' && Number.isFinite(minutes)) {
          sleepTimerActions.start(minutes);
        }
      } else if (action === 'track') {
        sleepTimerActions.startTrack();
      } else if (action === 'cancel') {
        sleepTimerActions.cancel();
      }
      return;
    }

    if (command === 'quality') {
      const quality = data.quality;
      if (isAudioQuality(quality)) {
        settingsActions.setQuality(quality);
        /*
         * Compose 页在前台时 RN Activity 处于 paused（PlayerModule.owner(false) → foreground=false），
         * 相邻/后续曲目由原生兜底预取解析，读的是 PlayerModule.preferredQuality（playerStoreQuality()）。
         * JS 的 syncNativeResolver 只在 JS 侧 resolveSongSource 时同步它，这里显式同步，
         * 否则在 Compose 页切音质后，原生预取仍可能按旧音质解析下一首。
         * setPreferredQuality 内部已 guarded（原生缺失/失败返回 false），这里再兜一层拒绝。
         */
        void PlayerManager.setPreferredQuality(quality).catch(() => undefined);
      }
    }
  } catch {
    // 事件处理失败保持静默，避免影响 RN 主流程；不打印 payload。
  }
}

let libraryRefreshTimer: ReturnType<typeof setTimeout> | null = null;
let libraryRefreshFollowUpTimer: ReturnType<typeof setTimeout> | null = null;

function runLibraryRefresh(): void {
  try {
    // 未登录/断网时 refresh 可能失败：这里只吞掉拒绝，状态由 library store 自行兜底。
    void libraryActions.refresh().catch(() => undefined);
  } catch {
    // 同步异常同样忽略。
  }
}

/**
 * `MoeKoeLibrary:changed` 去抖刷新。
 *
 * 分两拍：400ms 后先刷一次（界面尽快反馈），约 2 秒后再补一次 ——
 * 酷狗的歌单索引有延迟（实测新加的歌约 1~2 秒后才出现在 playlist_track_all），
 * 只刷第一拍时「我喜欢」映射 / 歌单列表可能还拿不到刚变更的曲目。
 */
function scheduleLibraryRefresh(): void {
  try {
    if (libraryRefreshTimer !== null) {
      clearTimeout(libraryRefreshTimer);
    }
    if (libraryRefreshFollowUpTimer !== null) {
      clearTimeout(libraryRefreshFollowUpTimer);
      libraryRefreshFollowUpTimer = null;
    }
    libraryRefreshTimer = setTimeout(() => {
      libraryRefreshTimer = null;
      runLibraryRefresh();
      libraryRefreshFollowUpTimer = setTimeout(() => {
        libraryRefreshFollowUpTimer = null;
        runLibraryRefresh();
      }, LIBRARY_REFRESH_FOLLOW_UP_MS);
    }, LIBRARY_REFRESH_DEBOUNCE_MS);
  } catch {
    // 定时器不可用（非 RN 环境）时静默。
  }
}

let initialized = false;

function getGlobalStore(): Record<string, unknown> {
  return globalThis as unknown as Record<string, unknown>;
}

/** 摘掉 Fast Refresh 之前那次模块实例留下的订阅（如果有）。 */
function removePreviousSubscriptions(): void {
  try {
    const previous = getGlobalStore()[SUBSCRIPTIONS_KEY] as Subscription[] | undefined;
    if (!Array.isArray(previous)) {
      return;
    }
    for (const subscription of previous) {
      try {
        subscription?.remove?.();
      } catch {
        // 旧订阅移除失败可忽略，下面会用新订阅覆盖。
      }
    }
  } catch {
    // 忽略。
  }
}

/**
 * 初始化原生 → JS 事件桥（幂等）。
 *
 * 在 `src/app/_layout.tsx` 顶层调用一次；模块加载时也会自动调用一次，重复调用安全。
 */
export function initNativePlayerBridge(): void {
  if (initialized) {
    return;
  }
  initialized = true;

  try {
    // 原生事件只来自 Android 侧；其它平台（iOS/Web）静默跳过。
    if (Platform.OS !== 'android') {
      return;
    }
    if (!DeviceEventEmitter || typeof DeviceEventEmitter.addListener !== 'function') {
      return;
    }

    // 开发期 Fast Refresh 会重新执行本模块：先摘掉旧订阅，避免同一事件被处理两次。
    removePreviousSubscriptions();

    const subscriptions: Subscription[] = [
      DeviceEventEmitter.addListener(UI_COMMAND_EVENT, handleUiCommand),
      DeviceEventEmitter.addListener(LIBRARY_CHANGED_EVENT, scheduleLibraryRefresh),
    ];
    getGlobalStore()[SUBSCRIPTIONS_KEY] = subscriptions;
  } catch {
    // 原生事件桥不可用时保持静默：旧 React 播放页与各 store 仍可独立工作。
  }
}

// 被 `_layout.tsx` 顶层 import 时自动完成一次订阅；显式再调 initNativePlayerBridge 也幂等。
initNativePlayerBridge();
