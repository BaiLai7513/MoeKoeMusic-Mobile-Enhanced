package com.moekoe.music.compose

import android.os.SystemClock
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moekoe.music.player.NativeLyrics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

/** 用户手动滚动后暂停自动跟随的时长（与旧页 `RESUME_AUTO_SCROLL_MS` 一致）。 */
private const val RESUME_AUTO_SCROLL_MS = 3500L

/**
 * 歌词页：`LazyColumn` 高亮当前行 + 自动居中滚动 + 点击行 seek。
 *
 * - 自动滚动用 `LazyListState` 的可见项信息算「当前行中心 → 视口 44% 处」的偏移，
 *   无论行高是否因换行变化都能大致居中；离屏时先 `animateScrollToItem` 再校正。
 * - 用户开始拖动歌词（`DragInteraction.Start`）后 3.5 秒内不抢滚动；停止拖动 3.5 秒后
 *   再按当前行重新居中（不会因为用户正在看别处而突然被拉走）。
 * - 歌词为空且加载中显示 loading；加载完成但为空显示「暂无歌词 / 纯音乐，请欣赏」。
 */
@Composable
internal fun LyricsPage(
    lines: List<NativeLyrics.Line>,
    loading: Boolean,
    activeIndex: Int,
    palette: PlayerPalette,
    horizontalPadding: Dp,
    onSeekLine: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (loading) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Spinner(color = palette.accent, size = 30.dp, strokeWidth = 3.dp)
                Spacer(Modifier.height(12.dp))
                BasicText(
                    "歌词加载中",
                    style = TextStyle(color = palette.textTertiary, fontSize = 13.sp),
                )
            }
        }
        return
    }

    if (lines.isEmpty()) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                BasicText(
                    "暂无歌词",
                    style = TextStyle(color = palette.textSecondary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold),
                )
                Spacer(Modifier.height(6.dp))
                BasicText(
                    "纯音乐，请欣赏",
                    style = TextStyle(color = palette.textTertiary, fontSize = 12.5.sp),
                )
            }
        }
        return
    }

    val listState = rememberLazyListState()
    var viewportHeightPx by remember { mutableIntStateOf(0) }
    var userScrollUntil by remember { mutableLongStateOf(0L) }
    var centerTick by remember { mutableIntStateOf(0) }
    // 自动滚动进行中不把自己的滚动当成用户操作（普通类数组，避免无谓重组）。
    val autoScrolling = remember { booleanArrayOf(false) }

    // 手动拖动时记下「暂停自动跟随」的截止时间；拖动结束/取消时再续 3.5s，长按拖动也不会被自动滚动打断。
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { interaction ->
            when (interaction) {
                is DragInteraction.Start,
                is DragInteraction.Stop,
                is DragInteraction.Cancel,
                -> userScrollUntil = SystemClock.elapsedRealtime() + RESUME_AUTO_SCROLL_MS
                else -> Unit
            }
        }
    }
    // 兜底：即使某个版本没有派发 DragInteraction，持续的非程序化滚动也算用户接管。
    // 80ms 去抖把「程序化滚动结束瞬间」的残留 true 过滤掉，避免刚切歌就误判成手动滚动。
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collectLatest { scrolling ->
            if (!scrolling || autoScrolling[0]) return@collectLatest
            delay(80)
            if (!autoScrolling[0] && listState.isScrollInProgress) {
                userScrollUntil = SystemClock.elapsedRealtime() + RESUME_AUTO_SCROLL_MS
            }
        }
    }
    // 切歌（歌词列表变化）后恢复自动跟随并回到顶部，由下面的自动滚动把当前行带回来。
    LaunchedEffect(lines) {
        userScrollUntil = 0L
    }
    // 用户停止拖动 3.5 秒后推进一次 centerTick，让自动滚动重新把当前行居中。
    LaunchedEffect(userScrollUntil) {
        val until = userScrollUntil
        if (until <= 0L) return@LaunchedEffect
        val remaining = until - SystemClock.elapsedRealtime()
        if (remaining > 0L) delay(remaining)
        centerTick += 1
    }

    LaunchedEffect(activeIndex, lines, viewportHeightPx, centerTick) {
        if (viewportHeightPx <= 0) return@LaunchedEffect
        if (activeIndex < 0 || activeIndex >= lines.size) {
            // 前奏/间奏：没有高亮行时回到列表顶部。
            autoScrolling[0] = true
            try {
                runCatching { listState.scrollToItem(0) }
            } finally {
                autoScrolling[0] = false
            }
            return@LaunchedEffect
        }
        if (SystemClock.elapsedRealtime() < userScrollUntil) return@LaunchedEffect
        autoScrolling[0] = true
        try {
            val targetCenter = viewportHeightPx * 0.44f
            var item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == activeIndex }
            if (item == null) {
                listState.animateScrollToItem(activeIndex)
                item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == activeIndex }
            }
            if (item != null) {
                val delta = item.offset + item.size / 2f - targetCenter
                if (kotlin.math.abs(delta) > 2f) listState.animateScrollBy(delta)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            // 滚动动画被打断（用户拖动、切页、切歌）时忽略；不应影响播放与高亮。
        } finally {
            autoScrolling[0] = false
        }
    }

    val verticalPad = with(LocalDensity.current) {
        if (viewportHeightPx > 0) (viewportHeightPx * 0.42f).toDp() else 32.dp
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().onSizeChanged { viewportHeightPx = it.height },
        contentPadding = PaddingValues(top = verticalPad, bottom = verticalPad, start = horizontalPadding, end = horizontalPadding),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top,
    ) {
        itemsIndexed(
            items = lines,
            key = { index, line -> "${line.timeMs}-$index" },
        ) { index, line ->
            LyricRow(
                line = line,
                active = index == activeIndex,
                palette = palette,
                onSeekLine = onSeekLine,
            )
        }
    }
}

@Composable
private fun LyricRow(
    line: NativeLyrics.Line,
    active: Boolean,
    palette: PlayerPalette,
    onSeekLine: (Long) -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (active) 1.06f else 1f,
        label = "lyricActiveScale",
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = { onSeekLine(line.timeMs) },
            )
            .padding(horizontal = 6.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = line.text,
            modifier = Modifier.graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = when {
                    pressed -> 0.62f
                    active -> 1f
                    else -> 0.58f
                }
            },
            style = TextStyle(
                color = if (active) palette.accent else palette.textSecondary,
                fontSize = if (active) 17.sp else 16.sp,
                lineHeight = 25.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                textAlign = TextAlign.Center,
            ),
        )
    }
}
