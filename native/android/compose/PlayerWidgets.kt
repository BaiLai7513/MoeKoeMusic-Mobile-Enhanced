package com.moekoe.music.compose

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException

/** 自绘小转圈（用于播放按钮忙态、歌词/歌单加载、等待音频地址提示），不依赖 material3 版本 API。 */
@Composable
internal fun Spinner(
    color: Color,
    size: Dp,
    strokeWidth: Dp = 2.dp,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "spinner")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(animation = tween(durationMillis = 900, easing = LinearEasing)),
        label = "spinnerAngle",
    )
    Canvas(modifier.size(size)) {
        val stroke = Stroke(width = strokeWidth.toPx(), cap = StrokeCap.Round)
        drawArc(
            color = color.copy(alpha = 0.28f),
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            style = stroke,
        )
        drawArc(
            color = color,
            startAngle = angle,
            sweepAngle = 96f,
            useCenter = false,
            style = stroke,
        )
    }
}

/**
 * 顶部缓冲条：固定占 3dp 高度（不显示时也占位，避免缓冲出现/消失时整页上下跳动）。
 * 拖动进度条期间由调用方传 `active = false`，不会在拖拽中闪烁。
 */
@Composable
internal fun BufferingSlot(
    active: Boolean,
    palette: PlayerPalette,
    modifier: Modifier = Modifier,
) {
    Box(modifier.fillMaxWidth().height(3.dp), contentAlignment = Alignment.Center) {
        if (!active) return@Box
        val transition = rememberInfiniteTransition(label = "buffering")
        val progress by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(animation = tween(durationMillis = 1100, easing = LinearEasing)),
            label = "bufferingProgress",
        )
        Canvas(Modifier.fillMaxWidth().height(3.dp)) {
            val radius = size.height / 2f
            drawRoundRect(color = palette.cardAlt, cornerRadius = CornerRadius(radius, radius))
            val segment = size.width * 0.34f
            val start = (size.width - segment) * progress
            drawRoundRect(
                color = palette.accent,
                topLeft = Offset(start, 0f),
                size = Size(segment, size.height),
                cornerRadius = CornerRadius(radius, radius),
            )
        }
    }
}

/** 圆形图标按钮：统一 44dp 触摸区、按压缩放、`contentDescription` 无障碍标签。 */
@Composable
internal fun PlayerIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    palette: PlayerPalette,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    iconSize: Dp = 24.dp,
    tint: Color = palette.textSecondary,
    enabled: Boolean = true,
    background: Color = Color.Transparent,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.9f else 1f,
        label = "iconPressScale",
    )
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(background)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (!enabled) 0.38f else if (pressed) 0.72f else 1f
            }
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(iconSize),
            colorFilter = ColorFilter.tint(tint),
        )
    }
}

/** 中央播放/暂停按钮：强调色渐变圆 + 忙态转圈；暂停时保持圆形轮廓不塌。 */
@Composable
internal fun PlayPauseButton(
    playing: Boolean,
    busy: Boolean,
    enabled: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    palette: PlayerPalette,
    size: Dp,
    iconSize: Dp,
    modifier: Modifier = Modifier,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.94f else 1f,
        label = "playPressScale",
    )
    Box(
        modifier = modifier
            .size(size)
            .clip(CircleShape)
            .background(Brush.linearGradient(listOf(palette.gradientStart, palette.gradientEnd)))
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else 0.45f
            }
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            Spinner(color = Color.White, size = iconSize, strokeWidth = 2.6.dp)
        } else {
            Image(
                imageVector = if (playing) PlayerIcons.Pause else PlayerIcons.Play,
                contentDescription = null,
                modifier = Modifier
                    .size(iconSize)
                    .padding(start = if (playing) 0.dp else iconSize * 0.08f),
                colorFilter = ColorFilter.tint(Color.White),
            )
        }
    }
}

