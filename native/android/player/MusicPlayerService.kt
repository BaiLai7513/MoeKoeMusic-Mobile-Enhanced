package com.moekoe.music.player

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaLibraryInfo
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * 后台播放服务。
 *
 * 用 media3 的 [MediaSessionService] 而不是自己写 Service，能白拿这些能力：
 * - 前台服务 + 媒体通知（Android 13+ 的 POST_NOTIFICATIONS、14+ 的 FGS 类型都自动合规）
 * - 锁屏 / 通知栏 / 蓝牙 / 车机的播放控制
 * - **播放进度自动同步给系统**（锁屏与通知栏的进度条无需自己写代码）
 * - Android 14+ 的前台服务生命周期托管
 *
 * 通知渠道由 media3 的 DefaultMediaNotificationProvider 创建，其 importance 为 LOW
 * （无提示音、不震动）—— 符合 `问题.TXT` P0 第 4 点「媒体通知不该响/抖」的结论。
 * 实测通知旗标为 `ONLY_ALERT_ONCE|NO_CLEAR|FOREGROUND_SERVICE`。
 *
 * Media3 handles transport directly; never forward relative commands to JS.
 * 音频焦点由 [PlayerController] 里 ExoPlayer 的 setAudioAttributes(handleAudioFocus = true)
 * 处理，本类不重复实现。
 */
class MusicPlayerService : MediaSessionService() {

    private var controller: PlayerController? = null
    private var mediaSession: MediaSession? = null
    private var sleepTimer: NativeSleepTimer? = null
    private var itemRevision = 0L

