import { useSyncExternalStore } from 'react';
import { NativeModules, Platform } from 'react-native';

import { DEFAULT_ACCENT_ID, isAccentPresetId, type AccentPresetId } from '@/constants/accents';
import {
  DEFAULT_AUDIO_QUALITY,
  isAudioQuality,
  type AudioQuality,
} from '@/features/player/audio-quality';
import {
  DEFAULT_PLAYBACK_RATE,
  isPlaybackRate,
  type PlaybackRate,
} from '@/features/player/playback-rate';

import { readStoredAppearance, writeStoredAppearance } from './storage';

export type ThemeMode = 'system' | 'light' | 'dark';

export type SettingsState = {
  hydrated: boolean;
  themeMode: ThemeMode;
  accentId: AccentPresetId;
  /** 默认播放音质；拿不到该档位时会自动依次降级。 */
  quality: AudioQuality;
  /**
   * 播放倍速。它不只是「下次开播用」——换歌后原生播放器的 speed 可能被重置，
   * 所以播放链路每次开播都会读这份值重新贴一次（见 features/player/store.ts）。
   */
  rate: PlaybackRate;
};

const INITIAL_SETTINGS_STATE: SettingsState = {
  hydrated: false,
  themeMode: 'system',
  accentId: DEFAULT_ACCENT_ID,
  quality: DEFAULT_AUDIO_QUALITY,
  rate: DEFAULT_PLAYBACK_RATE,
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

const settingsStore = createStore(INITIAL_SETTINGS_STATE);

type NativePreferencesBridge = {
  /** 把 JS 侧音质/倍速偏好同步给原生（Compose 全屏页读 NativePlayerPrefs）；成功回 true。 */
  syncPreferences?: (quality: AudioQuality, rate: PlaybackRate) => Promise<boolean>;
};

/**
 * 把当前音质/倍速偏好同步给原生侧（`MoeKoeLibrary.syncPreferences`）。
 *
 * 设置的写入与持久化是同步热路径：这里不等待、不阻塞、不抛错；原生模块不存在
 * （旧包 / 非 Android / 测试环境）时静默忽略。Compose 全屏页据此初始化音质与倍速。
 */
function syncNativePreferences(quality: AudioQuality, rate: PlaybackRate): void {
  try {
    if (Platform.OS !== 'android') {
      return;
    }
    const bridge = NativeModules.MoeKoeLibrary as NativePreferencesBridge | undefined;
    // 可选链 + Promise.resolve：模块/方法不存在时静默跳过；返回的 Promise 失败也只吞掉、不阻塞设置写入。
    void Promise.resolve(bridge?.syncPreferences?.(quality, rate)).catch(() => undefined);
  } catch {
    // 原生桥不可用或调用失败时静默忽略，不影响设置落盘与 UI。
  }
}

function isThemeMode(value: unknown): value is ThemeMode {
  return value === 'system' || value === 'light' || value === 'dark';
}

let hydrationPromise: Promise<void> | null = null;

/** 在根布局模块作用域调用一次;UI 由 hydrated 门控,不存在与用户操作的竞态。 */
export function hydrateSettings(): Promise<void> {
  if (!hydrationPromise) {
    hydrationPromise = (async () => {
      try {
        const stored = await readStoredAppearance();
        settingsStore.setState({
          themeMode: stored && isThemeMode(stored.themeMode) ? stored.themeMode : 'system',
          accentId: stored && isAccentPresetId(stored.accentId) ? stored.accentId : DEFAULT_ACCENT_ID,
          quality:
            stored && isAudioQuality(stored.quality) ? stored.quality : DEFAULT_AUDIO_QUALITY,
          rate: stored && isPlaybackRate(stored.rate) ? stored.rate : DEFAULT_PLAYBACK_RATE,
          hydrated: true,
        });
      } catch {
        settingsStore.setState({ hydrated: true });
      }
      // 水合完成后把有效偏好同步给原生（Compose 全屏页首帧读 NativePlayerPrefs）。
      const { quality, rate } = settingsStore.getState();
      syncNativePreferences(quality, rate);
    })();
  }
  return hydrationPromise;
}

function persist() {
  const { themeMode, accentId, quality, rate } = settingsStore.getState();
  void writeStoredAppearance({ themeMode, accentId, quality, rate });
}

export const settingsActions = {
  setThemeMode(themeMode: ThemeMode) {
    settingsStore.setState({ themeMode });
    persist();
  },
  setAccentId(accentId: AccentPresetId) {
    settingsStore.setState({ accentId });
    persist();
  },
  setQuality(quality: AudioQuality) {
    settingsStore.setState({ quality });
    persist();
    // 同步给原生；用 setState 后的当前 rate，保证两者一致且不阻塞同步调用。
    syncNativePreferences(quality, settingsStore.getState().rate);
  },
  setPlaybackRate(rate: PlaybackRate) {
    settingsStore.setState({ rate });
    persist();
    syncNativePreferences(settingsStore.getState().quality, rate);
  },
};

/**
 * 同步读取当前默认音质（供播放内核使用，不走 React hook）。
 * 设置尚未 hydrate 时返回默认值，不会阻塞播放。
 */
export function getCurrentAudioQuality(): AudioQuality {
  return settingsStore.getState().quality;
}

/**
 * 同步读取当前倍速（供播放链路在开播时重新贴到原生播放器，不走 React hook）。
 * 理由同 [getCurrentAudioQuality]：开播是热路径，不能等一次状态订阅。
 */
export function getCurrentPlaybackRate(): PlaybackRate {
  return settingsStore.getState().rate;
}

export function useSettings(): SettingsState {
  return useSyncExternalStore(
    settingsStore.subscribe,
    settingsStore.getState,
    settingsStore.getInitialState
  );
}

export function useThemeMode(): ThemeMode {
  return useSyncExternalStore(
    settingsStore.subscribe,
    () => settingsStore.getState().themeMode,
    () => INITIAL_SETTINGS_STATE.themeMode
  );
}

export function useAccentId(): AccentPresetId {
  return useSyncExternalStore(
    settingsStore.subscribe,
    () => settingsStore.getState().accentId,
    () => INITIAL_SETTINGS_STATE.accentId
  );
}

export function useSettingsHydrated(): boolean {
  return useSyncExternalStore(
    settingsStore.subscribe,
    () => settingsStore.getState().hydrated,
    () => INITIAL_SETTINGS_STATE.hydrated
  );
}

export function useAudioQuality(): AudioQuality {
  return useSyncExternalStore(
    settingsStore.subscribe,
    () => settingsStore.getState().quality,
    () => INITIAL_SETTINGS_STATE.quality
  );
}

export function usePlaybackRate(): PlaybackRate {
  return useSyncExternalStore(
    settingsStore.subscribe,
    () => settingsStore.getState().rate,
    () => INITIAL_SETTINGS_STATE.rate
  );
}
