package com.moekoe.music.compose

/**
 * 播放页用到的纯格式化/常量（不依赖 Android，方便在服务端/单测环境中复用）。
 * 文案与旧 React 页（`src/lib/format.ts`、`src/features/player/audio-quality.ts`、
 * `src/features/player/playback-rate.ts`、`src/features/player/sleep-timer.ts`）保持一致。
 */

/** 音质档位（升序，与 `AUDIO_QUALITIES` 一致）。 */
internal data class QualityOption(val value: String, val label: String, val hint: String)

internal val QUALITY_OPTIONS: List<QualityOption> = listOf(
    QualityOption("128", "标准", "128 kbps"),
    QualityOption("320", "高品", "320 kbps"),
    QualityOption("flac", "FLAC", "无损"),
    QualityOption("high", "Hi-Res", "高解析"),
    QualityOption("viper_atmos", "全景声", "蝰蛇全景声"),
    QualityOption("viper_clear", "超清", "蝰蛇超清"),
    QualityOption("viper_tape", "母带", "蝰蛇母带"),
)

/** 倍速档位（与 `PLAYBACK_RATES` 一致）。 */
internal val RATE_OPTIONS: List<Float> = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

/** 睡眠定时固定档位（分钟），与 `SLEEP_TIMER_MINUTES` 一致。 */
internal val SLEEP_MINUTE_OPTIONS: List<Int> = listOf(15, 30, 60, 90)

/** 音质展示名；未知值原样返回，不崩。 */
internal fun qualityLabel(value: String): String =
    QUALITY_OPTIONS.firstOrNull { it.value == value }?.label ?: value

/** 倍速展示：整数补一位小数（`1.0×`/`2.0×`），其它保留原精度（`0.75×`/`1.25×`），对齐 JS `formatPlaybackRate`。 */
internal fun formatRate(rate: Float): String {
    if (!rate.isFinite() || rate <= 0f) return "1.0×"
    val integer = rate.toInt()
    return if (rate == integer.toFloat()) "${integer}.0×" else "${rate}×"
}

/** 歌曲进度：`m:ss`（超过 60 分钟继续累加分钟，与 JS `formatClock` 一致）。 */
internal fun formatClock(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "$minutes:${seconds.toString().padStart(2, '0')}"
}

/** 长倒计时：不足 1 小时 `m:ss`，满 1 小时 `h:mm:ss`（与 JS `formatLongClock` 一致）。 */
internal fun formatLongClock(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours <= 0L) {
        "$minutes:${seconds.toString().padStart(2, '0')}"
    } else {
        "$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    }
}