/** 进度条时间行里的药丸（倍速/定时）：激活态用 accentSoft + accent 高亮。 */
@Composable
internal fun PillButton(
    text: String,
    active: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
    palette: PlayerPalette,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val background = if (active) palette.accentSoft else palette.cardAlt
    val foreground = if (active) palette.accent else palette.textSecondary
    Box(
        modifier = modifier
            .height(34.dp)
            .clip(RoundedCornerShape(999.dp))
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .graphicsLayer { alpha = if (!enabled) 0.4f else if (pressed) 0.62f else 1f }
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            modifier = Modifier
                .height(26.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(background)
                .padding(horizontal = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            if (icon != null) {
                Image(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(11.dp),
                    colorFilter = ColorFilter.tint(foreground),
                )
                Spacer(Modifier.width(3.dp))
            }
            BasicText(
                text = text,
                style = TextStyle(
                    color = foreground,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    fontFeatureSettings = "tnum",
                ),
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Clip,
            )
        }
    }
}

/** 低调的文字胶囊按钮（空态/错误态的「返回」「重试」「重新加载」）。 */
@Composable
internal fun PillActionButton(
    text: String,
    onClick: () -> Unit,
    palette: PlayerPalette,
    modifier: Modifier = Modifier,
    contentDescription: String = text,
    filled: Boolean = false,
    enabled: Boolean = true,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    Box(
        modifier = modifier
            .heightIn(min = 38.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(if (filled) palette.accent else palette.accentSoft)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick,
            )
            .graphicsLayer { alpha = if (!enabled) 0.45f else if (pressed) 0.65f else 1f }
            .semantics { this.contentDescription = contentDescription }
            .padding(horizontal = 22.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text = text,
            style = TextStyle(
                color = if (filled) palette.onAccent else palette.accent,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            maxLines = 1,
        )
    }
}

/** 错误/等待提示胶囊：错误用 danger 色，等待音频地址用 accent 色 + 小转圈。 */
@Composable
internal fun StatusPill(
    text: String,
    isError: Boolean,
    palette: PlayerPalette,
    modifier: Modifier = Modifier,
    showSpinner: Boolean = true,
) {
    Row(
        modifier = modifier
            .heightIn(min = 28.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(if (isError) palette.dangerSoft else palette.accentSoft)
            .padding(horizontal = 12.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (isError) {
            Image(
                imageVector = PlayerIcons.Alert,
                contentDescription = null,
                modifier = Modifier.size(13.dp),
                colorFilter = ColorFilter.tint(palette.danger),
            )
            Spacer(Modifier.width(6.dp))
        } else if (showSpinner) {
            Spinner(color = palette.accent, size = 12.dp, strokeWidth = 1.8.dp)
            Spacer(Modifier.width(6.dp))
        }
        BasicText(
            text = text,
            style = TextStyle(
                color = if (isError) palette.danger else palette.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 进度条：自绘的 4dp 轨道 + 16dp 圆形滑块，支持点击跳转与拖动预览。
 *
 * 拖动状态由页面持有（`draggingFraction`）：拖动中时间标签显示预览位置、缓冲条隐藏；
 * 松手才真正 `seekTo`，避免拖拽过程反复 seek 引起卡顿。回调经 `rememberUpdatedState`
 * 读取最新闭包，`pointerInput` 不需要因重组反复重启。
 */
@Composable
internal fun PlayerSeekBar(
    fraction: Float,
    enabled: Boolean,
    palette: PlayerPalette,
    onDragStart: (Float) -> Unit,
    onDrag: (Float) -> Unit,
    onDragEnd: () -> Unit,
    onDragCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val currentStart by rememberUpdatedState(onDragStart)
    val currentDrag by rememberUpdatedState(onDrag)
    val currentEnd by rememberUpdatedState(onDragEnd)
    val currentCancel by rememberUpdatedState(onDragCancel)
    val currentEnabled by rememberUpdatedState(enabled)
    val shown = fraction.coerceIn(0f, 1f)

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(34.dp)
            .semantics {
                contentDescription = "播放进度"
                progressBarRangeInfo = ProgressBarRangeInfo(shown, 0f..1f)
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!currentEnabled) return@awaitEachGesture
                    val pad = 10.dp.toPx()
                    val usable = (size.width.toFloat() - pad * 2f).coerceAtLeast(1f)
                    fun fractionAt(x: Float): Float = ((x - pad) / usable).coerceIn(0f, 1f)

                    currentStart(fractionAt(down.position.x))
                    down.consume()
                    var completed = false
                    try {
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                completed = true
                                break
                            }
                            currentDrag(fractionAt(change.position.x))
                            change.consume()
                        }
                        if (completed) currentEnd() else currentCancel()
                    } catch (cancelled: CancellationException) {
                        currentCancel()
                        throw cancelled
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxWidth().height(34.dp)) {
            val pad = 10.dp.toPx()
            val cy = size.height / 2f
            val trackHeight = 4.dp.toPx()
            val trackStart = pad
            val trackWidth = (size.width - pad * 2f).coerceAtLeast(1f)
            val trackEnd = trackStart + trackWidth
            val activeColor = if (enabled) palette.accent else palette.textTertiary.copy(alpha = 0.5f)
            val radius = CornerRadius(trackHeight / 2f, trackHeight / 2f)

            drawRoundRect(
                color = palette.cardAlt,
                topLeft = Offset(trackStart, cy - trackHeight / 2f),
                size = Size(trackWidth, trackHeight),
                cornerRadius = radius,
            )
            val x = trackStart + trackWidth * shown
            if (x > trackStart) {
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(trackStart, cy - trackHeight / 2f),
                    size = Size(x - trackStart, trackHeight),
                    cornerRadius = radius,
                )
            }
            val thumbRadius = 7.5.dp.toPx()
            drawCircle(color = Color.White, radius = thumbRadius + 2.5.dp.toPx(), center = Offset(x, cy))
            drawCircle(color = activeColor, radius = thumbRadius, center = Offset(x, cy))
        }
    }
}
