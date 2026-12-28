package com.moekoe.music.player

import android.content.Context
import android.content.SharedPreferences
import kotlin.math.abs

/**
 * 原生播放器的本地偏好：音质（quality）与倍速（rate）。
 *
 * 契约见 `native/android/compose/PHASE1-ARCHITECTURE.md` §3.2：
 * - SharedPreferences 名 [PREFS_NAME]（普通偏好，不含敏感数据）；
 * - quality 合法值：`128 / 320 / flac / high / viper_atmos / viper_clear / viper_tape`，非法回退 [DEFAULT_QUALITY]；
 * - rate 合法值：`0.5 / 0.75 / 1 / 1.25 / 1.5 / 2`，非法回退 [DEFAULT_RATE]。
 *
 * 写入方：
 * - JS `src/features/settings/store.ts` 在水合与 `setQuality`/`setPlaybackRate` 后经
 *   `MoeKoeLibrary.syncPreferences(quality, rate)` 同步（[NativeLibraryModule]）；
 * - Compose 全屏页切音质/倍速时直接调用 [setQuality]/[setRate]。
 * 读取方：Compose 全屏页初始化（[quality]/[rate]）与 [NativeLibraryModule.getPreferences]。
 *
 * 读写都做合法值校验：坏值（旧版本/外部手改/类型被写坏）一律按默认值处理，
 * 不向调用方抛异常。SharedPreferences 本身线程安全；这里用 `apply()` 异步落盘，
 * 同一进程内后续读取立即可见。
 */
object NativePlayerPrefs {
    const val DEFAULT_QUALITY = "320"
    const val DEFAULT_RATE = 1f

    private const val PREFS_NAME = "moekoe_native_player_prefs"
    private const val KEY_QUALITY = "quality"
    private const val KEY_RATE = "rate"
    private const val RATE_EPSILON = 1e-4f

    /** 与契约 §3.2 一致；不要用其它顺序/别名（JS 侧 AudioQuality 同集合）。 */
    private val VALID_QUALITIES = setOf(
        "128",
        "320",
        "flac",
        "high",
        "viper_atmos",
        "viper_clear",
        "viper_tape",
    )

    /** 与契约 §3.2 一致（均为二进制可精确表示的 Float）。 */
    private val VALID_RATES = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

    fun quality(context: Context): String {
        val prefs = prefs(context) ?: return DEFAULT_QUALITY
        val stored = runCatching { prefs.getString(KEY_QUALITY, null) }.getOrNull()
        return normalizeQuality(stored)
    }

    fun setQuality(context: Context, quality: String) {
        val prefs = prefs(context) ?: return
        val value = normalizeQuality(quality)
        runCatching { prefs.edit().putString(KEY_QUALITY, value).apply() }
    }

    fun rate(context: Context): Float {
        val prefs = prefs(context) ?: return DEFAULT_RATE
        // 旧版本/异常写入可能不是 Float（例如被写成 String），getFloat 会抛 ClassCastException，按默认值处理。
        val stored = runCatching { prefs.getFloat(KEY_RATE, DEFAULT_RATE) }.getOrNull()
        return normalizeRate(stored ?: DEFAULT_RATE)
    }

    fun setRate(context: Context, rate: Float) {
        val prefs = prefs(context) ?: return
        val value = normalizeRate(rate)
        runCatching { prefs.edit().putFloat(KEY_RATE, value).apply() }
    }

    /** 纯函数：非法/缺失 quality 回退默认 `320`。 */
    internal fun normalizeQuality(value: String?): String =
        if (value != null && value in VALID_QUALITIES) value else DEFAULT_QUALITY

    /** 纯函数：非法/NaN/Infinity rate 回退默认 `1f`；合法值取规范常量。 */
    internal fun normalizeRate(value: Float): Float =
        VALID_RATES.firstOrNull { abs(it - value) <= RATE_EPSILON } ?: DEFAULT_RATE

    /**
     * 取 `MODE_PRIVATE` 偏好；Context 异常（极少数 mock/已销毁场景）返回 null，
     * 由调用方回退默认值，保证读不崩、写不抛。
     */
    private fun prefs(context: Context): SharedPreferences? = runCatching {
        val appContext = context.applicationContext ?: context
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }.getOrNull()
}
