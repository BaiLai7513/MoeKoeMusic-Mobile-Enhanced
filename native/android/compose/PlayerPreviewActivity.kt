package com.moekoe.music.compose

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * 原生全屏播放页入口（Phase 1）。
 *
 * - 只订阅既有 `MusicPlayerService` 的 MediaSession；不创建第二播放器、不自动播放、不重建队列。
 * - Intent extras（由 `SystemModule.openPlayerPage` 写入）：
 *   - `"dark"`（Boolean）：缺省（没有该 extra）时跟随系统 `isSystemInDarkTheme()`；
 *   - `"accent"`（String?，`#RRGGBB`）：缺省/解析失败时回退内置粉色强调色。
 * - 页面只负责展示与传输控制；喜欢/歌单/分享/音质/倍速/定时等动作按契约走
 *   `NativeLibrary` / `NativePlayerPrefs` / `NativeSongResolver` 与 `PlayerModule.sendUiCommand`。
 * - `finish()`/返回键只关闭本页，不停止播放服务；`ON_STOP` 停 250ms 轮询，离开释放 Controller。
 *
 * 类名与 `android/` 生成目录里的 manifest/插件引用保持一致（`com.moekoe.music.compose.PlayerPreviewActivity`）。
 */
class PlayerPreviewActivity : ComponentActivity() {
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // edge-to-edge：内容自己用 safeDrawingPadding 避让状态栏/导航栏/挖孔。
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isStatusBarContrastEnforced = false
            window.isNavigationBarContrastEnforced = false
        }

        // dark 缺省必须区分「没传」与「传了 false」；accent 传了非法值由 playerPalette 回退默认。
        val darkExtra: Boolean? = if (intent?.hasExtra(EXTRA_DARK) == true) {
            intent.getBooleanExtra(EXTRA_DARK, false)
        } else {
            null
        }
        val accentExtra: String? = intent?.getStringExtra(EXTRA_ACCENT)

        // 深色主题下避免启动首帧闪白：窗口底色直接用页面顶部渐变色（Compose 画出前先铺上）。
        val darkForWindow = darkExtra ?: (
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            )
        runCatching {
            window.setBackgroundDrawable(ColorDrawable(playerPalette(darkForWindow, accentExtra).playerTop.toArgb()))
        }

        setContent {
            val dark = darkExtra ?: isSystemInDarkTheme()
            val palette = remember(dark, accentExtra) { playerPalette(dark, accentExtra) }
            val view = LocalView.current
            SideEffect {
                // 状态栏/导航栏图标反色：浅色页面用深色图标，深色页面用浅色图标。
                val insets = WindowCompat.getInsetsController(window, view)
                insets.isAppearanceLightStatusBars = !dark
                insets.isAppearanceLightNavigationBars = !dark
            }
            CompositionLocalProvider(LocalPlayerPalette provides palette) {
                PlayerDetailScreen(
                    lifecycle = lifecycle,
                    onClose = { finish() },
                )
            }
        }
    }

    companion object {
        const val EXTRA_DARK = "dark"
        const val EXTRA_ACCENT = "accent"
    }
}

/** 旧的显式入口保留（可逆测试/兼容）：`open(context, enabled)` 仍可打开本页，主题跟随系统。 */
object PlayerPreviewNavigation {
    fun open(context: Context, enabled: Boolean): Boolean {
        if (!enabled) return false
        val intent = Intent(context, PlayerPreviewActivity::class.java)
        if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(context.packageManager) == null) return false
        context.startActivity(intent)
        return true
    }
}
