import { NativeModules, Platform } from 'react-native';

type PlayerPreviewBridge = {
  isPlayerPreviewAvailable?: () => Promise<boolean>;
  openPlayerPreview?: () => Promise<boolean>;
  /** 打开 Compose 全屏播放页；`dark` / `accent` 用于原生页首帧主题。 */
  openPlayerPage?: (dark: boolean, accent: string | null) => Promise<boolean>;
};

const bridge = Platform.OS === 'android'
  ? (NativeModules.MoeKoeSystem as PlayerPreviewBridge | undefined)
  : undefined;

export async function isPlayerPreviewAvailable(): Promise<boolean> {
  try {
    if (!bridge?.isPlayerPreviewAvailable || !bridge.openPlayerPreview) return false;
    return (await bridge.isPlayerPreviewAvailable()) === true;
  } catch {
    return false;
  }
}

export async function openPlayerPreview(): Promise<boolean> {
  try {
    return (await bridge?.openPlayerPreview?.()) === true;
  } catch {
    return false;
  }
}

/**
 * 打开 Compose 全屏播放页（Phase 1 默认入口）。
 *
 * 返回 true 表示原生页已启动；原生模块/方法不存在、Activity 不可用或启动失败时
 * 一律返回 false（不抛错），调用方据此回退到旧 React 路由 `/player`。
 */
export async function openPlayerPage(dark: boolean, accent: string | null): Promise<boolean> {
  try {
    if (!bridge?.openPlayerPage) return false;
    return (await bridge.openPlayerPage(dark === true, accent ?? null)) === true;
  } catch {
    return false;
  }
}
