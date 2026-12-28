package com.moekoe.music.player

/**
 * 仅用于 `scripts/native-library-tests` 的独立 kotlinc 回归（**不参与 App 构建**）。
 *
 * `NativeLibrary.kt` 依赖同模块 `PlayerModule` 的：
 * - `sleepObserver.get()?.emitNativeEvent(name, payload)`（发 `MoeKoeLibrary:changed`）
 * - `resolverSession`（登录态）
 *
 * 真实 `PlayerModule.kt` 会引入 Media3 / React Native 依赖，独立回归编不了；
 * 这里提供同包最小桩，仅满足 `NativeLibrary.kt` 的编译符号。`Runner.kt` 只跑纯逻辑，
 * 不会调用任何 `PlayerModule` 方法，也不会触发事件/网络。
 *
 * 注意：不要把本文件与真实 `PlayerModule.kt` 一起编译（会重复定义 `PlayerModule`）。
 */
internal class PlayerModule {
    internal fun emitNativeEvent(name: String, payload: Any?) = Unit

    companion object {
        @Volatile
        internal var sleepObserver = java.lang.ref.WeakReference<PlayerModule>(null)

        @Volatile
        var resolverSession: Map<String, String> = emptyMap()
    }
}
