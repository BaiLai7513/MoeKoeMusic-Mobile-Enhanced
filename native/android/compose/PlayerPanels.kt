package com.moekoe.music.compose

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.moekoe.music.player.NativeLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** 全屏页可打开的面板（同一时刻只显示一个，点遮罩/返回键/关闭按钮收起）。 */
internal enum class PlayerPanel {
    QUEUE,
    PLAYLIST,
    RATE,
    QUALITY,
    SLEEP,
}

/** 队列面板里的一行（只读快照；点选只做 seekTo）。 */
internal data class QueueRow(
    val title: String,
    val artist: String,
    val hash: String?,
)

/** 把原生层异常翻译成可展示文案：只透传明确面向用户的业务异常，其余用兜底文案（不打印/不展示内部细节）。 */
internal fun userFacingError(error: Throwable, fallback: String): String = when (error) {
    is IllegalStateException -> error.message?.takeIf { it.isNotBlank() } ?: fallback
    is NativeLibrary.LibraryException -> error.message?.takeIf { it.isNotBlank() } ?: fallback
    else -> fallback
}

/**
 * 面板容器：全屏遮罩 + 底部圆角卡片（对齐旧页的底部 Sheet 观感）。
 * 不用 Material3 ModalBottomSheet：这里没有输入框/复杂手势，自绘遮罩能稳定配合
 * 页面级 BackHandler（先关面板、再关页面），也避免依赖 alpha 版 Material3 的 Sheet API。
 */
@Composable
internal fun PlayerPanelOverlay(
    palette: PlayerPalette,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val scrimInteraction = remember { MutableInteractionSource() }
    val sheetInteraction = remember { MutableInteractionSource() }
    Box(Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (palette.dark) 0.58f else 0.42f))
                .clickable(interactionSource = scrimInteraction, indication = null, onClick = onDismiss),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(horizontal = 10.dp)
                .navigationBarsPadding()
                .padding(bottom = 10.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(palette.card)
                .clickable(interactionSource = sheetInteraction, indication = null, onClick = {})
                .padding(vertical = 8.dp),
        ) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(width = 40.dp, height = 4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(palette.cardAlt),
                )
            }
            content()
        }
    }
}

@Composable
internal fun PanelHeader(
    title: String,
    subtitle: String?,
    palette: PlayerPalette,
    onClose: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 2.dp, bottom = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f).padding(top = 7.dp)) {
            BasicText(
                text = title,
                style = TextStyle(color = palette.text, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold),
                maxLines = 1,
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(4.dp))
                BasicText(
                    text = subtitle,
                    style = TextStyle(color = palette.textTertiary, fontSize = 12.sp, lineHeight = 17.sp),
                )
            }
        }
        PlayerIconButton(
            icon = PlayerIcons.Close,
            contentDescription = "关闭面板",
            onClick = onClose,
            palette = palette,
            size = 38.dp,
            iconSize = 18.dp,
        )
    }
}

