package com.moekoe.music.compose

import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.moekoe.music.player.NativeLibrary
import com.moekoe.music.player.NativeLyrics
import com.moekoe.music.player.NativePlayerPrefs
import com.moekoe.music.player.NativeSongResolver
import com.moekoe.music.player.PlayerController
import com.moekoe.music.player.PlayerModule
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** 页面高度分档（对齐旧页：按窗口高度而不是物理屏幕，分屏/小窗才会跟着收缩）。 */
private enum class PlayerTier { Roomy, Compact, Dense }

/** 每 250ms 轮询 + Player.Listener 合并出的只读快照；与旧 `ViewState` 同思路，字段更完整。 */
private data class PlayerViewState(
    val title: String = "",
    val artist: String = "",
    val hash: String? = null,
    val index: Int = -1,
    val count: Int = 0,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val playing: Boolean = false,
    val playWhenReady: Boolean = false,
    val buffering: Boolean = false,
    val pending: Boolean = false,
    val errorCode: Int? = null,
    val artworkUri: String? = null,
    val speed: Float = 1f,
    val mode: String = "sequence",
    val sleepKind: String? = null,
    val sleepMinutes: Double? = null,
    val sleepRemainingAtPollMs: Long = 0L,
    val sleepFading: Boolean = false,
    val sleepPolledAtElapsedMs: Long = 0L,
    val canSeek: Boolean = false,
    val canPrev: Boolean = false,
    val canNext: Boolean = false,
    val canPlayPause: Boolean = false,
) {
    val hasTrack: Boolean get() = !hash.isNullOrBlank() && count > 0
}

/** 一次音质切换后的观察窗口：用于在替换当前 MediaItem 后若立刻播错，回滚旧 URL + 位置。 */
private class QualityReplaceWatch(
    val hash: String,
    val index: Int,
    val oldItem: MediaItem,
    val oldPositionMs: Long,
    val oldPlayWhenReady: Boolean,
    val oldPending: Boolean,
    val oldHadError: Boolean,
    val atElapsedMs: Long,
)

/** 当前曲目还在等首批直链（占位 URL）时，音质切换延后到地址就绪后再执行，避免破坏占位槽位簿记。 */
private data class DeferredQuality(val hash: String, val index: Int, val quality: String)

private const val PLAYER_SERVICE_CLASS = "com.moekoe.music.player.MusicPlayerService"
private const val LYRICS_LEAD_MS = 240L
private const val QUALITY_ROLLBACK_WINDOW_MS = 12_000L
private const val DEFERRED_QUALITY_TIMEOUT_MS = 20_000L
private const val MODE_TAP_GUARD_MS = 650L

/**
 * 原生全屏播放页（Phase 1）。
 *
 * 只订阅既有 `MusicPlayerService` 的 MediaSession，不创建第二播放器、不自动播放/不重建队列；
 * 切歌/模式重排/偏好仍以 JS store 为权威（通过 `sendUiCommand` 回传），本页只做展示与直接传输控制。
 * 生命周期语义沿用旧预览：`ON_START/ON_RESUME` 才跑 250ms 轮询，`ON_STOP/ON_PAUSE` 立即停；
 * 离开页面释放 MediaController，播放服务与媒体通知不受影响。
 */