    private val sleepHost by lazy {
        object : NativeSleepTimer.Host {
            override fun nowMs() = SystemClock.elapsedRealtime()
            override fun playback(): NativeSleepTimer.Playback {
                val p = controller?.player ?: return NativeSleepTimer.Playback(itemRevision, false, 0, 0, 1f)
                return NativeSleepTimer.Playback(itemRevision, p.isPlaying, p.currentPosition.coerceAtLeast(0),
                    p.duration.takeIf { it > 0 && it != androidx.media3.common.C.TIME_UNSET } ?: 0,
                    p.playbackParameters.speed)
            }
            override fun setVolume(value: Float) { controller?.player?.volume = value }
            override fun pause() { controller?.player?.pause() }
            override fun schedule(delayMs: Long, callback: () -> Unit): () -> Unit {
                val runnable = Runnable(callback)
                sleepHandler.postDelayed(runnable, delayMs)
                return { sleepHandler.removeCallbacks(runnable) }
            }
            override fun publish(state: NativeSleepTimer.State, completed: Boolean) {
                PlayerModule.sleepObserver.get()?.publishSleepTimerState(state, completed)
            }
        }
    }
    private val sleepHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val sessionCallback = object : MediaSession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
        ): MediaSession.ConnectionResult {
            // 显式声明上/下一首可用，否则系统控件不会渲染这两个按钮
            val playerCommands = MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS
                .buildUpon()
                .add(Player.COMMAND_SEEK_TO_NEXT)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS)
                .add(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM)
                .add(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)
                // 倍速与音量（睡眠定时淡出）也显式声明一遍：
                // 会话会把「自己声明的命令」与「Player 真正支持的」取交集，
                // 少声明一条，MediaController 侧对应调用就会被静默拒绝 ——
                // 表现是「JS 里调了 setRate，一点反应都没有，也不报错」。
                .add(Player.COMMAND_SET_SPEED_AND_PITCH)
                .add(Player.COMMAND_SET_VOLUME)
                .build()

            val sessionCommands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
            if (controller.uid == Process.myUid()) {
                sessionCommands.add(INSTALL_PENDING_ADDRESS)
                sessionCommands.add(SLEEP_TIMER)
                sessionCommands.add(REORDER_ITEMS)
            }
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailablePlayerCommands(playerCommands)
                .setAvailableSessionCommands(sessionCommands.build())
                .build()
        }

        @Suppress("DEPRECATION") // Observes incoming controls without intercepting or translating them.
        override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int {
            when (playerCommand) {
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION, Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM, Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD,
                Player.COMMAND_SET_MEDIA_ITEM, Player.COMMAND_CHANGE_MEDIA_ITEMS -> {
                    val source = when {
                        session.isMediaNotificationController(controller) -> "notification"
                        controller.uid == Process.myUid() -> "app"
                        else -> "external"
                    }
                    trace("command", "source=$source command=$playerCommand index=${session.player.currentMediaItemIndex}")
                }
            }
            return SessionResult.RESULT_SUCCESS
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (controller.uid != Process.myUid()) {
                return super.onCustomCommand(session, controller, customCommand, args)
            }
            if (customCommand == SLEEP_TIMER) {
                val timer = sleepTimer ?: return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE))
                when (args.getString(SLEEP_ACTION)) {
                    SLEEP_DURATION -> if (!timer.startDuration(args.getDouble(SLEEP_MINUTES, Double.NaN)))
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                    SLEEP_TRACK -> timer.startTrack()
                    SLEEP_CANCEL -> if (!timer.cancel()) return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE))
                    SLEEP_REFRESH -> sleepHost.publish(timer.state, false)
                    else -> return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                }
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
            }
            if (customCommand == REORDER_ITEMS) {
                val ids = args.getStringArrayList(REORDER_IDS)?.toList()
                    ?: return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                val expectedCurrentId = args.getString(REORDER_CURRENT_ID)
                    ?: return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                val expectedEpoch = args.getInt(REORDER_EPOCH, -1)
                val requestedMode = args.getString(REORDER_MODE)
                val targetRepeatMode = when (requestedMode) {
                    REORDER_MODE_SHUFFLE, REORDER_MODE_SEQUENCE -> Player.REPEAT_MODE_ALL
                    REORDER_MODE_SINGLE -> Player.REPEAT_MODE_ONE
                    else -> return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                }
                val player = session.player
                val count = player.mediaItemCount
                val existingIds = (0 until count).map { player.getMediaItemAt(it).mediaId }
                if (ids.size != count || ids.any { it.isNullOrEmpty() } || ids.distinct().size != count || ids.toSet() != existingIds.toSet()) {
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                }
                val currentId = player.currentMediaItem?.mediaId
                    ?: return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE))
                val module = PlayerModule.sleepObserver.get()
                    ?: return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE))
                if (currentId != expectedCurrentId || expectedEpoch < 0 || expectedEpoch != module.currentQueueEpoch()) {
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE))
                }
                val currentPosition = player.currentPosition
                val currentSpeed = player.playbackParameters.speed.coerceAtLeast(0f)
                val playWhenReady = player.playWhenReady
                val oldRepeatMode = player.repeatMode
                val oldShuffleModeEnabled = player.shuffleModeEnabled
                val startedAt = SystemClock.elapsedRealtime()
                val plan = PlaylistReorderPlan.create(existingIds, ids, expectedCurrentId, currentId, expectedEpoch, expectedEpoch)
                    as? PlaylistReorderPlan.Result.Valid
                    ?: return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
                fun matchesTimelineAndPlayback(order: List<String>): Boolean {
                    val elapsed = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0)
                    val driftBudgetMs = (elapsed * currentSpeed).toLong() + 100L
                    return (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId } == order &&
                        player.currentMediaItem?.mediaId == currentId &&
                        kotlin.math.abs(player.currentPosition - currentPosition) <= driftBudgetMs &&
                        player.playWhenReady == playWhenReady
                }
                fun moveToOrder(targetOrder: List<String>) {
                    for (target in targetOrder.indices) {
                        val from = (target until player.mediaItemCount).firstOrNull {
                            player.getMediaItemAt(it).mediaId == targetOrder[target]
                        } ?: error("reorder target id disappeared")
                        if (from != target) player.moveMediaItem(from, target)
                    }
                }
                fun restoreMode() {
                    player.shuffleModeEnabled = oldShuffleModeEnabled
                    player.repeatMode = oldRepeatMode
                }
                // 大歌单重排时每次 moveMediaItem 都会触发 timeline/repeat/shuffle 回调；
                // 用事务把这一串回调合并成结束后的唯一一次 refresh + emitState。
                module.beginReorderTransaction()
                try {
                    // Apply order and mode in the same service command. Fixed queue shuffle uses
                    // the already-shuffled mediaId order and must disable ExoPlayer's own shuffle.
                    plan.moves.forEach { move -> player.moveMediaItem(move.from, move.to) }
                    player.shuffleModeEnabled = false
                    player.repeatMode = targetRepeatMode
                    val preserved = matchesTimelineAndPlayback(ids) && !player.shuffleModeEnabled && player.repeatMode == targetRepeatMode
                    val mappingUpdated = preserved && module.reorderEntriesAfterService(ids, expectedEpoch)
                    if (!mappingUpdated) {
                        moveToOrder(existingIds)
                        restoreMode()
                        val rolledBack = matchesTimelineAndPlayback(existingIds) && player.repeatMode == oldRepeatMode && player.shuffleModeEnabled == oldShuffleModeEnabled
                        trace("reorder_rejected", "epoch=$expectedEpoch count=$count rollback=$rolledBack")
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE))
                    }
                    trace("reorder", "count=$count current=${player.currentMediaItemIndex} epoch=$expectedEpoch")
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                } catch (error: Throwable) {
                    runCatching {
                        moveToOrder(existingIds)
                        restoreMode()
                    }
                    val rolledBack = matchesTimelineAndPlayback(existingIds) &&
                        player.repeatMode == oldRepeatMode && player.shuffleModeEnabled == oldShuffleModeEnabled
                    Log.e(TAG, "mediaId reorder transaction failed; rollback=$rolledBack", error)
                    return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_UNKNOWN))
                } finally {
                    module.endReorderTransaction()
                }
            }
            if (customCommand != INSTALL_PENDING_ADDRESS) return super.onCustomCommand(session, controller, customCommand, args)
            val index = args.getInt(ADDRESS_INDEX, -1)
            @Suppress("DEPRECATION")
            val item = args.getBundle(ADDRESS_ITEM)?.let { MediaItem.fromBundle(it, MediaLibraryInfo.INTERFACE_VERSION) }
            val player = session.player
            if (item?.localConfiguration == null || item.localConfiguration?.uri?.scheme == PlayerController.PENDING_URI_SCHEME ||
                index !in 0 until player.mediaItemCount) {
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_BAD_VALUE))
            }
            val previous = player.getMediaItemAt(index)
            if (previous.mediaId != item.mediaId || previous.localConfiguration?.uri?.scheme != PlayerController.PENDING_URI_SCHEME) {
                return Futures.immediateFuture(SessionResult(SessionResult.RESULT_ERROR_INVALID_STATE))
            }
            trace("install_address", "source=${if (args.getBoolean(ADDRESS_JS)) "js" else "native"} target=$index current=${player.currentMediaItemIndex}")
            // Call the real player: MediaController.replaceMediaItem would optimistically
            // mask this as add/remove even when the ExoPlayer source updates in place.
            player.replaceMediaItem(index, item)
            if (index == player.currentMediaItemIndex && player.playbackState == Player.STATE_IDLE) player.prepare()
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    private val playbackTrace = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            itemRevision++
            sleepTimer?.onItemChanged()
            val index = controller?.player?.currentMediaItemIndex ?: -1
            trace("transition", "index=$index reason=$reason")
        }
        override fun onIsPlayingChanged(isPlaying: Boolean) { sleepTimer?.refreshTrack() }
        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
            sleepTimer?.refreshTrack()
        }
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            sleepTimer?.refreshTrack()
            trace("discontinuity", "from=${oldPosition.mediaItemIndex} to=${newPosition.mediaItemIndex} reason=$reason" +
                " window_changed=${oldPosition.windowUid != newPosition.windowUid} period_changed=${oldPosition.periodUid != newPosition.periodUid}")
        }
    }

    private fun trace(event: String, fields: String) {
        Log.i("MoeKoeTransport", "event=$event ms=${SystemClock.elapsedRealtime()} $fields")
    }

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "onCreate: 创建 ExoPlayer + MediaSession")

        val playerController = PlayerController(this)
        /*
         * 会话侧包一层 ForwardingPlayer：把「上一首」改成「永远切到上一首」。
         *
         * Media3 默认的 Player.seekToPrevious() 在本曲已播放超过 maxSeekToPreviousPosition
         * （ExoPlayer 默认 3 秒）时会先 seekTo(0) 回到本曲开头，再按一次才切上一首 ——
         * 媒体卡片 / 锁屏 / 耳机和全屏页都走这条路径，用户看到的就是「上一首要按两次」。
         *
         * 会话内部（MediaSessionStub / 通知 / MediaController）所有 seekToPrevious 命令
         * 最终都调用会话播放器的 seekToPrevious()，所以这里覆盖一次即可覆盖媒体卡片、
         * 锁屏、耳机、Compose 全屏页与 JS 桥的 skip(-1)。
         *
         * 目标索引用 previousMediaItemIndex：单曲循环按 OFF 导航（仍可换歌）、
         * 列表循环在首曲回绕到末曲；没有上一首（顺序/单曲的首曲）就回到本曲开头。
         */
        val sessionPlayer = object : ForwardingPlayer(playerController.player) {
            override fun seekToPrevious() {
                val target = previousMediaItemIndex
                if (target != C.INDEX_UNSET && target != currentMediaItemIndex) {
                    seekTo(target, 0L)
                } else {
                    seekTo(0L)
                }
            }

            override fun seekToPreviousMediaItem() {
                seekToPrevious()
            }
        }
        val session = MediaSession.Builder(this, sessionPlayer)
            .setSessionActivity(openAppPendingIntent())
            .setCallback(sessionCallback)
            .build()

        controller = playerController
        sleepTimer = NativeSleepTimer(sleepHost)
        playerController.player.addListener(playbackTrace)
        mediaSession = session
        Log.i(TAG, "onCreate: 就绪")
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession


    /**
     * 用户把任务从最近任务划掉时触发。
     * 正在播放就让 media3 继续托管（通知还在，服务不会被杀）；
     * 已暂停/停止则直接收摊，避免留一个空服务常驻。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = controller?.player
        if (player == null || !player.isPlaying) {
            Log.i(TAG, "onTaskRemoved: 未在播放，停止服务")
            stopSelf()
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy: 释放 MediaSession 与 ExoPlayer")
        sleepTimer?.release()
        sleepTimer = null
        mediaSession?.release()
        mediaSession = null
        controller?.player?.removeListener(playbackTrace)
        controller?.release()
        controller = null
        super.onDestroy()
    }

    /**
     * 点通知回到 App 主界面。
     * `getLaunchIntentForPackage` 理论上可能返回 null，这里给一个兜底 Intent，
     * 保证 MediaSession.Builder.setSessionActivity() 拿到的是非空 PendingIntent。
     */
    private fun openAppPendingIntent(): PendingIntent {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
                setPackage(packageName)
            }
        launchIntent.flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        return PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        private const val TAG = "MoeKoePlayerSvc"
        internal val INSTALL_PENDING_ADDRESS = SessionCommand("com.moekoe.music.INSTALL_PENDING_ADDRESS", Bundle.EMPTY)
        internal val SLEEP_TIMER = SessionCommand("com.moekoe.music.SLEEP_TIMER", Bundle.EMPTY)
        internal val REORDER_ITEMS = SessionCommand("com.moekoe.music.REORDER_ITEMS", Bundle.EMPTY)
        internal const val REORDER_IDS = "mediaIds"
        internal const val REORDER_CURRENT_ID = "currentMediaId"
        internal const val REORDER_EPOCH = "epoch"
        internal const val REORDER_MODE = "mode"
        private const val REORDER_MODE_SHUFFLE = "shuffle"
        private const val REORDER_MODE_SEQUENCE = "sequence"
        private const val REORDER_MODE_SINGLE = "single"
        internal const val SLEEP_ACTION = "action"
        internal const val SLEEP_MINUTES = "minutes"
        internal const val SLEEP_DURATION = "duration"
        internal const val SLEEP_TRACK = "track"
        internal const val SLEEP_CANCEL = "cancel"
        internal const val SLEEP_REFRESH = "refresh"
        internal const val ADDRESS_INDEX = "index"
        internal const val ADDRESS_ITEM = "item"
        internal const val ADDRESS_JS = "js"
    }
}