/** 面板里的通用选项行（勾选/危险/禁用/右侧 hint）。 */
@Composable
internal fun PanelOptionRow(
    label: String,
    palette: PlayerPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    hint: String? = null,
    active: Boolean = false,
    danger: Boolean = false,
    enabled: Boolean = true,
    trailing: (@Composable () -> Unit)? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val color = when {
        danger -> palette.danger
        active -> palette.accent
        else -> palette.text
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .background(if (pressed && enabled) palette.cardAlt else Color.Transparent)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 18.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            text = label,
            modifier = Modifier.weight(1f),
            style = TextStyle(
                color = if (enabled) color else color.copy(alpha = 0.45f),
                fontSize = 14.5.sp,
                fontWeight = if (active || danger) FontWeight.Bold else FontWeight.Medium,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (hint != null) {
            Spacer(Modifier.width(8.dp))
            BasicText(
                text = hint,
                style = TextStyle(color = palette.textTertiary, fontSize = 12.sp, fontFeatureSettings = "tnum"),
                maxLines = 1,
            )
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            trailing()
        }
        if (active) {
            Spacer(Modifier.width(8.dp))
            androidx.compose.foundation.Image(
                imageVector = PlayerIcons.Check,
                contentDescription = "已选中",
                modifier = Modifier.size(18.dp),
                colorFilter = ColorFilter.tint(palette.accent),
            )
        }
    }
}

/** 队列面板：只读展示全部曲目标题，当前项高亮，点选跳转。 */
@Composable
internal fun QueuePanelContent(
    rows: List<QueueRow>,
    currentIndex: Int,
    modeLabel: String,
    palette: PlayerPalette,
    listMaxHeight: Dp,
    onSelect: (Int) -> Unit,
    onClose: () -> Unit,
) {
    PanelHeader(
        title = "播放队列",
        subtitle = "$modeLabel · ${rows.size} 首 · 点击歌曲可跳转播放",
        palette = palette,
        onClose = onClose,
    )
    if (rows.isEmpty()) {
        Box(Modifier.fillMaxWidth().padding(vertical = 26.dp), contentAlignment = Alignment.Center) {
            BasicText(
                "暂无播放队列",
                style = TextStyle(color = palette.textTertiary, fontSize = 13.sp),
            )
        }
        return
    }
    val listState = rememberLazyListState(
        initialFirstVisibleItemIndex = (currentIndex - 1).coerceAtLeast(0),
    )
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxWidth().heightIn(max = listMaxHeight),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
    ) {
        itemsIndexed(
            items = rows,
            key = { index, row -> "$index-${row.hash ?: row.title}" },
        ) { index, row ->
            val active = index == currentIndex
            val interaction = remember { MutableInteractionSource() }
            val pressed by interaction.collectIsPressedAsState()
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 56.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        when {
                            active -> palette.accentSoft
                            pressed -> palette.cardAlt
                            else -> Color.Transparent
                        },
                    )
                    .clickable(
                        interactionSource = interaction,
                        indication = null,
                        role = Role.Button,
                        onClick = { onSelect(index) },
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.width(34.dp), contentAlignment = Alignment.Center) {
                    if (active) {
                        androidx.compose.foundation.Image(
                            imageVector = PlayerIcons.Equalizer,
                            contentDescription = "正在播放",
                            modifier = Modifier.size(16.dp),
                            colorFilter = ColorFilter.tint(palette.accent),
                        )
                    } else {
                        BasicText(
                            text = "${index + 1}",
                            style = TextStyle(
                                color = palette.textTertiary,
                                fontSize = 12.5.sp,
                                fontFeatureSettings = "tnum",
                                textAlign = TextAlign.Center,
                            ),
                            maxLines = 1,
                        )
                    }
                }
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    BasicText(
                        text = row.title,
                        style = TextStyle(
                            color = if (active) palette.accent else palette.text,
                            fontSize = 14.5.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (row.artist.isNotBlank()) {
                        Spacer(Modifier.height(2.dp))
                        BasicText(
                            text = row.artist,
                            style = TextStyle(color = palette.textTertiary, fontSize = 11.5.sp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/**
 * 「添加到歌单」面板：进入时在 IO 线程 `NativeLibrary.load`，列出歌单；点击在 IO 线程
 * `NativeLibrary.addToPlaylist`，成功 Toast + 关闭；未登录/失败用可展示文案 Toast。
 */
@Composable
internal fun PlaylistPanelContent(
    appContext: Context,
    track: NativeLibrary.Track?,
    palette: PlayerPalette,
    listMaxHeight: Dp,
    onToast: (String) -> Unit,
    onLibraryChanged: () -> Unit,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val latestTrack by rememberUpdatedState(track)
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var playlists by remember { mutableStateOf<List<NativeLibrary.Playlist>>(emptyList()) }
    var addingId by remember { mutableStateOf<String?>(null) }
    var reloadToken by remember { mutableIntStateOf(0) }

    LaunchedEffect(reloadToken) {
        loading = true
        failed = false
        val result = withContext(Dispatchers.IO) {
            runCatching { NativeLibrary.load(appContext) }
        }
        result.onSuccess {
            playlists = it.playlists
            failed = false
        }.onFailure {
            playlists = emptyList()
            failed = true
        }
        loading = false
    }

    fun add(playlist: NativeLibrary.Playlist) {
        val currentTrack = latestTrack ?: return
        if (addingId != null) return
        addingId = playlist.listid
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { NativeLibrary.addToPlaylist(appContext, playlist.listid, currentTrack) }
            }
            addingId = null
            result.onSuccess { added ->
                if (added) {
                    // 加到「我喜欢」时原生已乐观更新 liked；让页面重读快照同步心形状态。
                    onLibraryChanged()
                    onToast("已添加到「${playlist.name.ifBlank { "未命名歌单" }}」")
                    onClose()
                } else {
                    onToast("添加到歌单失败，请稍后重试")
                }
            }.onFailure { error ->
                onToast(userFacingError(error, "添加到歌单失败，请稍后重试"))
            }
        }
    }

    PanelHeader(
        title = "添加到歌单",
        subtitle = when {
            loading -> "正在加载歌单…"
            failed -> "歌单加载失败，请检查网络后重试"
            playlists.isEmpty() -> "暂无可用歌单，请先登录后重试"
            else -> "选择要添加到的歌单 · 共 ${playlists.size} 个"
        },
        palette = palette,
        onClose = onClose,
    )
    when {
        loading -> Box(
            modifier = Modifier.fillMaxWidth().height(118.dp),
            contentAlignment = Alignment.Center,
        ) {
            Spinner(color = palette.accent, size = 26.dp, strokeWidth = 2.6.dp)
        }
        failed || playlists.isEmpty() -> Box(
            modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            PillActionButton(
                text = "重新加载",
                onClick = { reloadToken += 1 },
                palette = palette,
            )
        }
        else -> LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = listMaxHeight),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
        ) {
            itemsIndexed(
                items = playlists,
                key = { index, playlist -> "${playlist.listid}-${playlist.gid}-$index" },
            ) { _, playlist ->
                val adding = addingId == playlist.listid
                PanelOptionRow(
                    label = playlist.name.ifBlank { "未命名歌单" },
                    hint = if (playlist.isLike) "喜欢 · ${playlist.count} 首" else "${playlist.count} 首",
                    palette = palette,
                    enabled = addingId == null && latestTrack != null,
                    onClick = { add(playlist) },
                    trailing = if (adding) {
                        { Spinner(color = palette.accent, size = 16.dp, strokeWidth = 2.dp) }
                    } else {
                        null
                    },
                )
            }
        }
    }
}

/** 倍速面板：0.5× ~ 2.0×，三列网格；选择后立即生效并关闭面板。 */
@Composable
internal fun RatePanelContent(
    currentRate: Float,
    palette: PlayerPalette,
    onSelect: (Float) -> Unit,
    onClose: () -> Unit,
) {
    PanelHeader(
        title = "播放速度",
        subtitle = "当前 ${formatRate(currentRate)}，选择后立即生效，并记住给下次播放用",
        palette = palette,
        onClose = onClose,
    )
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 4.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RATE_OPTIONS.chunked(3).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                rowItems.forEach { rate ->
                    val active = abs(rate - currentRate) < 0.001f
                    RateOptionChip(
                        text = formatRate(rate),
                        active = active,
                        contentDescription = if (active) "${formatRate(rate)}，当前倍速" else "切换到 ${formatRate(rate)}",
                        palette = palette,
                        onClick = { onSelect(rate) },
                        modifier = Modifier.weight(1f),
                    )
                }
                repeat(3 - rowItems.size) {
                    Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun RateOptionChip(
    text: String,
    active: Boolean,
    contentDescription: String,
    palette: PlayerPalette,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier = modifier
            .height(44.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (active) palette.accent else palette.cardAlt)
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
                onClick = onClick,
            )
            .graphicsLayer { alpha = if (pressed) 0.72f else 1f }
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = TextStyle(
                color = if (active) palette.onAccent else palette.text,
                fontSize = 14.5.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.SemiBold,
            ),
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * 音质面板：7 档音质；选中后由页面负责持久化、通知 JS 并重新解析当前歌曲。
 * 列表可滚动，短窗口下不会超出屏幕。
 */
@Composable
internal fun QualityPanelContent(
    currentQuality: String,
    busy: Boolean,
    pending: Boolean,
    palette: PlayerPalette,
    listMaxHeight: Dp,
    onSelect: (QualityOption) -> Unit,
    onClose: () -> Unit,
) {
    val subtitle = when {
        busy -> "正在切换音质，请稍候…"
        pending -> "当前歌曲正在准备音频地址，切换将在地址就绪后生效"
        else -> "选择后会重新解析当前歌曲并尽量保持播放位置；失败时保留原音质"
    }
    PanelHeader(title = "音质", subtitle = subtitle, palette = palette, onClose = onClose)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = listMaxHeight)
            .verticalScroll(rememberScrollState())
            .padding(bottom = 6.dp),
    ) {
        QUALITY_OPTIONS.forEach { option ->
            val active = option.value == currentQuality
            PanelOptionRow(
                label = option.label,
                hint = if (active) "${option.hint} · 当前" else option.hint,
                active = active,
                enabled = !busy,
                palette = palette,
                onClick = { onSelect(option) },
            )
        }
    }
}

/** 睡眠定时面板：15/30/60/90 分钟、本曲结束、取消（生效中才显示取消）。 */
@Composable
internal fun SleepPanelContent(
    sleepKind: String?,
    sleepMinutes: Double?,
    remainingMs: Long,
    fading: Boolean,
    palette: PlayerPalette,
    listMaxHeight: Dp,
    onSelectMinutes: (Int) -> Unit,
    onSelectTrack: () -> Unit,
    onCancel: () -> Unit,
    onClose: () -> Unit,
) {
    val active = sleepKind != null
    val subtitle = when {
        fading -> "正在淡出音量，即将暂停"
        sleepKind == "duration" -> "剩余 ${formatLongClock(remainingMs)} · 到点先淡出音量再暂停"
        sleepKind == "track" -> if (remainingMs > 0) {
            "本曲还剩 ${formatLongClock(remainingMs)} · 结束后淡出并暂停"
        } else {
            "本曲结束后淡出并暂停"
        }
        else -> "到点会先把音量淡出，再暂停播放（切歌不影响定时）"
    }
    PanelHeader(title = "定时关闭", subtitle = subtitle, palette = palette, onClose = onClose)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = listMaxHeight)
            .verticalScroll(rememberScrollState())
            .padding(bottom = 6.dp),
    ) {
        SLEEP_MINUTE_OPTIONS.forEach { minutes ->
            val isActive = sleepKind == "duration" && sleepMinutes != null && abs(sleepMinutes - minutes) < 0.01
            PanelOptionRow(
                label = "${minutes} 分钟后停止",
                hint = if (isActive) (if (fading) "淡出中" else formatLongClock(remainingMs)) else null,
                active = isActive,
                palette = palette,
                onClick = { onSelectMinutes(minutes) },
            )
        }
        val trackActive = sleepKind == "track"
        PanelOptionRow(
            label = "本曲结束后停止",
            hint = if (trackActive && remainingMs > 0) (if (fading) "淡出中" else formatLongClock(remainingMs)) else null,
            active = trackActive,
            palette = palette,
            onClick = onSelectTrack,
        )
        // 取消项常驻显示（无生效定时时禁用）：既保证面板选项完整，也避免误触发出无意义指令。
        PanelOptionRow(
            label = "取消定时",
            hint = if (active && fading) "正在淡出…" else null,
            danger = true,
            enabled = active,
            palette = palette,
            onClick = onCancel,
        )
    }
}
