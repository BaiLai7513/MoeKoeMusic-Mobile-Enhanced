package com.moekoe.music.compose

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import kotlin.math.roundToInt

/**
 * 全屏播放页的配色。
 *
 * 对齐 JS 侧 `src/constants/theme.ts` + `src/constants/accents.ts` 的派生规则：
 * - 亮色：`playerTop = tint(accent, 0.91)`，`gradientStart = tint(accent, 0.30)`，`gradientEnd = accent`；
 * - 暗色：`playerTop = mix(accent, #0E0F16, 0.90)`，`placeholderStart = mix(accent, #0E0F16, 0.86)`；
 *   渐变仍取该预设「亮色」基色（accents.ts 里 `shared` 固定用 `light`），所以粉色的暗色渐变
 *   与旧页一样是 #FF8AC2 → #FF5C9E 这一族，而不是拿暗色强调色硬拉亮。
 * - 强调色由 Intent extra `"accent"`（`#RRGGBB`）传入；缺失或解析失败回退到内置粉色预设。
 *
 * 这里的颜色只服务于原生全屏页，不写回 JS 主题，也不影响旧 React 播放页。
 */
@Immutable
data class PlayerPalette(
    val dark: Boolean,
    val accent: Color,
    val accentPressed: Color,
    val accentSoft: Color,
    val accentBorder: Color,
    val onAccent: Color,
    val gradientStart: Color,
    val gradientEnd: Color,
    val background: Color,
    val card: Color,
    val cardAlt: Color,
    val border: Color,
    val text: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val placeholderStart: Color,
    val placeholderEnd: Color,
    val danger: Color,
    val dangerSoft: Color,
    val playerTop: Color,
    val playerBottom: Color,
)

/** 页面内读配色：Activity 在 `setContent` 里按 dark/accent 提供，子组件无需层层透传。 */
internal val LocalPlayerPalette = staticCompositionLocalOf { playerPalette(dark = true, accentHex = null) }

/**
 * 把 Intent 的 `dark` / `accent` 换算成一套配色。
 *
 * 纯函数（无 Android 依赖），便于排查与复用；同一 (dark, accentHex) 返回相等的值，
 * 供 `remember(dark, accentHex)` 缓存。
 */
internal fun playerPalette(dark: Boolean, accentHex: String?): PlayerPalette {
    val providedRgb = parseAccentHex(accentHex)
    val preset = providedRgb?.let { rgb ->
        ACCENT_PRESETS.firstOrNull { (light, darkColor) ->
            hexRgb(if (dark) darkColor else light) == rgb
        }
    }
    // 实际强调色：传了合法值就用传入值，否则用内置粉色（亮/暗各一份，和 theme.ts 一致）。
    val accentRgb = providedRgb ?: hexRgb(if (dark) DEFAULT_DARK_ACCENT else DEFAULT_LIGHT_ACCENT)
    // 渐变基色：命中预设时用预设亮色；自定义强调色就用自己；缺省用默认亮色。
    val gradientBaseRgb = when {
        preset != null -> hexRgb(preset.first)
        providedRgb != null -> providedRgb
        else -> hexRgb(DEFAULT_LIGHT_ACCENT)
    }

    return if (dark) {
        val baseRgb = hexRgb("#0E0F16")
        PlayerPalette(
            dark = true,
            accent = opaque(accentRgb),
            accentPressed = opaque(tint(accentRgb, 0.16f)),
            accentSoft = alpha(accentRgb, 0.14f),
            accentBorder = alpha(accentRgb, 0.32f),
            onAccent = opaque(shade(accentRgb, 0.87f)),
            gradientStart = opaque(tint(gradientBaseRgb, 0.30f)),
            gradientEnd = opaque(gradientBaseRgb),
            background = opaque(baseRgb),
            card = opaque(hexRgb("#181A24")),
            cardAlt = opaque(hexRgb("#20222F")),
            border = Color.White.copy(alpha = 0.07f),
            text = opaque(hexRgb("#F4F5F9")),
            textSecondary = opaque(hexRgb("#A6ABBD")),
            textTertiary = opaque(hexRgb("#6F7488")),
            placeholderStart = opaque(mixRgb(accentRgb, baseRgb, 0.86f)),
            placeholderEnd = opaque(hexRgb("#1E2233")),
            danger = opaque(hexRgb("#FF6369")),
            dangerSoft = alpha(hexRgb("#FF6369"), 0.14f),
            playerTop = opaque(mixRgb(accentRgb, baseRgb, 0.90f)),
            playerBottom = opaque(baseRgb),
        )
    } else {
        val baseRgb = hexRgb("#F7F7FA")
        PlayerPalette(
            dark = false,
            accent = opaque(accentRgb),
            accentPressed = opaque(shade(accentRgb, 0.08f)),
            accentSoft = alpha(accentRgb, 0.10f),
            accentBorder = alpha(accentRgb, 0.24f),
            onAccent = Color.White,
            gradientStart = opaque(tint(gradientBaseRgb, 0.30f)),
            gradientEnd = opaque(gradientBaseRgb),
            background = opaque(baseRgb),
            card = Color.White,
            cardAlt = opaque(hexRgb("#F1F2F6")),
            border = alpha(hexRgb("#111827"), 0.06f),
            text = opaque(hexRgb("#12131F")),
            textSecondary = opaque(hexRgb("#6E7386")),
            textTertiary = opaque(hexRgb("#9DA2B3")),
            placeholderStart = opaque(tint(accentRgb, 0.83f)),
            placeholderEnd = opaque(hexRgb("#E9EBFF")),
            danger = opaque(hexRgb("#E5484D")),
            dangerSoft = alpha(hexRgb("#E5484D"), 0.10f),
            playerTop = opaque(tint(accentRgb, 0.91f)),
            playerBottom = opaque(baseRgb),
        )
    }
}

