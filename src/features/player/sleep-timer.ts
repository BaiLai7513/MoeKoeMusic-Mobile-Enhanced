import { useSyncExternalStore } from 'react';

import { showToast } from '@/components/ui/toast';

import { PlayerManager } from './PlayerManager';
import { DeviceEventEmitter } from 'react-native';

/**
 * 睡眠定时（到点先淡出音量，再暂停）。
 *
 * ## 为什么状态放在模块里，而不是播放页的 useState
 *
 * 定时器的语义是「不管我现在在哪个页面（甚至已经锁屏），到点都要停」。
 * 挂在 `/player` 页面上会遇到最典型的一次误用：用户设完定时就退出播放页，
 * 页面卸载把 interval 一起带走 —— 定时看起来设上了，实际什么都不会发生。
 *
 * ## 为什么是「每秒自检」而不是 setTimeout(到点)
 *
 * 一把梭的 setTimeout 有两个坑，都在真机上必然遇到：
 * - 定的是 60 分钟，中途用户 seek / 切歌 / 暂停，`setTimeout` 不知道这些事；
 * - 应用退到后台后系统会压慢 JS 定时器，长定时的误差会累计到几十秒。
 *
 * 这里只做「读当前时间（或原生进度）→ 与目标比对」的纯检查，每次自检都是独立正确的，
 * 被压慢只会让它晚几秒动手，不会漏。
 *
 * ## 暂停时还倒计时吗？继续倒。
 *
 * 定的是「多久之后关掉播放」这件**时间**上的事，而不是「再放多久」。用户按下暂停去接电话、
 * 回来又继续听，是很正常的操作；如果暂停就冻结倒计时，他会得到一个「设了 60 分钟、
 * 结果凌晨三点还在放」的夜晚。代价是「暂停状态下到点」也会走一遍淡出 + 暂停
 * （此时本就无声，用户感知为「定时自动结束了」），之后音量会被还原，不影响下次播放。
 */

/** 固定档位时长（分钟）。与原版桌面端一致；自定义时长走 sleepTimerActions.start。 */
export const SLEEP_TIMER_MINUTES = [15, 30, 60, 90] as const;

/**
 * 自定义时长的允许范围（分钟）。
 *
 * 下限 1：0 与负数不构成「定时」；上限 720（12 小时）：再长通常意味着「设完就忘了」，
 * 到点没停反而更糟，而且 3 位数字是播放页药丸能稳住宽度的上限
 * （见 formatLongClock 的注释）。范围定义放在这里而不是面板里，
 * 是为了让「面板提示的范围 / 输入校验 / store 的兜底」永远用同一组数。
 */
export const SLEEP_TIMER_MIN_MINUTES = 1;
export const SLEEP_TIMER_MAX_MINUTES = 720;

/**
 * 淡出总时长。
 *
 * 2.5 秒是听感与「别拖太久」之间的折中：再短会有明显的「声音被拽下去」的感觉，
 * 再长又会让用户觉得暂停键反应慢。分 10 步下发，每步约 250ms，
 * 每步的变化量小到人耳听不出台阶。
 */
const FADE_MS = 2500;
const FADE_STEPS = 10;
const FADE_STEP_MS = FADE_MS / FADE_STEPS;

/**
 * 「本曲结束」在淡出之外额外留的余量。
 *
 * 这一档必须在**歌真结束之前**就淡完并暂停：ExoPlayer 到点会自动切下一首
 * （队列是整条下发的），如果我们的 pause 晚到一步，下一首会以满音量开个头再被掐掉。
 * 多留 600ms 让 pause 稳稳落在切换之前。
 */
const TRACK_END_MARGIN = 600;

/**
 * 自检间隔。
 *
 * 1 秒足够准（剩余时间显示也是秒级），又不会有明显唤醒开销；
 * 而且这个 interval **只在定时生效期间存在**，没有定时就完全不存在。
 */
const TICK_MS = 1000;

export type SleepTimerKind = 'duration' | 'track';

export type SleepTimerState = {
  /** null = 没开定时。 */
  kind: SleepTimerKind | null;
  /**
   * duration 模式下用户选的分钟数（固定档位或自定义值，1–720）。
   * 只用于在面板上打勾/回显，倒计时一律以 deadlineAt 为准。
   */
  minutes: number | null;
  /**
   * duration 模式的到点时刻（时间戳）。
   *
   * 存「终点」而不是「剩余量」：剩余量要自己每秒递减，一旦某次 tick 没跑
   * 就会永久偏差；存终点则每次都用 `终点 - 现在` 现算，天然对齐真实时间。
   * track 模式没有固定期限，恒为 null。
   */
  deadlineAt: number | null;
  /** 展示用剩余毫秒（track 模式是「当前这歌还剩多久」）。 */
  remainingMs: number;
  /** 正在淡出：UI 需要提示，也让「取消」知道要还原音量。 */
  fading: boolean;
};

const INITIAL_SLEEP_TIMER_STATE: SleepTimerState = {
  kind: null,
  minutes: null,
  deadlineAt: null,
  remainingMs: 0,
  fading: false,
};

/** 与 player / settings store 同款的极简 store（项目里没有全局状态库）。 */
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

const sleepTimerStore = createStore(INITIAL_SLEEP_TIMER_STATE);

/** Native service owns timer, fade, volume and pause. JS mirrors UI only. */
let nativeSubscription: { remove(): void } | null = null;
function subscribeNativeTimer() {
  if (nativeSubscription) return;
  nativeSubscription = DeviceEventEmitter.addListener('MoeKoePlayer:sleepTimer', (event: Record<string, unknown>) => {
    const kind = event.kind === 'duration' || event.kind === 'track' ? event.kind : null;
    sleepTimerStore.setState({ kind, minutes: kind === 'duration' && typeof event.minutes === 'number' ? event.minutes : null, deadlineAt: null, remainingMs: typeof event.remainingMs === 'number' ? event.remainingMs : 0, fading: event.fading === true });
    if (event.completed === true) showToast('睡眠定时已到，已暂停播放');
  });
}
subscribeNativeTimer();
function setTimer(action: 'duration' | 'track' | 'cancel', minutes = 0): Promise<boolean> { return PlayerManager.sleepTimer(action, minutes); }
export const sleepTimerActions = {
  start(minutes: number) { if (!Number.isFinite(minutes) || minutes < SLEEP_TIMER_MIN_MINUTES || minutes > SLEEP_TIMER_MAX_MINUTES) return; void setTimer('duration', minutes).then(ok => { if (ok) showToast('已设置：' + minutes + ' 分钟后停止播放'); }); },
  startTrack() { void setTimer('track').then(ok => { if (ok) showToast('已设置：本曲结束后停止播放'); }); },
  cancel() { void setTimer('cancel').then(ok => { if (ok) showToast('已取消睡眠定时'); }); },
};

export function useSleepTimer(): SleepTimerState {
  return useSyncExternalStore(
    sleepTimerStore.subscribe,
    sleepTimerStore.getState,
    sleepTimerStore.getInitialState
  );
}
