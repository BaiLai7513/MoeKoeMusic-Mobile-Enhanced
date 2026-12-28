package com.moekoe.music.player

import android.util.Log
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod

/**
 * RN 模块 `MoeKoeLibrary`（契约 `native/android/compose/PHASE1-ARCHITECTURE.md` §3.4）。
 *
 * 供 JS 桥调用：
 * - `openShare(hash, title, artist)`：拉起系统分享面板（[NativeLibrary.share]），成功回 `true`；
 * - `syncPreferences(quality, rate)`：把 JS 设置里的音质/倍速写入 [NativePlayerPrefs]，回 `true`；
 * - `getPreferences()`：读回 `{ quality: String, rate: Double }`（Compose 页通常直接读
 *   [NativePlayerPrefs]，此方法留给 JS/调试核对）。
 *
 * 说明：`MoeKoeLibrary:changed` 事件不经过本模块，由 [NativeLibrary] 经
 * `PlayerModule.sleepObserver` 的弱引用发出（避免 RN 上下文销毁后崩溃）。
 */
class NativeLibraryModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    override fun getName(): String = NAME

    /**
     * 分享当前歌曲：`ACTION_SEND` + `text/plain` + `createChooser(..., "分享歌曲")`。
     * 文案与 JS `src/lib/share.ts` 完全一致（拼装在 [NativeLibrary.share] 内）。
     * 用 applicationContext + `FLAG_ACTIVITY_NEW_TASK` 启动，不依赖当前 Activity。
     */
    @ReactMethod
    fun openShare(hash: String, title: String, artist: String, promise: Promise) {
        try {
            NativeLibrary.share(
                reactContext,
                NativeLibrary.Track(hash = hash, title = title, artist = artist),
            )
            promise.resolve(true)
        } catch (error: Throwable) {
            Log.w(TAG, "打开系统分享失败: ${error.javaClass.simpleName}")
            promise.reject("E_SHARE_FAILED", error.message ?: "分享失败", error)
        }
    }

    /**
     * 同步 JS 设置里的音质/倍速到原生偏好。
     * 非法值由 [NativePlayerPrefs] 回退默认（quality=320、rate=1f）；`rate` 经 Double→Float 转换
     * （合法档位 0.5/0.75/1/1.25/1.5/2 均可被 Float 精确表示）。
     */
    @ReactMethod
    fun syncPreferences(quality: String, rate: Double, promise: Promise) {
        try {
            NativePlayerPrefs.setQuality(reactContext, quality)
            NativePlayerPrefs.setRate(reactContext, rate.toFloat())
            promise.resolve(true)
        } catch (error: Throwable) {
            Log.w(TAG, "同步播放偏好失败: ${error.javaClass.simpleName}")
            promise.reject("E_PREFS_SYNC_FAILED", error.message ?: "同步偏好失败", error)
        }
    }

    /** 读回当前偏好：`{ quality: String, rate: Double }`。 */
    @ReactMethod
    fun getPreferences(promise: Promise) {
        try {
            val result = Arguments.createMap()
            result.putString("quality", NativePlayerPrefs.quality(reactContext))
            result.putDouble("rate", NativePlayerPrefs.rate(reactContext).toDouble())
            promise.resolve(result)
        } catch (error: Throwable) {
            Log.w(TAG, "读取播放偏好失败: ${error.javaClass.simpleName}")
            promise.reject("E_PREFS_READ_FAILED", error.message ?: "读取偏好失败", error)
        }
    }

    companion object {
        const val NAME = "MoeKoeLibrary"
        private const val TAG = "MoeKoeLibraryModule"
    }
}