@Composable
internal fun PlayerDetailScreen(
    lifecycle: Lifecycle,
    onClose: () -> Unit,
) {
    val palette = LocalPlayerPalette.current
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()

    // ------------------------------------------------------------ 会话连接与状态
    var controller by remember { mutableStateOf<MediaController?>(null) }
    var state by remember { mutableStateOf(PlayerViewState()) }
    var connectionFailed by remember { mutableStateOf(false) }
    var connectAttempt by remember { mutableIntStateOf(0) }
    var screenStarted by remember {
        mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START, Lifecycle.Event.ON_RESUME -> screenStarted = true
                Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_PAUSE -> screenStarted = false
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // 连接既有 MediaSession：仅订阅、不启动播放；失败可重试。
    DisposableEffect(context, connectAttempt) {
        var disposed = false
        connectionFailed = false
        val future = MediaController.Builder(
            appContext,
            SessionToken(
                appContext,
                ComponentName(appContext.packageName, PLAYER_SERVICE_CLASS),
            ),
        ).buildAsync()
        val listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (!disposed) controller?.let { state = readViewState(it) }
            }
        }
        future.addListener({
            if (!disposed) {
                runCatching { future.get() }.onSuccess { live ->
                    controller = live
                    live.addListener(listener)
                    state = readViewState(live)
                }.onFailure {
                    connectionFailed = true
                }
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            controller?.removeListener(listener)
            controller = null
            MediaController.releaseFuture(future)
        }
    }

    // 前台轮询：ON_STOP 后不再读 controller，避免后台空转；回到前台自动恢复。
    LaunchedEffect(controller, screenStarted) {
        val live = controller ?: return@LaunchedEffect
        if (!screenStarted) return@LaunchedEffect
        while (true) {
            state = readViewState(live)
            delay(250)
        }
    }

    // ------------------------------------------------------------ 页面状态
    var activePanel by remember { mutableStateOf<PlayerPanel?>(null) }
    var queueRows by remember { mutableStateOf<List<QueueRow>>(emptyList()) }
    var likedHashes by remember { mutableStateOf<Set<String>>(emptySet()) }
    /*
     * 喜欢同步：点击后 UI 立刻乐观翻转，网络在后台按「最后一次点击意图」串行对齐。
     * likeMutex 保证同一时刻只有一个 toggleLike 在飞；likeActive 是排队/执行中的协程计数，
     * 同步期间跳过「我喜欢」快照覆盖（见 applySnapshotLikes），避免刚点的状态被旧快照压回去。
     */
    val likeMutex = remember { Mutex() }
    val likeActive = remember { intArrayOf(0) }

    var quality by remember { mutableStateOf(NativePlayerPrefs.quality(appContext)) }
    var qualityBusy by remember { mutableStateOf(false) }
    var qualityWatch by remember { mutableStateOf<QualityReplaceWatch?>(null) }
    var deferredQuality by remember { mutableStateOf<DeferredQuality?>(null) }

    val prefRate = remember { NativePlayerPrefs.rate(appContext) }
    var rateOverride by remember { mutableStateOf<Float?>(null) }

    var draggingFraction by remember(state.hash, state.index) { mutableStateOf<Float?>(null) }
    val modeTapGuard = remember { longArrayOf(0L) }

    val discRotation = remember { Animatable(0f) }
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 2 })

    val currentHash = state.hash?.takeIf { it.isNotBlank() }

    // 歌词：进入歌词页（或翻页途中）才按 hash 懒加载；加载在 IO，失败返回空列表。
    var lyricsHash by remember { mutableStateOf<String?>(null) }
    var lyrics by remember { mutableStateOf<List<NativeLyrics.Line>>(emptyList()) }
    var lyricsRequestedFor by remember { mutableStateOf<String?>(null) }
    var lyricsLoading by remember { mutableStateOf(false) }

    // ------------------------------------------------------------ 本地动作
    fun sendUi(command: String, extras: Map<String, Any?> = emptyMap()) {
        runCatching { PlayerModule.sleepObserver.get()?.sendUiCommand(command, extras) }
    }

    fun openQueue() {
        val live = controller
        queueRows = if (live != null) readQueueRows(live) else emptyList()
        activePanel = PlayerPanel.QUEUE
    }

    fun shareCurrent() {
        val hash = currentHash ?: return
        val track = NativeLibrary.Track(
            hash = hash,
            title = state.title.ifBlank { "未知歌曲" },
            artist = state.artist,
        )
        runCatching { NativeLibrary.share(context, track) }
            .onFailure { showToast(appContext, "分享失败，请稍后重试") }
    }

    /**
     * 把原生「我喜欢」快照应用到 UI。
     *
     * 有喜欢同步在途时先跳过：此时快照可能还落后于乐观心形，覆盖会让刚点的状态弹回去；
     * 同步完成后的下一次刷新（回前台 / 切歌 / 收到原生事件）会再对齐。
     */
    fun applySnapshotLikes(serverLiked: Set<String>) {
        if (likeActive[0] > 0) return
        likedHashes = serverLiked
    }

    /**
     * 把「这次点击的那首歌」的喜欢状态对齐到用户最后一次点击的意图（协程内调用，主线程）。
     *
     * 点击时心形已经乐观翻转、Toast 也已弹出；这里在 IO 读原生内存快照的真实状态：
     * - 已一致（例如快速双击抵消）→ 不发请求，直接收敛；
     * - 不一致 → 调一次 NativeLibrary.toggleLike；
     * - 失败 → 回滚心形到真实状态并提示。
     * 连续点击时每次点击各排一个协程（Mutex 串行），后一个会重新读取最新的 UI 意图，
     * 所以最终状态总是收敛到最后一次点击。
     */
    suspend fun reconcileLike(hash: String, track: NativeLibrary.Track) {
        val desired = hash in likedHashes
        val actual = withContext(Dispatchers.IO) {
            runCatching { NativeLibrary.load(appContext).liked.containsKey(hash) }.getOrNull()
        }
        if (actual == null) {
            // 拿不到歌单快照（网络异常等）：无法判断真实状态，回滚乐观心形并提示。
            likedHashes = if (desired) likedHashes - hash else likedHashes + hash
            showToast(appContext, "操作失败，请稍后重试")
            return
        }
        if (desired == actual) return
        val outcome = withContext(Dispatchers.IO) {
            runCatching { NativeLibrary.toggleLike(appContext, track) }
        }
        val error = outcome.exceptionOrNull()
        if (error != null) {
            // 回滚到真实状态；若用户期间又点过，其排队的协程会继续对齐到最新意图。
            likedHashes = if (actual) likedHashes + hash else likedHashes - hash
            showToast(appContext, userFacingError(error, "操作失败，请稍后重试"))
        }
    }

    fun toggleLike() {
        val hash = currentHash ?: return
        val track = NativeLibrary.Track(
            hash = hash,
            title = state.title.ifBlank { "未知歌曲" },
            artist = state.artist,
        )
        val wantLiked = hash !in likedHashes
        // 立即反馈：心形与 Toast 都不等网络；后台再按最终意图对齐到原生/服务端。
        likedHashes = if (wantLiked) likedHashes + hash else likedHashes - hash
        showToast(appContext, if (wantLiked) "已加入「我喜欢」" else "已移出「我喜欢」")
        likeActive[0] += 1
        scope.launch {
            try {
                likeMutex.withLock { reconcileLike(hash, track) }
            } finally {
                likeActive[0] -= 1
            }
        }
    }

    /** 歌单/喜欢发生原生侧变更后重读内存快照（命中缓存，无额外网络），同步心形/喜欢状态。 */
    fun refreshLiked() {
        scope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                runCatching { NativeLibrary.load(appContext) }.getOrNull()
            }
            if (snapshot != null) {
                applySnapshotLikes(snapshot.liked.keys.toSet())
            }
        }
    }

    fun cycleMode() {
        // 模式切换由 JS 执行（固定随机重排 + 队列镜像同步）；短暂防抖避免连点跳过档位。
        val now = SystemClock.elapsedRealtime()
        if (now - modeTapGuard[0] < MODE_TAP_GUARD_MS) return
        modeTapGuard[0] = now
        sendUi("cycleMode")
    }

    fun selectRate(target: Float) {
        val rate = target.coerceIn(0.5f, 2f)
        NativePlayerPrefs.setRate(appContext, rate)
        rateOverride = rate
        controller?.let { live -> runCatching { live.setPlaybackSpeed(rate) } }
        sendUi("rate", mapOf("rate" to rate.toDouble()))
        activePanel = null
    }

    /**
     * 睡眠定时：直接发给原生服务（不再经 JS 桥 → 定时立刻生效，JS 忙/异常也能设上）。
     * 成功/失败提示在本页给；React 旧页仍通过 `MoeKoePlayer:sleepTimer` 事件同步状态。
     */
    fun dispatchSleepTimer(action: String, minutes: Double, successText: String) {
        val module = PlayerModule.sleepObserver.get()
        if (module == null) {
            // 极端情况（RN 模块尚未创建）：退回 JS 桥，至少不丢功能。
            sendUi("sleepTimer", mapOf("action" to action, "minutes" to minutes))
            return
        }
        module.sendSleepTimerCommand(action, minutes) { ok ->
            if (ok) showToast(appContext, successText) else showToast(appContext, "睡眠定时设置失败，请稍后重试")
        }
    }

    fun selectSleepMinutes(minutes: Int) {
        activePanel = null
        dispatchSleepTimer("duration", minutes.toDouble(), "已设置：$minutes 分钟后停止播放")
    }

    fun selectSleepTrack() {
        activePanel = null
        dispatchSleepTimer("track", 0.0, "已设置：本曲结束后停止播放")
    }

    fun cancelSleep() {
        activePanel = null
        dispatchSleepTimer("cancel", 0.0, "已取消睡眠定时")
    }

    /**
     * 重新解析当前曲目并替换当前 MediaItem（保留 mediaId / 元数据 / customCacheKey）。
     * 解析在 IO；替换、恢复位置与播放状态都在主线程。失败时旧 URL 继续播放，不抛异常。
     * 调用前必须已 `qualityBusy = true`；函数在 finally 里复位。
     */
    suspend fun performQualitySwitch(live: MediaController, target: String) {
        try {
            val item = live.currentMediaItem
            val hash = item?.mediaId
            if (item == null || hash.isNullOrBlank()) {
                showToast(appContext, "暂无正在播放的歌曲")
                return
            }
            val index = live.currentMediaItemIndex
            val oldPosition = live.currentPosition.coerceAtLeast(0L)
            val oldPlayWhenReady = live.playWhenReady
            val oldHadError = live.playerError != null
            val oldScheme = item.localConfiguration?.uri?.scheme
            val oldPending = if (oldScheme != null) {
                oldScheme == PlayerController.PENDING_URI_SCHEME
            } else {
                live.playbackState == Player.STATE_BUFFERING && live.duration <= 0L
            }
            val cacheKey = item.localConfiguration?.customCacheKey ?: item.mediaId

            val outcome = withContext(Dispatchers.IO) {
                runCatching {
                    NativeSongResolver.resolve(hash, null, target, PlayerModule.resolverSession)
                }.getOrNull()
            }

            // 解析期间切歌/换队列了：不要把新地址套到别的曲目上。
            if (controller !== live || live.currentMediaItem?.mediaId != hash || live.currentMediaItemIndex != index) {
                showToast(appContext, "当前曲目已切换，音质设置将在后续歌曲生效")
                return
            }
            if (outcome == null || outcome.riskBlocked) {
                showToast(
                    appContext,
                    if (outcome?.riskBlocked == true) "音质切换失败，请稍后重试" else "音质切换失败，当前歌曲继续使用原音质",
                )
                return
            }
            val resolved = outcome.resolved
            if (resolved == null || resolved.uri.isBlank()) {
                showToast(appContext, "该音质暂不可用，当前歌曲继续使用原音质")
                return
            }
            val newItem = item.buildUpon()
                .setUri(resolved.uri)
                .setMediaId(item.mediaId)
                .setCustomCacheKey(cacheKey)
                .setMediaMetadata(item.mediaMetadata)
                .build()
            val replaced = runCatching {
                live.replaceMediaItem(index, newItem)
                true
            }.getOrDefault(false)
            if (!replaced) {
                showToast(appContext, "音质切换失败，当前歌曲继续使用原音质")
                return
            }
            // replaceMediaItem 会重建当前 source：尽量恢复原播放位置与 playWhenReady。
            runCatching { if (live.playbackState == Player.STATE_IDLE) live.prepare() }
            runCatching { live.seekTo(index, oldPosition) }
            runCatching { if (oldPlayWhenReady) live.play() else live.pause() }
            qualityWatch = QualityReplaceWatch(
                hash = hash,
                index = index,
                oldItem = item,
                oldPositionMs = oldPosition,
                oldPlayWhenReady = oldPlayWhenReady,
                oldPending = oldPending,
                oldHadError = oldHadError,
                atElapsedMs = SystemClock.elapsedRealtime(),
            )
        } catch (_: Throwable) {
            // 任何意外都降级为「保留当前播放」，页面不崩。
            showToast(appContext, "音质切换失败，当前歌曲继续使用原音质")
        } finally {
            qualityBusy = false
        }
    }

    fun selectQuality(option: QualityOption) {
        val target = option.value
        activePanel = null
        if (qualityBusy) return
        if (target == quality) return
        val live = controller
        val item = live?.currentMediaItem
        val hash = currentHash
        // 偏好与原生预取音质先落：后续歌曲的原生预取/重解析立刻按新音质走（不等 JS 桥）。
        NativePlayerPrefs.setQuality(appContext, target)
        PlayerModule.setPreferredQualityDirect(target)
        quality = target
        // 同时通知 JS 更新设置页/JS 侧解析口径；桥不可用时不影响本次切换。
        sendUi("quality", mapOf("quality" to target))
        if (live == null || item == null || hash.isNullOrBlank()) {
            showToast(appContext, "暂无正在播放的歌曲")
            return
        }
        qualityWatch = null
        if (state.pending) {
            // 占位曲目仍在等首批直链：直接 replaceMediaItem 会让 PlayerModule 的占位簿记失配，
            // 因此延后到占位解析完成（items 变为真实 URL）后再重新解析并替换。
            deferredQuality = DeferredQuality(hash = hash, index = state.index, quality = target)
            showToast(appContext, "当前歌曲正在准备中，音质将在地址就绪后生效")
            return
        }
        qualityBusy = true
        scope.launch { performQualitySwitch(live, target) }
    }

    // ------------------------------------------------------------ 副作用：歌词、喜欢、倍速、唱片、定时、音质回滚
    val onLyricsPage = pagerState.currentPage == 1 || pagerState.targetPage == 1
    LaunchedEffect(onLyricsPage, currentHash) {
        if (onLyricsPage && currentHash != null) {
            lyricsRequestedFor = currentHash
        }
    }
    LaunchedEffect(lyricsRequestedFor) {
        val hash = lyricsRequestedFor ?: return@LaunchedEffect
        if (lyricsHash == hash && !lyricsLoading) return@LaunchedEffect
        lyricsLoading = true
        val loaded = withContext(Dispatchers.IO) {
            runCatching { NativeLyrics.load(appContext, hash, null) }.getOrDefault(emptyList())
        }
        if (lyricsRequestedFor == hash) {
            lyrics = loaded
            lyricsHash = hash
        }
        lyricsLoading = false
    }

    // 喜欢状态：来自 NativeLibrary 快照；切歌/回前台时刷新（内部有缓存，未登录返回空）。
    LaunchedEffect(currentHash, screenStarted) {
        val hash = currentHash ?: return@LaunchedEffect
        if (!screenStarted) return@LaunchedEffect
        val snapshot = withContext(Dispatchers.IO) {
            runCatching { NativeLibrary.load(appContext) }.getOrNull()
        }
        if (snapshot != null) {
            applySnapshotLikes(snapshot.liked.keys.toSet())
        }
    }

    // 回前台时对齐一次音质偏好：JS 设置页可能在页面暂停期间经 syncPreferences 更新过 NativePlayerPrefs。
    // 正在切换（qualityBusy）时不覆盖，避免打断当前选择。
    LaunchedEffect(screenStarted) {
        if (!screenStarted || qualityBusy) return@LaunchedEffect
        val stored = NativePlayerPrefs.quality(appContext)
        if (stored != quality) quality = stored
    }

    // 倍速乐观显示：controller 实际 speed 追上后清掉覆盖；1.5s 未追上则回落到真实值。
    LaunchedEffect(state.speed, rateOverride) {
        val override = rateOverride ?: return@LaunchedEffect
        if (abs(state.speed - override) < 0.001f) rateOverride = null
    }
    LaunchedEffect(rateOverride) {
        val override = rateOverride ?: return@LaunchedEffect
        delay(1500)
        if (rateOverride == override) rateOverride = null
    }

    // 唱片旋转：播放中按 24s/圈匀速转；暂停/后台停止并保持当前角度；恢复时从当前角度续转（不跳回 0°）。
    LaunchedEffect(state.playing, screenStarted) {
        if (!state.playing || !screenStarted) {
            runCatching { discRotation.stop() }
            return@LaunchedEffect
        }
        while (true) {
            val start = discRotation.value % 360f
            discRotation.snapTo(start)
            discRotation.animateTo(
                targetValue = start + 360f,
                animationSpec = tween(durationMillis = 24_000, easing = LinearEasing),
            )
        }
    }

    // 睡眠定时药丸的本地秒级倒计时：快照剩余时间 - 快照年龄；每 500ms 驱动一次重组，轮询再校准。
    var sleepTick by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(state.sleepKind) {
        if (state.sleepKind == null) return@LaunchedEffect
        while (true) {
            sleepTick = SystemClock.elapsedRealtime()
            delay(500)
        }
    }

    // 音质切换后的错误回滚窗口：替换后若新地址立即报错，恢复旧 MediaItem + 位置 + 播放状态。
    LaunchedEffect(state.errorCode, state.hash, state.index, state.pending, qualityWatch) {
        val watch = qualityWatch ?: return@LaunchedEffect
        if (state.hash != watch.hash || state.index != watch.index) {
            qualityWatch = null
            return@LaunchedEffect
        }
        val errorNow = state.errorCode != null && !state.pending
        if (!errorNow) return@LaunchedEffect
        qualityWatch = null
        val recent = SystemClock.elapsedRealtime() - watch.atElapsedMs <= QUALITY_ROLLBACK_WINDOW_MS
        val rollbackTarget = if (
            recent && !watch.oldPending && !watch.oldHadError && watch.oldItem.localConfiguration != null
        ) {
            controller
        } else {
            null
        }
        if (rollbackTarget != null) {
            val rolledBack = runCatching {
                rollbackTarget.replaceMediaItem(watch.index, watch.oldItem)
                if (rollbackTarget.playbackState == Player.STATE_IDLE) rollbackTarget.prepare()
                rollbackTarget.seekTo(watch.index, watch.oldPositionMs)
                if (watch.oldPlayWhenReady) rollbackTarget.play() else rollbackTarget.pause()
                true
            }.getOrDefault(false)
            showToast(appContext, if (rolledBack) "音质切换失败，已恢复原音质" else "音质切换失败，请稍后重试")
        } else if (recent) {
            showToast(appContext, "音质切换失败，请稍后重试")
        }
    }
    LaunchedEffect(qualityWatch) {
        val watch = qualityWatch ?: return@LaunchedEffect
        delay(QUALITY_ROLLBACK_WINDOW_MS)
        if (qualityWatch === watch) qualityWatch = null
    }

    // 占位曲目解析完成（pending 变 false）后再执行延后的音质切换。
    LaunchedEffect(state.pending, state.hash, state.index, deferredQuality, qualityBusy, controller) {
        val deferred = deferredQuality ?: return@LaunchedEffect
        if (state.hash != deferred.hash || state.index != deferred.index) {
            deferredQuality = null
            return@LaunchedEffect
        }
        if (state.pending || qualityBusy) return@LaunchedEffect
        val live = controller ?: return@LaunchedEffect
        deferredQuality = null
        qualityBusy = true
        performQualitySwitch(live, deferred.quality)
    }
    LaunchedEffect(deferredQuality) {
        val deferred = deferredQuality ?: return@LaunchedEffect
        delay(DEFERRED_QUALITY_TIMEOUT_MS)
        if (deferredQuality === deferred) {
            deferredQuality = null
            showToast(appContext, "当前歌曲尚未准备完成，音质设置将在后续歌曲生效")
        }
    }

    // 队列面板打开期间跟随队列/当前项变化刷新只读快照。
    LaunchedEffect(activePanel, state.count, state.index, state.hash) {
        if (activePanel != PlayerPanel.QUEUE) return@LaunchedEffect
        val live = controller ?: return@LaunchedEffect
        queueRows = readQueueRows(live)
    }

    // 返回键：先关面板，再关页面（只 finish Activity，不影响播放服务）。
    BackHandler {
        if (activePanel != null) {
            activePanel = null
        } else {
            onClose()
        }
    }

    // ------------------------------------------------------------ 派生展示值
    val hasTrack = state.hasTrack
    val currentRate = rateOverride ?: if (controller != null) state.speed else prefRate
    // 占位曲目（等待首批直链）在「正在播放」时算等待态；若被暂停/终止则按错误或空闲提示处理。
    val errorVisible = state.errorCode != null && (!state.pending || !state.playWhenReady)
    val pendingVisible = state.pending && !errorVisible
    val pendingWaiting = state.pending && state.playWhenReady
    val errorText: String? = if (errorVisible) {
        val code = state.errorCode
        if (code != null && code in 2000..2999) "无法读取音频，请检查网络或文件后重试" else "这首歌播放失败，请重试或手动切歌"
    } else {
        null
    }
    val busy = state.buffering || (state.pending && state.playWhenReady)
    val playingNow = state.playing || state.playWhenReady
    val modeText = modeLabel(state.mode)
    val liked = currentHash != null && currentHash in likedHashes
    val lyricsReady = currentHash != null && lyricsHash == currentHash && !lyricsLoading
    val shownLyrics = if (lyricsReady) lyrics else emptyList()
    val lyricsPending = currentHash != null && !lyricsReady
    val activeLyricIndex = if (shownLyrics.isEmpty()) {
        -1
    } else {
        NativeLyrics.activeIndex(shownLyrics, state.positionMs + LYRICS_LEAD_MS)
    }
    val sleepActive = state.sleepKind != null
    val sleepNow = maxOf(sleepTick, SystemClock.elapsedRealtime())
    val sleepRemainingMs = if (sleepActive) {
        (state.sleepRemainingAtPollMs - (sleepNow - state.sleepPolledAtElapsedMs).coerceAtLeast(0L)).coerceAtLeast(0L)
    } else {
        0L
    }
    val sleepChipText = when {
        !sleepActive -> "定时"
        state.sleepFading -> "淡出中"
        state.sleepKind == "track" -> if (sleepRemainingMs > 0L) formatLongClock(sleepRemainingMs) else "本曲结束"
        else -> formatLongClock(sleepRemainingMs)
    }
    val sleepChipDescription = when {
        !sleepActive -> "睡眠定时，点击设置"
        state.sleepFading -> "睡眠定时：正在淡出，即将暂停，点击修改"
        state.sleepKind == "track" -> "睡眠定时：本曲结束后停止，点击修改"
        else -> "睡眠定时：剩余 ${formatLongClock(sleepRemainingMs)}，点击修改"
    }
    val currentTrack: NativeLibrary.Track? = currentHash?.let { hash ->
        NativeLibrary.Track(
            hash = hash,
            title = state.title.ifBlank { "未知歌曲" },
            artist = state.artist,
        )
    }
    val clockStyle = TextStyle(
        color = palette.textTertiary,
        fontSize = 11.sp,
        fontFeatureSettings = "tnum",
    )

    // ------------------------------------------------------------ 布局
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(palette.playerTop, palette.playerBottom))),
    ) {
        val windowWidth = maxWidth
        val windowHeight = maxHeight
        val tier = when {
            windowHeight < 620.dp -> PlayerTier.Dense
            windowHeight < 700.dp -> PlayerTier.Compact
            else -> PlayerTier.Roomy
        }
        val dense = tier == PlayerTier.Dense
        val compact = tier == PlayerTier.Compact
        val narrow = windowWidth < 360.dp
        val controlsPadding = if (narrow) 12.dp else if (dense) 16.dp else 24.dp
        val controlsGap = when (tier) {
            PlayerTier.Roomy -> 12.dp
            PlayerTier.Compact -> 8.dp
            PlayerTier.Dense -> 4.dp
        }
        val bottomPad = if (dense) 6.dp else 14.dp
        val actionSize = if (dense) 36.dp else 40.dp
        val actionIconSize = if (dense) 20.dp else 24.dp
        val actionGap = if (dense) 26.dp else if (compact) 38.dp else 48.dp
        val panelListMaxHeight = (windowHeight - 150.dp).coerceIn(120.dp, 420.dp)

        // 传输行按钮尺寸：按可用宽度等比收缩（窄窗/分屏不横向溢出；下限 0.55）。
        val baseSide = if (dense) 34f else 42f
        val baseSideIcon = if (dense) 19f else 22f
        val baseQueueIcon = if (dense) 20f else 24f
        val baseSkip = if (dense) 42f else 52f
        val baseSkipIcon = if (dense) 22f else 28f
        val basePlay = if (dense) 56f else 74f
        val basePlayIcon = if (dense) 24f else 30f
        val transportTotal = baseSide * 2f + baseSkip * 2f + basePlay
        val availableForTransport = (windowWidth.value - controlsPadding.value * 2f).coerceAtLeast(1f)
        val transportScale = (availableForTransport / transportTotal).coerceIn(0.55f, 1f)
        val sideSize = (baseSide * transportScale).dp
        val sideIcon = (baseSideIcon * transportScale).dp
        val queueIcon = (baseQueueIcon * transportScale).dp
        val skipSize = (baseSkip * transportScale).dp
        val skipIcon = (baseSkipIcon * transportScale).dp
        val playSize = (basePlay * transportScale).dp
        val playIcon = (basePlayIcon * transportScale).dp

        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            TopBar(
                palette = palette,
                page = pagerState.currentPage,
                showDots = hasTrack,
                showQuality = hasTrack,
                quality = quality,
                qualityBusy = qualityBusy,
                onBack = onClose,
                onSelectPage = { page -> scope.launch { pagerState.animateScrollToPage(page) } },
                onOpenQuality = { activePanel = PlayerPanel.QUALITY },
            )

            when {
                controller == null -> ConnectionState(
                    failed = connectionFailed,
                    palette = palette,
                    onRetry = { connectAttempt += 1 },
                    onBack = onClose,
                )

                !hasTrack -> EmptyState(palette = palette, onBack = onClose)

                else -> {
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                        beyondViewportPageCount = 1,
                        key = { page -> page },
                    ) { page ->
                        when (page) {
                            0 -> CoverPage(
                                state = state,
                                palette = palette,
                                rotation = { discRotation.value },
                                tier = tier,
                                narrow = narrow,
                            )

                            else -> LyricsPage(
                                lines = shownLyrics,
                                loading = lyricsPending,
                                activeIndex = activeLyricIndex,
                                palette = palette,
                                horizontalPadding = if (narrow) 14.dp else 28.dp,
                                onSeekLine = { timeMs ->
                                    controller?.let { live ->
                                        runCatching { live.seekTo(timeMs.coerceAtLeast(0L)) }
                                    }
                                },
                            )
                        }
                    }

                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Column(
                            modifier = Modifier
                                .widthIn(max = 620.dp)
                                .fillMaxWidth()
                                .padding(horizontal = controlsPadding)
                                .padding(bottom = bottomPad),
                            verticalArrangement = Arrangement.spacedBy(controlsGap),
                        ) {
                            if (errorText != null || pendingVisible) {
                                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                    if (errorText != null) {
                                        StatusPill(text = errorText, isError = true, palette = palette)
                                    } else if (pendingWaiting) {
                                        StatusPill(text = "正在准备音频地址，请稍候…", isError = false, palette = palette)
                                    } else {
                                        StatusPill(
                                            text = "等待音频地址，点击播放继续",
                                            isError = false,
                                            palette = palette,
                                            showSpinner = false,
                                        )
                                    }
                                }
                            }

                            // 操作行：喜欢 / 添加到歌单 / 分享
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(actionGap),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    PlayerIconButton(
                                        icon = if (liked) PlayerIcons.Heart else PlayerIcons.HeartOutline,
                                        contentDescription = if (liked) "取消喜欢" else "喜欢",
                                        onClick = { toggleLike() },
                                        palette = palette,
                                        size = actionSize,
                                        iconSize = actionIconSize,
                                        tint = if (liked) palette.accent else palette.textSecondary,
                                    )
                                    PlayerIconButton(
                                        icon = PlayerIcons.PlaylistAdd,
                                        contentDescription = "添加到歌单",
                                        onClick = { activePanel = PlayerPanel.PLAYLIST },
                                        palette = palette,
                                        size = actionSize,
                                        iconSize = actionIconSize,
                                    )
                                    PlayerIconButton(
                                        icon = PlayerIcons.Share,
                                        contentDescription = "分享歌曲",
                                        onClick = { shareCurrent() },
                                        palette = palette,
                                        size = actionSize,
                                        iconSize = actionIconSize,
                                    )
                                }
                            }

                            // 缓冲条固定占位；拖动进度期间隐藏，松手后按真实 buffering 恢复。
                            BufferingSlot(
                                active = busy && draggingFraction == null,
                                palette = palette,
                            )

                            val shownFraction = draggingFraction
                                ?: if (state.durationMs > 0L) {
                                    (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
                                } else {
                                    0f
                                }
                            PlayerSeekBar(
                                fraction = shownFraction,
                                enabled = state.canSeek,
                                palette = palette,
                                onDragStart = { fraction -> draggingFraction = fraction.coerceIn(0f, 1f) },
                                onDrag = { fraction -> draggingFraction = fraction.coerceIn(0f, 1f) },
                                onDragEnd = {
                                    val fraction = draggingFraction
                                    val live = controller
                                    if (fraction != null && live != null && state.canSeek) {
                                        val target = (fraction * state.durationMs).toLong().coerceIn(0L, state.durationMs)
                                        runCatching { live.seekTo(target) }
                                    }
                                    draggingFraction = null
                                },
                                onDragCancel = { draggingFraction = null },
                            )

                            // 时间行：左当前时间 / 中间倍速+定时药丸 / 右总时长
                            val shownPosition = draggingFraction?.let { (it * state.durationMs).toLong() } ?: state.positionMs
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BasicText(
                                    text = formatClock(shownPosition),
                                    modifier = Modifier.widthIn(min = 34.dp),
                                    style = clockStyle,
                                    maxLines = 1,
                                    softWrap = false,
                                )
                                Row(
                                    modifier = Modifier.weight(1f).padding(horizontal = 4.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    PillButton(
                                        text = formatRate(currentRate),
                                        active = abs(currentRate - 1f) > 0.001f,
                                        contentDescription = "播放速度：${formatRate(currentRate)}，点击调整",
                                        onClick = { activePanel = PlayerPanel.RATE },
                                        palette = palette,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    PillButton(
                                        text = sleepChipText,
                                        active = sleepActive,
                                        contentDescription = sleepChipDescription,
                                        onClick = { activePanel = PlayerPanel.SLEEP },
                                        palette = palette,
                                        icon = PlayerIcons.Moon,
                                    )
                                }
                                BasicText(
                                    text = formatClock(state.durationMs),
                                    modifier = Modifier.widthIn(min = 34.dp),
                                    style = clockStyle.copy(textAlign = TextAlign.End),
                                    maxLines = 1,
                                    softWrap = false,
                                )
                            }

                            // 传输行：模式 / 上一首 / 播放暂停 / 下一首 / 队列
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                PlayerIconButton(
                                    icon = modeIcon(state.mode),
                                    contentDescription = "播放模式：$modeText，点击切换",
                                    onClick = { cycleMode() },
                                    palette = palette,
                                    size = sideSize,
                                    iconSize = sideIcon,
                                    tint = palette.textSecondary,
                                )
                                PlayerIconButton(
                                    icon = PlayerIcons.Previous,
                                    contentDescription = "上一首",
                                    onClick = { runCatching { controller?.seekToPrevious() } },
                                    palette = palette,
                                    size = skipSize,
                                    iconSize = skipIcon,
                                    tint = palette.text,
                                    enabled = state.canPrev,
                                )
                                PlayPauseButton(
                                    playing = playingNow,
                                    busy = busy,
                                    enabled = state.canPlayPause,
                                    contentDescription = if (playingNow) "暂停" else "播放",
                                    onClick = {
                                        val live = controller
                                        if (live != null) {
                                            runCatching { if (live.playWhenReady) live.pause() else live.play() }
                                        }
                                    },
                                    palette = palette,
                                    size = playSize,
                                    iconSize = playIcon,
                                )
                                PlayerIconButton(
                                    icon = PlayerIcons.Next,
                                    contentDescription = "下一首",
                                    onClick = { runCatching { controller?.seekToNext() } },
                                    palette = palette,
                                    size = skipSize,
                                    iconSize = skipIcon,
                                    tint = palette.text,
                                    enabled = state.canNext,
                                )
                                PlayerIconButton(
                                    icon = PlayerIcons.Queue,
                                    contentDescription = "播放队列",
                                    onClick = { openQueue() },
                                    palette = palette,
                                    size = sideSize,
                                    iconSize = queueIcon,
                                    tint = palette.textSecondary,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 面板层：盖在整页（含安全区）之上；点遮罩/关闭按钮/返回键收起。
        val panel = activePanel
        if (panel != null) {
            PlayerPanelOverlay(palette = palette, onDismiss = { activePanel = null }) {
                when (panel) {
                    PlayerPanel.QUEUE -> QueuePanelContent(
                        rows = queueRows,
                        currentIndex = state.index,
                        modeLabel = modeText,
                        palette = palette,
                        listMaxHeight = panelListMaxHeight,
                        onSelect = { index ->
                            runCatching { controller?.seekTo(index, 0) }
                            activePanel = null
                        },
                        onClose = { activePanel = null },
                    )

                    PlayerPanel.PLAYLIST -> PlaylistPanelContent(
                        appContext = appContext,
                        track = currentTrack,
                        palette = palette,
                        listMaxHeight = panelListMaxHeight,
                        onToast = { message -> showToast(appContext, message) },
                        onLibraryChanged = { refreshLiked() },
                        onClose = { activePanel = null },
                    )

                    PlayerPanel.RATE -> RatePanelContent(
                        currentRate = currentRate,
                        palette = palette,
                        onSelect = { rate -> selectRate(rate) },
                        onClose = { activePanel = null },
                    )

                    PlayerPanel.QUALITY -> QualityPanelContent(
                        currentQuality = quality,
                        busy = qualityBusy,
                        pending = state.pending,
                        palette = palette,
                        listMaxHeight = panelListMaxHeight,
                        onSelect = { option -> selectQuality(option) },
                        onClose = { activePanel = null },
                    )

                    PlayerPanel.SLEEP -> SleepPanelContent(
                        sleepKind = state.sleepKind,
                        sleepMinutes = state.sleepMinutes,
                        remainingMs = sleepRemainingMs,
                        fading = state.sleepFading,
                        palette = palette,
                        listMaxHeight = panelListMaxHeight,
                        onSelectMinutes = { minutes -> selectSleepMinutes(minutes) },
                        onSelectTrack = { selectSleepTrack() },
                        onCancel = { cancelSleep() },
                        onClose = { activePanel = null },
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 顶栏与页面态

@Composable
private fun TopBar(
    palette: PlayerPalette,
    page: Int,
    showDots: Boolean,
    showQuality: Boolean,
    quality: String,
    qualityBusy: Boolean,
    onBack: () -> Unit,
    onSelectPage: (Int) -> Unit,
    onOpenQuality: () -> Unit,
) {
    Box(
        modifier = Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 8.dp),
    ) {
        PlayerIconButton(
            icon = PlayerIcons.Back,
            contentDescription = "返回",
            onClick = onBack,
            palette = palette,
            size = 44.dp,
            iconSize = 26.dp,
            modifier = Modifier.align(Alignment.CenterStart),
        )
        Column(
            modifier = Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            BasicText(
                text = "正在播放",
                style = TextStyle(
                    color = palette.textTertiary,
                    fontSize = 11.sp,
                    letterSpacing = 1.2.sp,
                    fontWeight = FontWeight.Medium,
                ),
                maxLines = 1,
            )
            if (showDots) {
                Spacer(Modifier.height(3.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PageDot(active = page == 0, label = "封面页", palette = palette, onClick = { onSelectPage(0) })
                    PageDot(active = page == 1, label = "歌词页", palette = palette, onClick = { onSelectPage(1) })
                }
            }
        }
        if (showQuality) {
            PillButton(
                text = if (qualityBusy) "切换中" else qualityLabel(quality),
                active = qualityBusy,
                contentDescription = if (qualityBusy) {
                    "正在切换音质"
                } else {
                    "当前音质：${qualityLabel(quality)}，点击切换"
                },
                onClick = onOpenQuality,
                palette = palette,
                modifier = Modifier.align(Alignment.CenterEnd),
            )
        }
    }
}

@Composable
private fun PageDot(
    active: Boolean,
    label: String,
    palette: PlayerPalette,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val width by animateDpAsState(targetValue = if (active) 14.dp else 5.dp, label = "pageDotWidth")
    Box(
        modifier = Modifier
            .size(width = 24.dp, height = 24.dp)
            .clip(CircleShape)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(width = width, height = 5.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(if (active) palette.accent else palette.textTertiary.copy(alpha = 0.4f)),
        )
    }
}

@Composable
private fun ConnectionState(
    failed: Boolean,
    palette: PlayerPalette,
    onRetry: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        if (failed) {
            BasicText(
                text = "无法连接播放会话",
                style = TextStyle(color = palette.textSecondary, fontSize = 14.sp, fontWeight = FontWeight.Medium),
            )
            Spacer(Modifier.height(8.dp))
            BasicText(
                text = "播放服务可能尚未启动；可以重试或返回。返回不会影响后台播放。",
                style = TextStyle(color = palette.textTertiary, fontSize = 12.5.sp, textAlign = TextAlign.Center, lineHeight = 18.sp),
            )
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PillActionButton(text = "重试", onClick = onRetry, palette = palette)
                PillActionButton(text = "返回", onClick = onBack, palette = palette)
            }
        } else {
            Spinner(color = palette.accent, size = 26.dp, strokeWidth = 3.dp)
            Spacer(Modifier.height(12.dp))
            BasicText(
                text = "正在连接播放会话…",
                style = TextStyle(color = palette.textSecondary, fontSize = 13.sp),
            )
        }
    }
}

@Composable
private fun EmptyState(palette: PlayerPalette, onBack: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        BasicText(
            text = "♫",
            style = TextStyle(color = palette.textTertiary, fontSize = 46.sp),
        )
        Spacer(Modifier.height(14.dp))
        BasicText(
            text = "还没有正在播放的歌曲",
            style = TextStyle(color = palette.textSecondary, fontSize = 14.sp),
        )
        Spacer(Modifier.height(18.dp))
        PillActionButton(
            text = "返回",
            onClick = onBack,
            palette = palette,
            contentDescription = "返回上一页",
        )
    }
}

// ---------------------------------------------------------------- 封面页

@Composable
private fun CoverPage(
    state: PlayerViewState,
    palette: PlayerPalette,
    rotation: () -> Float,
    tier: PlayerTier,
    narrow: Boolean,
) {
    val gap = when (tier) {
        PlayerTier.Roomy -> 22.dp
        PlayerTier.Compact -> 14.dp
        PlayerTier.Dense -> 6.dp
    }
    val titleSize = when (tier) {
        PlayerTier.Roomy -> 22.sp
        PlayerTier.Compact -> 19.sp
        PlayerTier.Dense -> 16.sp
    }
    val artistSize = when (tier) {
        PlayerTier.Roomy -> 14.sp
        PlayerTier.Compact -> 13.sp
        PlayerTier.Dense -> 12.sp
    }
    val titleBlock = when (tier) {
        PlayerTier.Roomy -> 62.dp
        PlayerTier.Compact -> 54.dp
        PlayerTier.Dense -> 44.dp
    }
    val titlePadding = if (narrow) 16.dp else 40.dp

    // 唱片直径 = min(宽 * 0.72, 页高 - 间距 - 标题块 - 余量)，夹在 [64, 300]：
    // 小窗里跟着 pager 实际高度收缩，大屏不会无限变大（对齐旧页按 pager 实测高度的算法）。
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize().padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        val byWidth = maxWidth * 0.72f
        val byHeight = maxHeight - gap - titleBlock - 10.dp
        val discSize = minOf(byWidth, maxOf(byHeight, 64.dp)).coerceIn(64.dp, 300.dp)
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            SpinningDisc(
                artworkUrl = state.artworkUri,
                rotation = rotation,
                size = discSize,
                palette = palette,
                cacheKey = state.hash,
            )
            Spacer(Modifier.height(gap))
            Column(
                modifier = Modifier.fillMaxWidth().padding(horizontal = titlePadding),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                BasicText(
                    text = state.title.ifBlank { "未知歌曲" },
                    style = TextStyle(
                        color = palette.text,
                        fontSize = titleSize,
                        fontWeight = FontWeight.ExtraBold,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(6.dp))
                BasicText(
                    text = state.artist.ifBlank { "未知歌手" },
                    style = TextStyle(
                        color = palette.textSecondary,
                        fontSize = artistSize,
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

// ---------------------------------------------------------------- 读取与工具

private fun readViewState(controller: MediaController): PlayerViewState {
    val item = controller.currentMediaItem
    val meta = item?.mediaMetadata ?: controller.mediaMetadata
    val commands = controller.availableCommands
    val duration = controller.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
    val position = controller.currentPosition.coerceAtLeast(0L)
    val observer = PlayerModule.sleepObserver.get()
    val sleepState = observer?.currentSleepTimerState()
    val sleepKind = sleepState?.kind
    val sleepAge = if (sleepKind != null) {
        observer?.currentSleepTimerSnapshotAgeMs() ?: 0L
    } else {
        0L
    }
    val sleepRawRemaining = sleepState?.remainingMs ?: 0L
    val sleepRemaining = if (sleepKind != null && sleepAge != Long.MAX_VALUE) {
        (sleepRawRemaining - sleepAge).coerceAtLeast(0L)
    } else {
        0L
    }
    val nowElapsed = SystemClock.elapsedRealtime()
    val error = controller.playerError
    // 占位项判定：本进程内 MediaController 通过 InProcessBinder 收到完整 MediaItem，可直接看
    // localConfiguration.uri.scheme；若某天拿不到 LocalConfiguration（跨进程/未来变化），退化为
    // 「正在缓冲且还没有时长」——此时要么是占位等直链、要么是刚起播还没解析出时长，均按等待态处理。
    val scheme = item?.localConfiguration?.uri?.scheme
    val pending = if (scheme != null) {
        scheme == PlayerController.PENDING_URI_SCHEME
    } else {
        controller.playbackState == Player.STATE_BUFFERING && duration <= 0L
    }
    return PlayerViewState(
        title = meta.title?.toString().orEmpty(),
        artist = meta.artist?.toString().orEmpty(),
        hash = item?.mediaId,
        index = controller.currentMediaItemIndex,
        count = controller.mediaItemCount,
        positionMs = position,
        durationMs = duration,
        playing = controller.isPlaying,
        playWhenReady = controller.playWhenReady,
        buffering = controller.playbackState == Player.STATE_BUFFERING,
        pending = pending,
        errorCode = error?.errorCode,
        artworkUri = meta.artworkUri?.toString()?.takeIf { it.isNotBlank() },
        speed = controller.playbackParameters.speed.takeIf { it.isFinite() && it > 0f } ?: 1f,
        mode = observer?.currentLogicalMode() ?: fallbackMode(controller),
        sleepKind = sleepKind?.name?.lowercase(),
        sleepMinutes = sleepState?.minutes,
        sleepRemainingAtPollMs = sleepRemaining,
        sleepFading = sleepState?.fading == true,
        sleepPolledAtElapsedMs = if (sleepKind != null) nowElapsed else 0L,
        canSeek = duration > 0L && commands.contains(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM),
        canPrev = commands.contains(Player.COMMAND_SEEK_TO_PREVIOUS),
        canNext = commands.contains(Player.COMMAND_SEEK_TO_NEXT),
        canPlayPause = commands.contains(Player.COMMAND_PLAY_PAUSE),
    )
}

private fun fallbackMode(controller: MediaController): String = when {
    controller.repeatMode == Player.REPEAT_MODE_ONE -> "single"
    controller.shuffleModeEnabled -> "shuffle"
    else -> "sequence"
}

private fun modeLabel(mode: String): String = when (mode) {
    "shuffle" -> "随机播放"
    "single" -> "单曲循环"
    else -> "列表循环"
}

private fun modeIcon(mode: String): ImageVector = when (mode) {
    "shuffle" -> PlayerIcons.Shuffle
    "single" -> PlayerIcons.RepeatOne
    else -> PlayerIcons.Repeat
}

/** 队列只读快照：按 controller 当前时间线逐项取标题/歌手（只在主线程调用）。 */
private fun readQueueRows(controller: MediaController): List<QueueRow> {
    val count = controller.mediaItemCount
    if (count <= 0) return emptyList()
    return (0 until count).map { index ->
        val item = runCatching { controller.getMediaItemAt(index) }.getOrNull()
        val meta = item?.mediaMetadata
        QueueRow(
            title = meta?.title?.toString()?.takeIf { it.isNotBlank() } ?: "未知歌曲",
            artist = meta?.artist?.toString().orEmpty(),
            hash = item?.mediaId,
        )
    }
}

/** 复用同一个 Toast：新提示先取消上一条，避免连点 / 连续操作时提示排队、越弹越晚。 */
private var activeToast: Toast? = null

private fun showToast(context: Context, text: String) {
    runCatching {
        activeToast?.cancel()
        val toast = Toast.makeText(context.applicationContext ?: context, text, Toast.LENGTH_SHORT)
        activeToast = toast
        toast.show()
    }
}
