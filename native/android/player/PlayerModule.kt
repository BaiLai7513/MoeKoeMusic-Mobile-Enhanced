package com.moekoe.music.player

import android.content.ComponentName
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MediaLibraryInfo
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.media3.session.SessionResult
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.bridge.ReadableArray
import com.facebook.react.bridge.ReadableMap
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors

/**
 * RN 侧的播放控制入口（改造清单 §2.1 的 PlayerManager 原生实现）。
 *
 * ## 为什么用 MediaController 而不是 startForegroundService
 *
 * 最初版本直接 `startForegroundService(Intent(this, MusicPlayerService::class.java))`
 * 去拉 media3 的 MediaSessionService，结果被系统杀掉：
 *
 * ```
 * RemoteServiceException$ForegroundServiceDidNotStartInTimeException:
 *   Context.startForegroundService() did not then call Service.startForeground()
 * ```
 *
 * 原因：media3 的 MediaSessionService 只在它判断该进前台时才调 startForeground()，
 * 时机由播放状态驱动，未必在系统要求的 5 秒内。
 *
 * 正确姿势是用 [MediaController] 连接会话（`MediaController.Builder(...).buildAsync()`）：
 * 连接动作本身会拉起服务，前台切换与媒体通知全部由 media3 托管。
 *
 * ## 职责边界
 *
 * Media3 owns the timeline and transport; JS supplies metadata and resolves URLs.
 * 状态经 `MoeKoePlayer:state` 事件回流，实现 MiniPlayer / 通知栏 / 锁屏读同一套状态。
 *
 * 线程：MediaController 只能在主线程访问，所有操作都 post 到 UI 线程。
 */
class PlayerModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext), com.facebook.react.bridge.LifecycleEventListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    override fun getName(): String = NAME

    init {
        sleepObserver = java.lang.ref.WeakReference(this)
        Log.i(TAG, "PlayerModule 已创建")
        // 进程重启后先把上次的解析凭证捞回来，避免后台第一次解析就因为"没有会话"失败
        restoreResolverSession()
        reactContext.addLifecycleEventListener(this)
    }

    /**
     * 统一的 JS 事件出口。
     *
     * 必须包 try/catch：播放服务可能比 React 上下文活得更久
     * （例如 JS 侧重载、Activity 销毁后服务仍在后台播放），
     * 此时 emitDeviceEvent 会抛异常并导致进程崩溃。
     */
    private fun emit(event: String, payload: Any?) {
        try {
            reactContext.emitDeviceEvent(event, payload)
        } catch (error: Throwable) {
            Log.w(TAG, "emitDeviceEvent($event) 失败（React 上下文可能已销毁）", error)
        }
    }

    /** 原生兜底解析用的目标音质（由 JS 同步）。 */
    private fun playerStoreQuality(): String = Companion.preferredQuality

    // MediaController callbacks, not an acoustic first-sample probe. No URL or media id in logs.
    private var step = 0L
    private var selected: Entry? = null
    private var readyLogged = false
    private var playingLogged = false
    private fun mark(c: MediaController, event: String, at: Long = android.os.SystemClock.elapsedRealtime()) {
        Log.i("MoeKoeStep", "id=$step index=${c.currentMediaItemIndex} event=$event ms=$at")
    }
    private fun observe(c: MediaController) {
        val e = currentEntry(c) ?: return
        if (selected !== e) {
            selected = e; step++; readyLogged = false; playingLogged = false
            if (isPending(c)) failureId++ // distinct wait even when revisiting the same queue index
            mark(c, "selected")
        }
        if (!isPending(c) && !readyLogged) { readyLogged = true; mark(c, "address_ready", e.preparedAt) }
        if (c.isPlaying && readyLogged && !playingLogged) { playingLogged = true; mark(c, "is_playing") }
    }
    private var waitEntry: Entry? = null
    private val waitTimeout = Runnable {
        val c = mediaController ?: return@Runnable
        if (waitEntry != null && waitEntry === currentEntry(c) && isPending(c) && c.playWhenReady) {
            invalidateWork(); finishFailure(c, "等待音频地址超时，请重试或手动切歌")
        }
        waitEntry = null
    }
    private fun updateWait(c: MediaController) {
        val waiting = currentEntry(c)?.takeIf { isPending(c) && c.playWhenReady && terminalEntry !== it }
        if (waiting !== waitEntry) {
            mainHandler.removeCallbacks(waitTimeout); waitEntry = waiting
            if (waiting != null) mainHandler.postDelayed(waitTimeout, 45_000L)
        }
    }

    // Main-thread only. Every ownership hand-off/playlist replacement invalidates pending writes.
    private var foreground = reactContext.lifecycleState == com.facebook.react.common.LifecycleState.RESUMED
    private var epoch = 0
    private var failureId = 0
    @Volatile private var reorderEmitPending = false
    @Volatile private var reorderEmitRequested = false
    internal fun beginReorderTransaction(): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper() || reorderEmitPending) return false
        reorderEmitPending = true
        reorderEmitRequested = false
        return true
    }

    internal fun endReorderTransaction() {
        if (Looper.myLooper() != Looper.getMainLooper()) { mainHandler.post { endReorderTransaction() }; return }
        if (!reorderEmitPending) return
        reorderEmitPending = false
        reorderEmitRequested = false
        // 事务期间被合并掉的 timeline / repeat / shuffle 事件在这里补一次：
        // refresh() 会 emitState，并按需重新计算预取窗口。
        refresh()
    }

    /** Current resolver epoch; must be read/consumed on main looper. */
    internal fun currentQueueEpoch(): Int = liveEpoch

    /** Update resolver entries after a successful real Media3 reorder transaction. */
    internal fun reorderEntriesAfterService(ids: List<String>, expectedEpoch: Int): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper() || expectedEpoch != liveEpoch || ids.isEmpty()) return false
        if (ids.any { it.isEmpty() } || ids.toSet().size != ids.size) return false
        val old = entries.toList()
        if (old.size != ids.size || old.map { it.hash }.toSet() != ids.toSet()) return false
        val byId = old.associateBy { it.hash }
        if (byId.size != old.size) return false
        entries.clear()
        ids.forEach { id -> entries.add(byId.getValue(id)) }
        queueScope += 1
        return true
    }

    private val resolverPool = java.util.concurrent.Executors.newFixedThreadPool(3)
    @Volatile private var liveEpoch = 0
    /**
     * 队列身份/下标映射代次：只在 setPlaylist / stop / removeItem / reorder 真正改变队列时递增。
     * playIndex 用它判过期（背景→前台 owner 切换会 bump epoch，但队列没变，不该取消用户的切歌）。
     */
    @Volatile private var queueScope = 0
    /** 当前预取窗口（主线程 refresh 更新）；后台任务用它判断自己是否已不在窗口内 → 提前退出。 */
    @Volatile private var currentNeighbours: Set<Int> = emptySet()
    /** RN TurboModule invalidate() 可能在后台线程调用：标记后禁止迟到的 controller 回调再写状态。 */
    @Volatile private var invalidated = false
    /** 每次新建 controller 连接 attempt 的代号；换代后旧 future 的 listener 一律作废。 */
    private var connectGeneration = 0
    /** 「当前曲解析意图」代次：新的当前曲解析递增，旧解析据此在检查点退出。 */
    private val resolveIntent = java.util.concurrent.atomic.AtomicInteger(0)
    // Logical play mode, tracked separately from ExoPlayer's repeat/shuffle flags because
    // "fixed shuffle" is a pre-permuted queue with shuffleEnabled=false + REPEAT_MODE_ALL, which
    // would otherwise collapse to "sequence". reorderItems/setPlaybackMode keep this in sync and
    // snapshot() reports it back to JS instead of re-deriving from the raw flags.
    @Volatile private var logicalMode: String = "sequence"

    // ---- 路线 A Phase 2：播放模式与队列顺序的权威状态（JS 只做镜像）----
    /** 歌单原始顺序（不随机）；随机播放时用它恢复顺序。 */
    private var baseOrder: MutableList<String> = mutableListOf()
    private var shuffleActive = false
    private var shuffleSeed = 0L
    private var queueComplete = true

    private val nativeJobs = mutableSetOf<Int>()
    private val attempted = mutableSetOf<Int>()
    private val retryTimes = mutableMapOf<String, Long>()
    // MediaController is not guaranteed to expose LocalConfiguration across a session.
    private data class Entry(val hash: String, var uri: String, val albumAudioId: String?, val local: Boolean, var preparedAt: Long = android.os.SystemClock.elapsedRealtime())
    private val entries = mutableListOf<Entry>()
    private fun entry(map: ReadableMap) = Entry(map.getString("mediaId").orEmpty(), map.getString("url").orEmpty(), map.getString("albumAudioId"), map.hasKey("local") && map.getBoolean("local"))
    private fun invalidateWork() { claimedFailure = -1; epoch++; liveEpoch = epoch; nativeJobs.clear(); attempted.clear() }
    private fun owner(active: Boolean) {
        mainHandler.post {
            if (foreground != active) {
                // Invalidate old writes, but let the new owner finish the same interrupted retry.
                if (claimedFailure == failureId && mediaController?.playerError != null && terminalId != failureId) {
                    mediaController?.currentMediaItem?.mediaId?.let { retryTimes.remove(it) }
                }
                foreground = active; invalidateWork(); refresh()
            }
        }
    }
    override fun onHostResume() = owner(true)
    override fun onHostPause() = owner(false)
    override fun onHostDestroy() = owner(false)

    /** 后台预取：向前多铺几首直链，避免 JS 冻结后顺序/固定随机切歌卡住。 */
    private val prefetchAhead = 5

    private fun neighbours(c: MediaController): List<Int> {
        val count = c.mediaItemCount
        val current = c.currentMediaItemIndex
        if (count <= 0 || current !in 0 until count) return emptyList()
        if (count == 1) return listOf(current)
        // 队列已是播放顺序（顺序/固定随机都顺序推进），向前预取 prefetchAhead 首 + 上一首。
        val result = mutableListOf<Int>()
        result.add(current)
        for (step in 1..prefetchAhead) result.add((current + step) % count)
        result.add((current - 1 + count) % count)
        return result.distinct().filter { it in entries.indices && it < count && c.getMediaItemAt(it).mediaId == entries[it].hash }
    }

    private var claimedFailure = -1
    private fun takeRetry(hash: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        retryTimes.entries.removeAll { now - it.value >= 600_000L }
        if (retryTimes.containsKey(hash)) return false
        retryTimes[hash] = now
        return true
    }
    private fun needsSource(e: Entry) = e.uri.startsWith("moekoe-pending://") ||
        (!e.local && android.os.SystemClock.elapsedRealtime() - e.preparedAt >= 1_200_000L)

    // Never drive transport from an error callback. A failed retry stays on this song.
    private var terminalEntry: Entry? = null
    // Keep the failure classification stable while replaceMediaItem/prepare acknowledgements cross the session.
    private var placeholderError: PlaybackException? = null
    private var terminalId = -1
    private var terminalText = ""
    private fun currentEntry(c: MediaController) = entries.getOrNull(c.currentMediaItemIndex)?.takeIf { it.hash == c.currentMediaItem?.mediaId }
    private fun isPending(c: MediaController) = currentEntry(c)?.uri?.startsWith("moekoe-pending://") == true

    private fun installAddress(c: MediaController, index: Int, e: Entry, item: MediaItem, js: Boolean, done: (Boolean) -> Unit) {
        val uri = item.localConfiguration?.uri?.toString()
        if (uri.isNullOrEmpty() || uri.startsWith("moekoe-pending://")) { done(false); return }
        val pending = e.uri.startsWith("moekoe-pending://")
        val at = android.os.SystemClock.elapsedRealtime()
        fun ready() {
            if (c !== mediaController || entries.getOrNull(index) !== e) { done(false); return }
            if (terminalEntry === e) terminalEntry = null
            e.uri = uri
            e.preparedAt = at
            done(true)
        }
        if (!pending) {
            // Existing resolved-URL refresh/retry path.
            //
            // replaceMediaItem 换了 URI 等于重建当前 source，播放位置会回到 0（Compose 音质切换那边
            // 就是自己 seekTo(oldPosition) 补回来的）。中途出错重试 / 过期刷新都走这里：不恢复位置，
            // 听到的就是「唱到一半又从头开始」。
            val isCurrent = index == c.currentMediaItemIndex
            val oldPosition = if (isCurrent) c.currentPosition.coerceAtLeast(0L) else 0L
            val oldPlayWhenReady = c.playWhenReady
            c.replaceMediaItem(index, item)
            if (isCurrent) {
                if (c.playbackState == Player.STATE_IDLE) c.prepare()
                if (oldPosition > 0L) c.seekTo(index, oldPosition)
                if (oldPlayWhenReady) c.play()
            }
            ready()
            return
        }
        val args = Bundle().apply {
            putInt(MusicPlayerService.ADDRESS_INDEX, index)
            putBundle(MusicPlayerService.ADDRESS_ITEM, item.toBundleIncludeLocalConfiguration(MediaLibraryInfo.INTERFACE_VERSION))
            putBoolean(MusicPlayerService.ADDRESS_JS, js)
        }
        val result = c.sendCustomCommand(MusicPlayerService.INSTALL_PENDING_ADDRESS, args)
        result.addListener({
            if (runCatching { result.get().resultCode }.getOrNull() == SessionResult.RESULT_SUCCESS) ready()
            else done(false)
        }, { mainHandler.post(it) })
    }
    private fun finishFailure(c: MediaController, text: String = "这首歌暂时无法播放，请重试或手动切歌") {
        mark(c, "failed"); terminalEntry = currentEntry(c); terminalId = failureId; terminalText = text
        c.pause(); emitState()
    }

    private fun refresh() {
        val c = mediaController ?: return
        emitState()
        if (resolverPool.isShutdown) return
        // 路线 A（原生状态机下沉）：不再按前台/后台分轨。原生**始终**负责当前曲等待、预取、
        // 出错重试的调度 —— JS 线程再慢、再被冻结，也不会出现「下一首没预取 / 出错没人重试」。
        val targets = neighbours(c)
        currentNeighbours = targets.toSet()
        attempted.retainAll(targets.toSet())
        for (i in targets) {
            val e = entries[i]
            val selectedPending = i == c.currentMediaItemIndex && isPending(c) && c.playWhenReady
            if (terminalEntry === e && terminalId == failureId) continue
            val currentFailure = i == c.currentMediaItemIndex && (c.playerError != null || selectedPending)
            if (currentFailure && c.playerError != null && c.playerError === placeholderError && !isPending(c)) continue
            if (currentFailure && (!c.playWhenReady || (terminalId == failureId && terminalEntry === e))) continue
            if (!currentFailure && !needsSource(e)) continue
            // 当前曲已经有可用直链（没 pending、没报错）时：**不**因为「20 分钟过期」主动 replace 当前
            // source —— 那会重建 source、打断播放（即使恢复位置也要重新缓冲）。让它继续播；
            // 只有真的出错走 currentFailure 分支时才重解析（那条路会保留播放位置）。
            if (!currentFailure && i == c.currentMediaItemIndex && !isPending(c)) continue
            // 当前曲（等待音源 / 出错重试）不被 2 个预取任务挡死：给它保留第 3 个名额，
            // 后台连按下一首落到未预取的曲目时不用等旧预取自然结束（否则 45s 超时直接判失败）。
            if (i in nativeJobs || (nativeJobs.size >= 2 && !currentFailure)) continue
            if (currentFailure) {
                if (!selectedPending && claimedFailure == failureId) continue
                if (!selectedPending) claimedFailure = failureId
                if (!isPending(c) && !takeRetry(e.hash)) { finishFailure(c); return }
            } else if (!attempted.add(i)) continue
            if (e.local || resolverSession.isEmpty()) {
                if (currentFailure) {
                    if (e.local && !e.uri.startsWith("moekoe-pending://")) c.prepare() else finishFailure(c)
                }
                continue
            }
            nativeJobs.add(i)
            val stamp = epoch
            val quality = playerStoreQuality()
            val session = resolverSession
            resolverPool.execute task@{
                if (stamp != liveEpoch) return@task
                val result = runCatching {
                    NativeSongResolver.resolve(e.hash, e.albumAudioId, quality, session, shouldAbort = {
                        stamp != liveEpoch || i !in currentNeighbours
                    })
                }.getOrNull()?.resolved
                mainHandler.post done@{
                    if (stamp != epoch || c !== mediaController) return@done
                    if (entries.getOrNull(i) !== e || i !in neighbours(c) || quality != playerStoreQuality() || session != resolverSession) {
                        nativeJobs.remove(i); attempted.remove(i); refresh(); return@done
                    }
                    if (result != null) {
                        val item = c.getMediaItemAt(i).buildUpon().setUri(result.uri).setCustomCacheKey(e.hash).build()
                        installAddress(c, i, e, item, js = false) { installed ->
                            if (stamp == epoch) {
                                nativeJobs.remove(i)
                                // 成功后从 attempted 移除：否则 20 分钟后 needsSource 重新为真时，
                                // 会因 attempted 里还有它而永远不再预取（20 分钟过期刷新失效）。
                                if (installed) attempted.remove(i)
                                if (!installed && currentEntry(c) === e && c.playWhenReady && isPending(c)) finishFailure(c)
                            }
                            refresh()
                        }
                    } else {
                        nativeJobs.remove(i)
                        if (i == c.currentMediaItemIndex && c.playWhenReady && (c.playerError != null || isPending(c))) finishFailure(c)
                        refresh()
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 状态回流

    /**
     * 重排事务进行中：大歌单逐个 moveMediaItem 会触发 O(N) 次 timeline/repeat/shuffle 回调，
     * 每次都 refresh + emitState 会把主线程和 RN 桥打满。事务期间只记「有变化」，
     * 结束后由 endReorderTransaction() 统一 refresh 一次。
     */
    private fun reorderSuppressed(): Boolean {
        if (!reorderEmitPending) return false
        reorderEmitRequested = true
        return true
    }

    private val playerListener = object : Player.Listener {
        override fun onRepeatModeChanged(repeatMode: Int) {
            if (reorderSuppressed()) return
            refresh()
        }
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            if (reorderSuppressed()) return
            refresh()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            emitState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) terminalEntry = null
            emitState()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) selected = null
            if (terminalEntry !== mediaController?.let { currentEntry(it) }) terminalEntry = null
            if (reorderSuppressed()) return
            mainHandler.post { refresh() }
        }
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (playWhenReady && terminalEntry != null) { terminalEntry = null; invalidateWork() }
            mainHandler.post { refresh() }
        }
        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            if (reorderSuppressed()) return
            mainHandler.post { refresh() }
        }
        override fun onPlayerError(error: PlaybackException) {
            placeholderError = if (mediaController?.let { isPending(it) } == true) error else null
            failureId++
            // 路线 A：出错后的重试/归因也由原生统一调度（前台同样 refresh）。
            mainHandler.post { refresh() }
            Log.e(TAG, "播放出错: ${error.errorCodeName}")
            mediaController?.let { mark(it, "failed") }
            emitState()
        }
        // 刻意不监听 onEvents：播放中会被高频触发，每次 emit 都过一次 RN 桥。
        // 播放进度由 JS 侧按需轮询 getState()（且仅在播放中轮询）。
    }

    // 最近一次 publishSleepTimerState 的快照，供 Compose 全屏页轮询时做本地倒计时
    // （remainingMs - snapshotAge），不必依赖 JS 侧再转一次倒计时状态。
    @Volatile private var sleepTimerStateSnapshot: NativeSleepTimer.State? = null
    @Volatile private var sleepTimerSnapshotAt: Long = 0L

    internal fun publishSleepTimerState(state: NativeSleepTimer.State, completed: Boolean) {
        // 先写时基再写状态：读侧先读状态再读时基，最坏只是短暂看到旧状态 + 新时基，
        // 不会出现「新状态 + 0 时基」把剩余时间错误拉长。
        sleepTimerSnapshotAt = android.os.SystemClock.elapsedRealtime()
        sleepTimerStateSnapshot = state
        emit(EVENT_SLEEP_TIMER, Arguments.createMap().apply {
            putString("kind", state.kind?.name?.lowercase())
            putDouble("minutes", state.minutes ?: 0.0)
            putDouble("remainingMs", state.remainingMs.toDouble())
            putBoolean("fading", state.fading)
            putBoolean("completed", completed)
        })
    }

    /** 当前逻辑播放模式（sequence / shuffle / single），供 Compose 全屏页显示与轮询。 */
    internal fun currentLogicalMode(): String = logicalMode

    /** 原生内部（同模块）的事件出口：复用带异常保护的 [emit]，主线程/IO 线程都可调用。 */
    internal fun emitNativeEvent(name: String, payload: Any?) = emit(name, payload)

    /**
     * 向 JS 发送 UI 指令（Compose 全屏页 → JS store）：事件 `MoeKoePlayer:uiCommand`，
     * payload 为 `command` + extras（String / Boolean / Int / Number）。
     *
     * Arguments map 的构造与 emit 统一放到主线程执行，保证线程安全与事件顺序。
     */
    internal fun sendUiCommand(command: String, extras: Map<String, Any?> = emptyMap()) {
        // 拷贝一份，避免调用方在 post 之后修改 map，也保证跨线程读取安全。
        val safeExtras = extras.toMap()
        val post = Runnable {
            val payload = Arguments.createMap().apply {
                putString("command", command)
                for ((key, value) in safeExtras) {
                    when (value) {
                        null -> putNull(key)
                        is String -> putString(key, value)
                        is Boolean -> putBoolean(key, value)
                        is Int -> putInt(key, value)
                        is Number -> putDouble(key, value.toDouble())
                        else -> putString(key, value.toString())
                    }
                }
            }
            emit(EVENT_UI_COMMAND, payload)
        }
        if (Looper.myLooper() == Looper.getMainLooper()) post.run() else mainHandler.post(post)
    }

    /** 最近一次 [publishSleepTimerState] 的快照；null 表示本进程内尚未发布过睡眠定时状态。 */
    internal fun currentSleepTimerState(): NativeSleepTimer.State? = sleepTimerStateSnapshot

    /**
     * 距最近一次睡眠定时快照的 elapsedRealtime 毫秒差。
     * 快照为空时返回 [Long.MAX_VALUE]，表示「没有可用时基」；调用方应先确认
     * [currentSleepTimerState] 非空（且 `kind != null`）再计算 `remainingMs - age`。
     */
    internal fun currentSleepTimerSnapshotAgeMs(): Long {
        if (sleepTimerStateSnapshot == null) return Long.MAX_VALUE
        return (android.os.SystemClock.elapsedRealtime() - sleepTimerSnapshotAt).coerceAtLeast(0L)
    }

    @ReactMethod
    fun sleepTimer(action: String, minutes: Double, promise: Promise) {
        mainHandler.post {
            withController(promise, onUnavailable = { promise.reject("E_SLEEP_TIMER", "连接播放服务超时") }) { c ->
                dispatchSleepTimer(c, action, minutes) { ok -> promise.resolve(ok) }
            }
        }
    }

    /**
     * Compose 全屏页直连：把睡眠定时命令直接发给同进程的 [MusicPlayerService]，
     * 不经过 JS 桥（JS 仍会收到 `MoeKoePlayer:sleepTimer` 事件并同步 React 侧状态）。
     * 回调在主线程触发；连接不到服务时回 `false`。
     */
    internal fun sendSleepTimerCommand(action: String, minutes: Double, onResult: (Boolean) -> Unit) {
        mainHandler.post {
            withController(null, onUnavailable = { mainHandler.post { onResult(false) } }) { c ->
                dispatchSleepTimer(c, action, minutes, onResult)
            }
        }
    }

    private fun dispatchSleepTimer(c: MediaController, action: String, minutes: Double, onResult: (Boolean) -> Unit) {
        try {
            val args = Bundle().apply {
                putString(MusicPlayerService.SLEEP_ACTION, action)
                putDouble(MusicPlayerService.SLEEP_MINUTES, minutes)
            }
            val result = c.sendCustomCommand(MusicPlayerService.SLEEP_TIMER, args)
            result.addListener(
                { onResult(runCatching { result.get().resultCode }.getOrNull() == SessionResult.RESULT_SUCCESS) },
                { mainHandler.post(it) },
            )
        } catch (_: Exception) {
            onResult(false)
        }
    }

    private fun emitState() {
        val controller = mediaController ?: return
        observe(controller); updateWait(controller)
        emit(EVENT_STATE, snapshot(controller))
    }

    private fun snapshot(controller: MediaController) = Arguments.createMap().apply {
        val err = controller.playerError
        val terminal = terminalEntry != null && terminalEntry === currentEntry(controller) && terminalId == failureId
        val waiting = (isPending(controller) || (err != null && err === placeholderError)) && !terminal
        putBoolean("pendingSource", waiting)
        putBoolean("terminal", terminal)
        putString("mode", when {
            controller.repeatMode == Player.REPEAT_MODE_ONE -> "single"
            controller.shuffleModeEnabled -> "shuffle"
            else -> logicalMode
        })
        putBoolean("playing", controller.isPlaying)
        putBoolean(
            "buffering",
            !terminal && (if (waiting) controller.playWhenReady else controller.playbackState == Player.STATE_BUFFERING)
        )
        putDouble("positionMs", controller.currentPosition.coerceAtLeast(0L).toDouble())
        val duration = controller.duration
        putDouble("durationMs", if (duration > 0) duration.toDouble() else 0.0)
        putString("mediaId", controller.currentMediaItem?.mediaId)
        putInt("index", controller.currentMediaItemIndex)
        // 随机模式下「下一首」是乱序的，JS 必须知道 ExoPlayer 认定的下一首是谁，
        // 才能提前把直链解析好；否则会撞上占位符、表现为「一首放完卡住」。
        putInt("nextIndex", controller.nextMediaItemIndex)
        putInt("previousIndex", controller.previousMediaItemIndex)
        putInt("epoch", epoch)
        putBoolean("jsOwnsWork", foreground)
        // 路线 A：原生统一调度解析/预取/失败重试（前台也跑）；JS 只做镜像 + 前台专属自愈。
        putBoolean("nativeOwnsWork", true)
        // 路线 A Phase 2：模式/顺序权威也在原生（JS 只按这些标志做保护判断）。
        putBoolean("shuffleActive", shuffleActive)
        putBoolean("queueComplete", queueComplete)
        putBoolean("playWhenReady", controller.playWhenReady)
        putInt("failureId", failureId)
        putArray("targets", Arguments.createArray().apply { for (i in neighbours(controller)) if (needsSource(entries[i])) pushMap(Arguments.createMap().apply { putInt("index", i); putString("hash", entries[i].hash) }) })
        putString("error", when {
            terminal -> terminalText
            waiting || err == null -> null
            err.errorCode in 2000..2999 -> "无法读取音频，请检查网络或文件后重试"
            else -> "这首歌播放失败，请重试或手动切歌"
        })
    }

    // ---------------------------------------------------------------- 连接管理

    /**
     * 拿到可用的 [MediaController]，没有就先发起连接。
     *
     * [retriesLeft] 必须递减：早先的版本在「等待连接」分支里递归时没递减，
     * 一旦服务连不上就会每 50ms 无限递归（CPU 空转 + 内存增长），
     * 属于必须堵死的稳定性问题。现在最多等 [CONNECT_TIMEOUT_TICKS] × 50ms 后报错。
     */
    private fun withController(
        promise: Promise?,
        retriesLeft: Int = CONNECT_TIMEOUT_TICKS,
        onUnavailable: (() -> Unit)? = null,
        block: (MediaController) -> Unit,
    ) {
        mediaController?.let { controller ->
            block(controller)
            return
        }

        val pending = controllerFuture
        if (pending != null && !pending.isDone) {
            if (retriesLeft <= 0) {
                Log.w(TAG, "连接播放服务超时")
                // 不能只 reject 了事：不取消 future / 不换代数的话，后续每次调用都要再空等 5 秒，
                // 而且这个迟到的 future 成功后仍会执行已经被拒绝的 block（setPlaylist 等副作用）。
                if (controllerFuture === pending) {
                    connectGeneration += 1
                    controllerFuture = null
                    runCatching { MediaController.releaseFuture(pending) }
                        .onFailure { Log.w(TAG, "取消超时连接失败", it) }
                }
                promise?.reject("E_CONTROLLER_TIMEOUT", "连接播放服务超时")
                onUnavailable?.invoke()
                return
            }
            mainHandler.postDelayed({ withController(promise, retriesLeft - 1, onUnavailable, block) }, 50L)
            return
        }

        // 走到这里说明没有连接、且没有在途连接（或上一次已失败）→ 重建
        if (pending != null) {
            controllerFuture = null
        }

        Log.i(TAG, "连接 MusicPlayerService (MediaController.buildAsync)")
        val token = SessionToken(
            reactContext,
            ComponentName(reactContext, MusicPlayerService::class.java)
        )

        val future = try {
            MediaController.Builder(reactContext, token).buildAsync()
        } catch (error: Throwable) {
            Log.e(TAG, "创建 MediaController 失败", error)
            promise?.reject("E_CONTROLLER_FAILED", error.message, error)
            onUnavailable?.invoke()
            return
        }
        val generation = ++connectGeneration
        controllerFuture = future

        future.addListener(
            {
                if (invalidated || generation != connectGeneration) {
                    // 已销毁 / 已被更新的连接取代：迟到的 controller 不能接管状态，只释放掉。
                    mainHandler.post { runCatching { MediaController.releaseFuture(future) } }
                    return@addListener
                }
                try {
                    val controller = future.get()
                    mediaController = controller
                    controller.addListener(playerListener)
                    Log.i(TAG, "MediaController 已连接")
                    emitState()
                    block(controller)
                } catch (error: Throwable) {
                    Log.e(TAG, "MediaController 连接失败", error)
                    if (generation == connectGeneration) controllerFuture = null
                    promise?.reject("E_CONTROLLER_FAILED", error.message, error)
                    onUnavailable?.invoke()
                }
            },
            MoreExecutors.directExecutor()
        )
    }

    // ---------------------------------------------------------------- methods

    /** 用 JS 传来的元数据构造一个 MediaItem。 */
    private fun buildMediaItem(uri: String, metadata: ReadableMap): MediaItem {
        val mediaMetadata = MediaMetadata.Builder()
            .setTitle(metadata.getString("title"))
            .setArtist(metadata.getString("artist"))
            .setAlbumTitle(metadata.getString("albumTitle"))
            .setArtworkUri(metadata.getString("artworkUrl")?.let { android.net.Uri.parse(it) })
            .build()

        val mediaId = metadata.getString("mediaId") ?: uri

        return MediaItem.Builder()
            .setUri(uri)
            .setMediaId(mediaId)
            /*
             * 播放缓存的键用**歌曲 hash**，不用 URI。
             *
             * 酷狗直链里带时间戳（/202610101256/…），同一首歌每次解析出的 URL 都不同；
             * 若以 URI 为键，缓存永远命中不了。PlayerController 里的 CacheKeyFactory
             * 读的就是这个 key，所以这里必须给稳定值。
             */
            .setCustomCacheKey(mediaId)
            .setMediaMetadata(mediaMetadata)
            .build()
    }

    /**
     * 用整条队列建立 ExoPlayer 播放列表。
     *
     * 为什么必须这么做（而不是单曲 setMediaItem）：
     * 系统媒体卡片上的「上一首/下一首」按钮**是否可点**，取决于
     * `Player.hasNextMediaItem()/hasPreviousMediaItem()`。单曲模式下这两个恒为 false，
     * 按钮就是灰的；只在 `MediaSession.Callback.onConnect` 里声明命令可用没有用 ——
     * media3 会把声明出的命令与 Player 的真实能力取交集，结果仍是不可用。
     *
     * [items] 里每项的 `url` 允许先给占位符（未解析直链的曲目），
     * JS 侧会用 [replaceItem] 提前把「当前 + 后面几首」换成真实直链。
     */
    /**
     * JS 同步登录态供原生兜底解析使用。凭据仅在 Android Keystore 派生的 AES/GCM
     * 密钥保护下写入 app-private SharedPreferences；绝不再保存明文或记录字段/凭据。
     * 传空 map 表示清除（logout bridge 仍由 JS 调用方接入）。
     */
    @ReactMethod
    fun setResolverSession(session: com.facebook.react.bridge.ReadableMap, promise: Promise) {
        val map = mutableMapOf<String, String>()
        val iterator = session.keySetIterator()
        while (iterator.hasNextKey()) {
            val key = iterator.nextKey()
            if (session.hasKey(key)) map[key] = session.getString(key) ?: ""
        }
        if (map.isEmpty()) {
            synchronized(resolverSessionLock) {
                Companion.resolverSession = emptyMap()
                resolverSessionPrefs()?.edit()
                    ?.remove(KEY_RESOLVER_SESSION_ENCRYPTED)
                    // Remove old plaintext entry without ever reading or migrating its value.
                    ?.remove(KEY_RESOLVER_SESSION_LEGACY)
                    ?.apply()
            }
            promise.resolve(true)
            return
        }
        try {
            val prefs = resolverSessionPrefs()
                ?: throw IllegalStateException("Resolver session storage unavailable")
            val encrypted = encryptResolverSession(map)
            synchronized(resolverSessionLock) {
                prefs.edit()
                    .putString(KEY_RESOLVER_SESSION_ENCRYPTED, encrypted)
                    .remove(KEY_RESOLVER_SESSION_LEGACY)
                    .commit()
                    .also { if (!it) throw IllegalStateException("Encrypted resolver session commit failed") }
                Companion.resolverSession = map.toMap()
            }
            promise.resolve(true)
        } catch (error: Throwable) {
            synchronized(resolverSessionLock) { Companion.resolverSession = emptyMap() }
            Log.e(TAG, "Encrypted resolver session update failed closed (${error.javaClass.simpleName})")
            promise.resolve(false)
        }
    }

    private fun resolverSessionPrefs() = runCatching {
        reactContext.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
    }.getOrNull()

    /** Restore only authenticated AES/GCM ciphertext. Legacy plaintext is deleted, never read. */
    private fun restoreResolverSession() {
        synchronized(resolverSessionLock) {
            if (Companion.resolverSession.isNotEmpty()) return
            try {
                val prefs = resolverSessionPrefs() ?: return
                val encrypted = prefs.getString(KEY_RESOLVER_SESSION_ENCRYPTED, null)
                // Delete the old plaintext format without reading its contents.
                if (prefs.contains(KEY_RESOLVER_SESSION_LEGACY)) {
                    prefs.edit().remove(KEY_RESOLVER_SESSION_LEGACY).apply()
                }
                if (encrypted.isNullOrEmpty()) return
                Companion.resolverSession = decryptResolverSession(encrypted)
            } catch (error: Throwable) {
                Companion.resolverSession = emptyMap()
                resolverSessionPrefs()?.edit()?.remove(KEY_RESOLVER_SESSION_ENCRYPTED)?.apply()
                Log.e(TAG, "Encrypted resolver session restore failed closed (${error.javaClass.simpleName})")
            }
        }
    }

    private fun encryptResolverSession(session: Map<String, String>): String {
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = (keyStore.getKey(RESOLVER_SESSION_KEY_ALIAS, null) as? javax.crypto.SecretKey)
            ?: javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
                init(android.security.keystore.KeyGenParameterSpec.Builder(
                    RESOLVER_SESSION_KEY_ALIAS,
                    android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
                ).setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build())
                generateKey()
            }
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(RESOLVER_SESSION_AAD)
        val ciphertext = cipher.doFinal(org.json.JSONObject(session).toString().toByteArray(Charsets.UTF_8))
        val iv = cipher.iv
        val payload = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, payload, 0, iv.size)
        System.arraycopy(ciphertext, 0, payload, iv.size, ciphertext.size)
        return android.util.Base64.encodeToString(payload, android.util.Base64.NO_WRAP)
    }

    private fun decryptResolverSession(encoded: String): Map<String, String> {
        val payload = android.util.Base64.decode(encoded, android.util.Base64.NO_WRAP)
        require(payload.size > RESOLVER_SESSION_IV_BYTES) { "Invalid encrypted resolver payload" }
        val iv = payload.copyOfRange(0, RESOLVER_SESSION_IV_BYTES)
        val ciphertext = payload.copyOfRange(RESOLVER_SESSION_IV_BYTES, payload.size)
        val keyStore = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = keyStore.getKey(RESOLVER_SESSION_KEY_ALIAS, null) as? javax.crypto.SecretKey
            ?: throw IllegalStateException("Resolver session key missing")
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, iv))
        cipher.updateAAD(RESOLVER_SESSION_AAD)
        val json = org.json.JSONObject(String(cipher.doFinal(ciphertext), Charsets.UTF_8))
        return buildMap {
            val keys = json.keys()
            while (keys.hasNext()) {
                val keyName = keys.next()
                put(keyName, json.getString(keyName))
            }
        }
    }

    /** JS 同步目标音质（设置变更时调用）。 */
    @ReactMethod
    fun setPreferredQuality(quality: String, promise: Promise) {
        setPreferredQualityDirect(quality)
        promise.resolve(true)
    }

    /**
     * 原生解析直链（与 JS resolveSongSourceRaw 同一套：privilege → 分档 hash → song_url）。
     * 返回 { uri, quality, extName, durationMs, fileSize }；风控时返回 { risk: true }；
     * 被更新的当前曲解析取代时返回 { aborted: true }；其余失败返回 null。
     *
     * [priority] = 这次解析代表「用户当前意图」（点歌/切歌/重试当前曲）：递增 [resolveIntent]，
     * 让仍在跑的旧当前曲解析与预取在下一个检查点退出；预取类解析不递增，彼此不会互相取消。
     */
    @ReactMethod
    fun resolveUrl(
        hash: String,
        albumAudioId: String?,
        quality: String,
        priority: Boolean,
        promise: Promise,
    ) {
        val intent = if (priority) resolveIntent.incrementAndGet() else resolveIntent.get()
        Thread {
            val outcome = NativeSongResolver.resolve(
                hash = hash,
                albumAudioId = albumAudioId,
                quality = quality,
                session = Companion.resolverSession,
                shouldAbort = { intent != resolveIntent.get() },
            )
            mainHandler.post {
                if (outcome.riskBlocked) {
                    val payload = com.facebook.react.bridge.Arguments.createMap()
                    payload.putBoolean("risk", true)
                    promise.resolve(payload)
                    return@post
                }
                if (outcome.aborted) {
                    val payload = com.facebook.react.bridge.Arguments.createMap()
                    payload.putBoolean("aborted", true)
                    promise.resolve(payload)
                    return@post
                }
                val result = outcome.resolved
                if (result == null) {
                    promise.resolve(null)
                    return@post
                }
                val payload = com.facebook.react.bridge.Arguments.createMap()
                payload.putString("uri", result.uri)
                payload.putString("quality", result.quality)
                payload.putString("extName", result.extName)
                payload.putDouble("durationMs", result.durationSeconds * 1000.0)
                payload.putDouble("fileSize", result.fileSize)
                promise.resolve(payload)
            }
        }.start()
    }

    /**
     * 原生拉取歌词（search_lyric + lyric 两段式），返回原始 LRC 文本或 null。
     * 解析仍交给 JS 的 parseLrc（渲染循环同步），这里只把网络从 JS 挪到原生。
     */
    @ReactMethod
    fun fetchLyrics(hash: String, albumAudioId: String?, promise: Promise) {
        Thread {
            val result = NativeSongResolver.fetchLyrics(hash, albumAudioId, Companion.resolverSession)
            mainHandler.post { promise.resolve(result) }
        }.start()
    }

    /**
     * 发一次 REORDER_ITEMS 事务并等结果（epoch / 当前曲校验 + 失败回滚 logicalMode）。
     * reorderItems（旧 JS 路径）与 switchMode（路线 A Phase 2）共用同一套原子重排。
     */
    private fun requestReorder(
        c: MediaController,
        ids: List<String>,
        currentMediaId: String,
        epochValue: Int,
        mode: String,
        onDone: (Boolean) -> Unit,
    ) {
        // Set the logical mode before the reorder so the state emission triggered by the
        // moveMediaItem / repeatMode / shuffleModeEnabled writes already reports the new mode.
        val previousLogicalMode = logicalMode
        logicalMode = mode
        val args = Bundle().apply {
            putStringArrayList(MusicPlayerService.REORDER_IDS, ArrayList(ids))
            putString(MusicPlayerService.REORDER_CURRENT_ID, currentMediaId)
            putInt(MusicPlayerService.REORDER_EPOCH, epochValue)
            putString(MusicPlayerService.REORDER_MODE, mode)
        }
        val future = c.sendCustomCommand(MusicPlayerService.REORDER_ITEMS, args)
        future.addListener({
            val ok = runCatching { future.get().resultCode == SessionResult.RESULT_SUCCESS }.getOrDefault(false)
            val committed = ok && epochValue == liveEpoch && c.currentMediaItem?.mediaId == currentMediaId
            if (!committed) logicalMode = previousLogicalMode
            // 旧 reorderItems 路径也要同步随机状态，保证后续 switchMode 的判断与真实顺序一致。
            if (committed) {
                if (mode == "shuffle") shuffleActive = true
                else if (mode == "sequence") shuffleActive = false
            }
            onDone(committed)
        }, mainHandler::post)
    }

    @ReactMethod
    fun reorderItems(mediaIds: ReadableArray, currentMediaId: String, expectedEpoch: Double, mode: String, promise: Promise) {
        val ids = try {
            (0 until mediaIds.size()).map { i ->
                require(!mediaIds.isNull(i))
                requireNotNull(mediaIds.getString(i))
            }
        } catch (_: Throwable) {
            promise.resolve(false)
            return
        }
        mainHandler.post {
            withController(promise) { c ->
                val epochValue = expectedEpoch.toInt()
                if (epochValue != liveEpoch || c.currentMediaItem?.mediaId != currentMediaId) { promise.resolve(false); return@withController }
                requestReorder(c, ids, currentMediaId, epochValue, mode) { committed -> promise.resolve(committed) }
            }
        }
    }

    private fun playIndexResult(ok: Boolean, reason: String?, index: Int) = Arguments.createMap().apply {
        putBoolean("ok", ok)
        if (reason != null) putString("reason", reason)
        putInt("index", index)
    }

    private fun switchResult(
        ok: Boolean,
        mode: String,
        reason: String? = null,
        order: List<String>? = null,
        base: List<String>? = null,
        index: Int = -1,
        shuffle: Boolean = shuffleActive,
    ) = Arguments.createMap().apply {
        putBoolean("ok", ok)
        putString("mode", mode)
        if (reason != null) putString("reason", reason)
        if (order != null) putArray("order", Arguments.createArray().apply { order.forEach { pushString(it) } })
        if (base != null) putArray("base", Arguments.createArray().apply { base.forEach { pushString(it) } })
        putInt("index", index)
        putBoolean("shuffleActive", shuffle)
        putBoolean("queueComplete", queueComplete)
    }

    /**
     * 路线 A Phase 2：播放模式切换 / 固定随机顺序规划由原生统一完成。
     *
     * JS 的 setMode 只发这一个命令，再按返回的 order/base/index/mode 重排自己的元数据镜像：
     * - shuffle：要求队列完整且与原生列表一致 → 固定随机（锚定当前曲）→ 原子重排；
     * - sequence：随机中 → 恢复 baseOrder；否则只设列表循环；
     * - single：只设单曲循环（保留随机顺序状态，可叠在随机顺序上）。
     * 返回 { ok, mode, reason?, order?, base?, index, shuffleActive, queueComplete }。
     */
    @ReactMethod
    fun switchMode(mode: String, promise: Promise) {
        mainHandler.post {
            withController(promise) { c ->
                try {
                    val current = c.currentMediaItem?.mediaId
                    val count = c.mediaItemCount
                    if (current == null || count == 0 || entries.size != count) {
                        promise.resolve(switchResult(false, mode, "stale")); return@withController
                    }
                    val currentMode = when {
                        c.repeatMode == Player.REPEAT_MODE_ONE -> "single"
                        c.shuffleModeEnabled || logicalMode == "shuffle" -> "shuffle"
                        else -> "sequence"
                    }
                    if (currentMode == mode) {
                        promise.resolve(switchResult(true, mode, index = c.currentMediaItemIndex)); return@withController
                    }
                    when (mode) {
                        "shuffle" -> {
                            if (shuffleActive) {
                                // single → shuffle：保留已有随机顺序，只恢复列表循环。
                                logicalMode = "shuffle"
                                c.repeatMode = Player.REPEAT_MODE_ALL
                                emitState()
                                promise.resolve(switchResult(true, "shuffle", index = c.currentMediaItemIndex))
                                return@withController
                            }
                            val hashes = entries.map { it.hash }
                            val baseOk = baseOrder.size == hashes.size && baseOrder.toSet() == hashes.toSet() && hashes.toSet().size == hashes.size
                            if (!queueComplete || !baseOk || current !in baseOrder) {
                                promise.resolve(switchResult(false, "shuffle", "incomplete")); return@withController
                            }
                            val seed = ++shuffleSeed
                            val ids = try {
                                QueueShuffle.shuffleHashes(baseOrder, current, seed)
                            } catch (error: Throwable) {
                                Log.w(TAG, "shuffle plan 失败: ${error.message}")
                                promise.resolve(switchResult(false, "shuffle", "bad-order")); return@withController
                            }
                            requestReorder(c, ids, current, epoch, "shuffle") { committed ->
                                if (committed) { shuffleActive = true; emitState() }
                                promise.resolve(
                                    if (committed) switchResult(true, "shuffle", order = ids, base = baseOrder.toList(), index = ids.indexOf(current))
                                    else switchResult(false, "shuffle", "reorder-failed")
                                )
                            }
                        }
                        "sequence" -> {
                            if (shuffleActive) {
                                val hashes = entries.map { it.hash }
                                val baseOk = baseOrder.size == hashes.size && baseOrder.toSet() == hashes.toSet()
                                if (!baseOk) baseOrder = hashes.toMutableList()
                                val ids = QueueShuffle.restoreBase(baseOrder, current)
                                if (ids == null) { promise.resolve(switchResult(false, "sequence", "bad-order")); return@withController }
                                requestReorder(c, ids, current, epoch, "sequence") { committed ->
                                    if (committed) { shuffleActive = false; emitState() }
                                    promise.resolve(
                                        if (committed) switchResult(true, "sequence", order = ids, base = baseOrder.toList(), index = ids.indexOf(current))
                                        else switchResult(false, "sequence", "reorder-failed")
                                    )
                                }
                            } else {
                                logicalMode = "sequence"
                                c.repeatMode = Player.REPEAT_MODE_ALL
                                emitState()
                                promise.resolve(switchResult(true, "sequence", index = c.currentMediaItemIndex))
                            }
                        }
                        "single" -> {
                            logicalMode = "single"
                            c.repeatMode = Player.REPEAT_MODE_ONE
                            emitState()
                            promise.resolve(switchResult(true, "single", index = c.currentMediaItemIndex))
                        }
                        else -> promise.resolve(switchResult(false, mode, "bad-mode"))
                    }
                } catch (error: Throwable) {
                    Log.e(TAG, "switchMode 失败", error)
                    promise.reject("E_SWITCH_MODE_FAILED", error.message, error)
                }
            }
        }
    }

    /**
     * 建立/替换整条播放列表并从 startIndex 准备起播。
     *
     * [autoPlay] 由 JS 按用户此刻的播放意图传入：解析期间用户若按了暂停（或通知栏暂停），
     * 这里只 prepare 不 play —— 避免「点了暂停，慢解析结果回来后自己又响了」。
     */
    @ReactMethod
    fun setPlaylist(items: ReadableArray, startIndex: Double, autoPlay: Boolean, complete: Boolean, newQueue: Boolean, promise: Promise) {
        Log.i(TAG, "setPlaylist() 收到 ${items.size()} 首，startIndex=$startIndex autoPlay=$autoPlay complete=$complete newQueue=$newQueue")
        mainHandler.post {
            withController(promise) { controller ->
                try {
                    val mediaItems = (0 until items.size()).mapNotNull { i ->
                        val map = items.getMap(i) ?: return@mapNotNull null
                        val url = map.getString("url") ?: return@mapNotNull null
                        buildMediaItem(url, map)
                    }

                    if (mediaItems.isEmpty()) {
                        promise.reject("E_EMPTY_PLAYLIST", "播放列表为空")
                        return@withController
                    }

                    val start = startIndex.toInt().coerceIn(0, mediaItems.size - 1)
                    invalidateWork()
                    queueScope += 1
                    terminalEntry = null
                    entries.clear()
                    for (i in 0 until items.size()) items.getMap(i)?.let { entries.add(entry(it)) }
                    // 路线 A Phase 2：队列顺序/模式权威状态跟着整表重建走。
                    // - 新队列（playTracks）→ 重置随机状态与 base 顺序；
                    // - 原地重建（失败重试等）→ 仍在随机且曲目集合没变时保留 base/随机状态；
                    // - 集合对不上 → 退出随机、把当前顺序当新 base（宁可顺序不随机，也不要错位）。
                    val hashes = entries.map { it.hash }
                    val sameSet = baseOrder.size == hashes.size && baseOrder.toSet() == hashes.toSet()
                    if (newQueue || !shuffleActive || !sameSet) baseOrder = hashes.toMutableList()
                    if (newQueue) shuffleSeed = 0
                    if (newQueue || !sameSet) shuffleActive = false
                    queueComplete = complete
                    controller.setMediaItems(mediaItems, start, 0L)
                    controller.prepare()
                    if (autoPlay) controller.play() else controller.pause()
                    Log.i(TAG, "setPlaylist() 已下发：${mediaItems.size} 首，从 $start 开始，autoPlay=$autoPlay")
                    promise.resolve(true)
                } catch (error: Throwable) {
                    Log.e(TAG, "setPlaylist() 失败", error)
                    promise.reject("E_SET_PLAYLIST_FAILED", error.message, error)
                }
            }
        }
    }

    /**
     * 追加后续分页的曲目到播放列表末尾（JS 后台补齐歌单时调用）。
     *
     * 为什么必须有它：`setPlaylist` 只在开播那一刻下发一次，之后 JS 侧「补全歌单剩余页」
     * 只加了 JS 队列。原生列表长度还停在第一页，播到末尾时 `hasNextMediaItem()` 是 false
     * —— 表现就是「第一页最后一首放完卡住，不进第二页」。
     *
     * 用 `addMediaItems` 而不是重建列表：重建会让当前曲目重新加载（听感上就是一次卡顿）。
     */
    @ReactMethod
    fun appendItems(items: ReadableArray, completeAfterAppend: Boolean, promise: Promise) {
        mainHandler.post {
            val controller = mediaController
            if (controller == null) {
                promise.resolve(false)
                return@post
            }
            try {
                val mediaItems = (0 until items.size()).mapNotNull { i ->
                    val map = items.getMap(i) ?: return@mapNotNull null
                    val url = map.getString("url") ?: return@mapNotNull null
                    buildMediaItem(url, map)
                }
                if (mediaItems.isEmpty()) {
                    promise.resolve(false)
                    return@post
                }
                for (i in 0 until items.size()) items.getMap(i)?.let { entries.add(entry(it)) }
                controller.addMediaItems(mediaItems)
                // 追加的分页也要进 base 顺序（关闭随机时按歌单序恢复）；随机中 JS 会拒绝追加。
                baseOrder.addAll(mediaItems.map { it.mediaId })
                queueComplete = completeAfterAppend
                Log.i(
                    TAG,
                    "appendItems() 已追加 ${mediaItems.size} 首，列表长度=${controller.mediaItemCount}"
                )
                promise.resolve(true)
            } catch (error: Throwable) {
                Log.e(TAG, "appendItems() 失败", error)
                promise.reject("E_APPEND_ITEMS_FAILED", error.message, error)
            }
        }
    }

    /** 把某一项替换成已解析直链的版本（JS 预解析后调用）。 */
    @ReactMethod
    fun replaceItem(index: Double, url: String, metadata: ReadableMap, expectedEpoch: Double, promise: Promise) {
        mainHandler.post {
            val controller = mediaController
            if (controller == null) {
                promise.resolve(false)
                return@post
            }
            try {
                val position = index.toInt()
                if (!foreground || expectedEpoch.toInt() != epoch || position !in entries.indices || position < 0 || position >= controller.mediaItemCount) {
                    promise.resolve(false)
                    return@post
                }
                if (controller.getMediaItemAt(position).mediaId != metadata.getString("mediaId")) {
                    promise.resolve(false)
                    return@post
                }
                installAddress(controller, position, entries[position], buildMediaItem(url, metadata), js = true) { installed ->
                    if (installed) refresh()
                    promise.resolve(installed)
                }
            } catch (error: Throwable) {
                Log.e(TAG, "replaceItem() 失败", error)
                promise.reject("E_REPLACE_ITEM_FAILED", error.message, error)
            }
        }
    }

    /** 按播放列表下标跳转（JS 已确保该下标已解析出直链）。 */
    @ReactMethod
    fun seekToIndex(index: Double, autoPlay: Boolean, promise: Promise) {
        mainHandler.post {
            withController(promise) { controller ->
                try {
                    controller.seekToDefaultPosition(index.toInt())
                    /*
                     * 只在调用方要求时开播。
                     *
                     * 之前这里**无条件** play()：用户用媒体卡片暂停后进入 App，
                     * JS 补解析/认领时调用 seekToIndex，就把它悄悄拨回播放了。
                     * 现在由 JS 传入「当前是否应该在播」，暂停状态不会被强行拉起。
                     */
                    if (autoPlay) {
                        controller.play()
                    }
                    promise.resolve(true)
                } catch (error: Throwable) {
                    promise.reject("E_SEEK_INDEX_FAILED", error.message, error)
                }
            }
        }
    }

    /**
     * 路线 A Phase 3：把「切到队列中某个已存在下标」（JS loadTrackAt 的队列未变分支）收进原生。
     *
     * - 条目有新鲜直链（或本地文件）→ 直接 seek + 按意图 play；
     * - 否则原生解析（priority，复用 resolveIntent 取消旧的当前曲解析）→ installAddress →
     *   seek → 按意图 play；
     * - 原生解析失败/风控/被取代 → 返回 ok=false，由 JS 继续走完整 JS 兜底链（priv_url、
     *   VIP 归因、必要时重建队列）。
     *
     * 返回 { ok, reason?, index }，不抛错。
     */
    @ReactMethod
    fun playIndex(index: Double, autoPlay: Boolean, retry: Boolean, promise: Promise) {
        mainHandler.post {
            withController(promise) { c ->
                val i = index.toInt()
                if (i !in 0 until c.mediaItemCount || i !in entries.indices) {
                    promise.resolve(playIndexResult(false, "bad-index", i)); return@withController
                }
                val e = entries[i]
                val scope = queueScope
                // 用户重试当前曲（如播放中途出错后点播放）：记下出错位置，装上地址后回到这里继续，
                // 不要 seekToDefaultPosition → 从头开始。
                val retryFrom = if (retry && i == c.currentMediaItemIndex) c.currentPosition.coerceAtLeast(0L) else 0L
                val pending = e.uri.isEmpty() || e.uri.startsWith("moekoe-pending://")
                val fresh = e.local || (!pending && !retry &&
                    android.os.SystemClock.elapsedRealtime() - e.preparedAt < 1_200_000L)
                if (fresh) {
                    try {
                        c.seekToDefaultPosition(i)
                        if (autoPlay) c.play()
                        promise.resolve(playIndexResult(true, null, i))
                    } catch (error: Throwable) {
                        promise.resolve(playIndexResult(false, "seek-failed", i))
                    }
                    return@withController
                }

                // 需要解析：新意图（新的 playIndex / resolveUrl priority）会让旧解析在检查点退出。
                val intent = resolveIntent.incrementAndGet()
                val quality = playerStoreQuality()
                val session = resolverSession
                Thread {
                    val outcome = NativeSongResolver.resolve(
                        hash = e.hash,
                        albumAudioId = e.albumAudioId,
                        quality = quality,
                        session = session,
                        shouldAbort = { intent != resolveIntent.get() || scope != queueScope },
                    )
                    mainHandler.post {
                        if (scope != queueScope || c !== mediaController) {
                            promise.resolve(playIndexResult(false, "stale", i)); return@post
                        }
                        if (outcome.riskBlocked) { promise.resolve(playIndexResult(false, "risk", i)); return@post }
                        if (outcome.aborted) { promise.resolve(playIndexResult(false, "aborted", i)); return@post }
                        val resolved = outcome.resolved
                        if (resolved == null) { promise.resolve(playIndexResult(false, "failed", i)); return@post }
                        val item = c.getMediaItemAt(i).buildUpon()
                            .setUri(resolved.uri)
                            .setCustomCacheKey(e.hash)
                            .build()
                        installAddress(c, i, e, item, js = false) { installed ->
                            if (!installed) {
                                promise.resolve(playIndexResult(false, "install-failed", i)); return@installAddress
                            }
                            try {
                                if (retryFrom > 0L) c.seekTo(i, retryFrom) else c.seekToDefaultPosition(i)
                                if (autoPlay) c.play()
                                promise.resolve(playIndexResult(true, null, i))
                            } catch (error: Throwable) {
                                promise.resolve(playIndexResult(false, "seek-failed", i))
                            }
                        }
                    }
                }.start()
            }
        }
    }

    /**
     * 同步播放模式到 ExoPlayer。
     * 有了原生播放列表后，曲目由 ExoPlayer 自己推进，所以循环/随机必须交给它：
     * - single（单曲循环）→ REPEAT_MODE_ONE
     * - sequence（列表循环）→ REPEAT_MODE_ALL
     * - shuffle（随机）→ REPEAT_MODE_ALL + shuffleModeEnabled
     */
    @ReactMethod
    fun setPlaybackMode(repeatMode: Double, shuffleEnabled: Boolean, mode: String, promise: Promise) {
        mainHandler.post {
            withController(promise) { controller ->
                try {
                    logicalMode = mode
                    // 与 JS 的 shuffleActive 语义对齐：sequence 退出随机；shuffle 表示随机顺序已生效；
                    // single 不改随机状态（单曲循环可叠在随机顺序上，与原 JS setMode 行为一致）。
                    if (mode == "sequence") shuffleActive = false
                    else if (mode == "shuffle") shuffleActive = true
                    controller.repeatMode = repeatMode.toInt().coerceIn(0, 2)
                    controller.shuffleModeEnabled = shuffleEnabled
                    Log.i(TAG, "setPlaybackMode repeat=$repeatMode shuffle=$shuffleEnabled mode=$mode")
                    promise.resolve(true)
                } catch (error: Throwable) {
                    promise.reject("E_SET_MODE_FAILED", error.message, error)
                }
            }
        }
    }

    // A real transport error gets one same-track retry across ownership changes.
    @ReactMethod
    fun claimRetry(stamp: Double, id: Double, index: Double, hash: String, promise: Promise) {
        mainHandler.post {
            val c = mediaController
            if (!foreground || stamp.toInt() != epoch || id.toInt() != failureId || c == null || c.playerError == null || !c.playWhenReady || c.currentMediaItemIndex != index.toInt() || c.currentMediaItem?.mediaId != hash || isPending(c) || c.playerError === placeholderError || claimedFailure == failureId) {
                promise.resolve(false)
            } else {
                claimedFailure = failureId
                val retry = takeRetry(hash)
                if (!retry) finishFailure(c)
                promise.resolve(retry)
            }
        }
    }

    @ReactMethod
    fun finishFailure(stamp: Double, id: Double, index: Double, hash: String, message: String, promise: Promise) {
        mainHandler.post {
            val c = mediaController
            if (foreground && stamp.toInt() == epoch && id.toInt() == failureId && c != null && c.playWhenReady && (c.playerError != null || isPending(c)) && c.currentMediaItemIndex == index.toInt() && c.currentMediaItem?.mediaId == hash) finishFailure(c, message)
            promise.resolve(true)
        }
    }

    @ReactMethod
    fun skip(step: Double, promise: Promise) {
        mainHandler.post {
            withController(promise) { player ->
                try {
                    if (step > 0) player.seekToNext() else player.seekToPrevious()
                    if (player.playbackState == Player.STATE_IDLE && player.mediaItemCount > 0) player.prepare()
                    promise.resolve(true)
                } catch (error: Throwable) { promise.reject("E_SKIP", error) }
            }
        }
    }

    @ReactMethod
    fun removeItem(index: Double, hash: String, promise: Promise) {
        mainHandler.post {
            withController(promise) { player ->
                try {
                    val i = index.toInt()
                    if (i in 0 until player.mediaItemCount && player.getMediaItemAt(i).mediaId == hash) {
                        invalidateWork()
                        entries.removeAt(i)
                        queueScope += 1
                        baseOrder.remove(hash)
                        player.removeMediaItem(i)
                        promise.resolve(true)
                    } else promise.resolve(false)
                } catch (error: Throwable) { promise.reject("E_REMOVE_ITEM", error) }
            }
        }
    }

    // 注意：下面这些方法必须用「块体」而不是表达式体 `= mainHandler.post { }`。
    // Handler.post 返回 Boolean，表达式体会让方法签名变成 `Boolean xxx(Promise)`，
    // 而 TurboModule interop 的规则是「返回非 void ⇒ 同步方法」，
    // 于是出现：Unable to parse @ReactMethod annotations ...
    // TurboModule system assumes returnType == void iff the method is synchronous。

    @ReactMethod
    fun pause(promise: Promise) {
        mainHandler.post {
            withController(promise) { it.pause(); promise.resolve(true) }
        }
    }

    @ReactMethod
    fun resume(promise: Promise) {
        mainHandler.post {
            withController(promise) { it.play(); promise.resolve(true) }
        }
    }

    @ReactMethod
    fun stop(promise: Promise) {
        mainHandler.post {
            withController(promise) {
                invalidateWork(); entries.clear()
                queueScope += 1
                baseOrder.clear(); shuffleActive = false; shuffleSeed = 0; queueComplete = true
                it.stop(); it.clearMediaItems(); promise.resolve(true)
            }
        }
    }

    @ReactMethod
    fun seekTo(positionMs: Double, promise: Promise) {
        mainHandler.post {
            withController(promise) { it.seekTo(positionMs.toLong()); promise.resolve(true) }
        }
    }

    /**
     * 倍速播放。
     *
     * 档位由 JS 侧定义（0.5×~2×，与桌面版一致），这里仍然再夹一次区间：
     * 传进来的值是 Double（可能来自持久化、降级逻辑甚至 NaN），
     * 而 0 会让音频变成静音、越界值会让 media3 直接抛 IllegalArgumentException。
     * 入口夹紧比在 JS 侧到处防御更省事，也保证「不管传什么，播出来的速度都合理」。
     */
    @ReactMethod
    fun setRate(rate: Double, promise: Promise) {
        mainHandler.post {
            withController(promise) { controller ->
                try {
                    val target =
                        if (rate.isNaN()) 1.0f else rate.toFloat().coerceIn(MIN_RATE, MAX_RATE)
                    controller.setPlaybackSpeed(target)
                    Log.i(TAG, "setRate $target")
                    promise.resolve(true)
                } catch (error: Throwable) {
                    Log.e(TAG, "setRate() 失败", error)
                    promise.reject("E_SET_RATE_FAILED", error.message, error)
                }
            }
        }
    }

    /**
     * 设置音量（0f~1f）。
     *
     * 存在的唯一理由是**睡眠定时的淡出**：到点直接 pause 会「啪」一下截断声音，
     * 先把音量分几步压到 0 再暂停听感自然得多。media3 的 volume 是瞬时值、没有渐变 API，
     * 所以渐变只能由 JS 侧一步步下发（见 features/player/sleep-timer.ts）。
     */
    @ReactMethod
    fun setVolume(volume: Double, promise: Promise) {
        mainHandler.post {
            withController(promise) { controller ->
                try {
                    val target =
                        if (volume.isNaN()) 1.0f else volume.toFloat().coerceIn(0.0f, 1.0f)
                    controller.setVolume(target)
                    promise.resolve(true)
                } catch (error: Throwable) {
                    Log.e(TAG, "setVolume() 失败", error)
                    promise.reject("E_SET_VOLUME_FAILED", error.message, error)
                }
            }
        }
    }

    /** 主动拉一次当前状态（JS 冷启对齐 / 进度轮询用）。 */
    @ReactMethod
    fun getState(promise: Promise) {
        mainHandler.post {
            val controller = mediaController
            if (controller == null) {
                promise.resolve(null)
                return@post
            }
            promise.resolve(snapshot(controller))
        }
    }

    /** RN 侧 NativeEventEmitter 的约定方法（Android 上无操作）。 */
    @ReactMethod
    fun addListener(eventName: String) {
        // no-op
    }

    @ReactMethod
    fun removeListeners(count: Double) {
        // no-op
    }

    override fun invalidate() {
        invalidated = true
        connectGeneration += 1
        mainHandler.removeCallbacks(waitTimeout)
        liveEpoch = -1
        resolverPool.shutdownNow()
        reactContext.removeLifecycleEventListener(this)
        if (sleepObserver.get() === this) sleepObserver.clear()
        /*
         * RN 0.86 新架构下 TurboModule.invalidate() 在后台线程调用，而 MediaController 的
         * removeListener()/release() 第一句就校验调用线程（verifyApplicationThread），
         * 在后台线程会直接抛 IllegalStateException —— 被 catch 吞掉后 release 永远不执行，
         * controller + listener 泄漏并一直挂在 MediaSession 上（每次 JS reload 累积一个）。
         * 所以必须切回主线程释放，且两步各自 try/catch（一步失败不挡另一步）。
         */
        val controller = mediaController
        mediaController = null
        mainHandler.post {
            try {
                controller?.removeListener(playerListener)
            } catch (error: Throwable) {
                Log.w(TAG, "移除播放监听失败", error)
            }
            try {
                controller?.release()
            } catch (error: Throwable) {
                Log.w(TAG, "释放 MediaController 失败", error)
            }
        }

        try {
            controllerFuture?.let { future ->
                mainHandler.post {
                    runCatching { MediaController.releaseFuture(future) }
                        .onFailure { Log.w(TAG, "释放 MediaController future 失败", it) }
                }
            }
        } catch (error: Throwable) {
            Log.w(TAG, "释放 MediaController future 失败", error)
        }
        controllerFuture = null
        super.invalidate()
    }

    companion object {
        const val NAME = "MoeKoePlayer"
        @Volatile internal var sleepObserver = java.lang.ref.WeakReference<PlayerModule>(null)
        const val EVENT_SLEEP_TIMER = "MoeKoePlayer:sleepTimer"
        const val EVENT_STATE = "MoeKoePlayer:state"
        const val EVENT_UI_COMMAND = "MoeKoePlayer:uiCommand"


        /**
         * JS 同步过来的登录态与目标音质，供**原生兜底解析**使用。
         *
         * JS 在后台可能被系统冻结、无法再传参，所以由 JS 在启动/登录/改音质时
         * 主动同步一份到这里；原生在「播放出错且 JS 没响应」时用它自己解析直链。
         */
        @Volatile
        var resolverSession: Map<String, String> = emptyMap()

        @Volatile
        var preferredQuality: String = "320"

        /**
         * 原生页（Compose 全屏页）直连：切音质时立刻同步「原生预取使用的目标音质」，
         * 不必等 JS 桥转发；JS 设置同步仍走 @ReactMethod setPreferredQuality。
         */
        internal fun setPreferredQualityDirect(quality: String) {
            preferredQuality = quality
        }

        /** 等待 MediaController 连接的最长时间 = 该值 × 50ms（当前 5 秒）。 */
        private const val CONNECT_TIMEOUT_TICKS = 100

        /** Keystore-wrapped resolver credentials; legacy plaintext is removed without reading. */
        private const val PREFS_NAME = "moekoe_player_prefs"
        private const val KEY_RESOLVER_SESSION_ENCRYPTED = "resolver_session_aes_gcm_v1"
        private const val KEY_RESOLVER_SESSION_LEGACY = "resolver_session"
        private const val RESOLVER_SESSION_KEY_ALIAS = "moekoe.resolver.session.aes_gcm.v1"
        private const val RESOLVER_SESSION_IV_BYTES = 12
        private val RESOLVER_SESSION_AAD = "com.moekoe.music/resolver-session/v1".toByteArray(Charsets.UTF_8)
        private val resolverSessionLock = Any()

        /**
         * 允许的倍速区间。与 JS 侧档位（0.5×~2×）同源，放宽到这里只是为了
         * 挡住 NaN/0 这类会让播放器失真或静音的非法值。
         */
        private const val MIN_RATE = 0.5f
        private const val MAX_RATE = 2.0f

        private const val TAG = "MoeKoePlayer"
    }
}