/** 解析 `#RRGGBB`（容忍首尾空白与省略 `#`）；非法/空值返回 null，由调用方回退默认强调色。 */
internal fun parseAccentHex(raw: String?): Int? {
    if (raw == null) return null
    val text = raw.trim().removePrefix("#")
    if (text.length != 6) return null
    for (ch in text) {
        val hex = when (ch) {
            in '0'..'9' -> true
            in 'a'..'f' -> true
            in 'A'..'F' -> true
            else -> false
        }
        if (!hex) return null
    }
    return text.toIntOrNull(16)
}

private const val DEFAULT_LIGHT_ACCENT = "#FF5C9E"
private const val DEFAULT_DARK_ACCENT = "#FF7EB6"

/** 与 `src/constants/accents.ts` 的 ACCENT_PRESETS 一致的 (light, dark) 表。 */
private val ACCENT_PRESETS: List<Pair<String, String>> = listOf(
    "#FF5C9E" to "#FF7EB6", // 樱花粉
    "#3D8BFF" to "#66A3FF", // 海空蓝
    "#8B5CF6" to "#A37EF8", // 星紫
    "#12B886" to "#44C79F", // 薄荷绿
    "#00B8D9" to "#36C7E1", // 湖水青
    "#FF7A45" to "#FF966C", // 落日橙
)

private fun hexRgb(hex: String): Int = (parseAccentHex(hex) ?: 0).and(0xFFFFFF)

private fun opaque(rgb: Int): Color = Color(
    red = ((rgb shr 16) and 0xFF) / 255f,
    green = ((rgb shr 8) and 0xFF) / 255f,
    blue = (rgb and 0xFF) / 255f,
    alpha = 1f,
)

private fun alpha(rgb: Int, value: Float): Color = Color(
    red = ((rgb shr 16) and 0xFF) / 255f,
    green = ((rgb shr 8) and 0xFF) / 255f,
    blue = (rgb and 0xFF) / 255f,
    alpha = value.coerceIn(0f, 1f),
)

/** sRGB 每通道线性插值（对应 accents.ts 的 mixHex）。 */
private fun mixRgb(base: Int, target: Int, t: Float): Int {
    val clamped = t.coerceIn(0f, 1f)
    fun channel(shift: Int): Int {
        val a = (base shr shift) and 0xFF
        val b = (target shr shift) and 0xFF
        return (a + (b - a) * clamped).roundToInt().coerceIn(0, 255)
    }
    return (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}

private fun tint(rgb: Int, t: Float): Int = mixRgb(rgb, 0xFFFFFF, t)
private fun shade(rgb: Int, t: Float): Int = mixRgb(rgb, 0x000000, t)
