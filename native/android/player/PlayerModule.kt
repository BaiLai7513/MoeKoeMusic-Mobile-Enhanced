package com.moekoe.music.player

import android.content.ComponentName
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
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
 * JS 只传「一首歌的直链 + 元数据」，队列/播放模式由 JS 侧维护，原生不做队列。
 * 状态经 `MoeKoePlayer:state` 事件回流，实现 MiniPlayer / 通知栏 / 锁屏读同一套状态。
 *
 * 线程：MediaController 只能在主线程访问，所有操作都 post 到 UI 线程。
 */
class PlayerModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext) {

    private val mainHandler = Handler(Looper.getMainLooper())

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var mediaController: MediaController? = null

    override fun getName(): String = NAME

    init {
        Log.i(TAG, "PlayerModule 已创建")
        // 进程重启后先把上次的解析凭证捞回来，避免后台第一次解析就因为"没有会话"失败
        restoreResolverSession()
        // 会话收到的「上/下一首」命令（来自通知栏/锁屏/耳机）转发给 JS，
        // 由 JS 解析下一首的播放地址后再下发播放。
        MusicPlayerService.commandListener = { command ->
            Log.i(TAG, "切歌命令转发到 JS: $command")
            emit(EVENT_COMMAND, command)
        }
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

    /** setPlaylist 下发时刻，用于测量「点击 → 真正出声」的耗时。 */
    private var lastPlayStartAt = 0L

    /**
     * 最近一次 JS→原生调用的时刻。
     *
     * 用来判断「JS 是否还活着」：错误兜底只在 JS 沉默 3 秒后才接管，
     * 避免和 JS 的重试逻辑同时动作（双端各自 replaceItem + seek，会互相打断）。
     */
    @Volatile
    private var lastJsActivityAt = 0L

    /** JS 最近是否活跃（3 秒内有任何调用）。 */
    private fun isJsAlive(): Boolean =
        System.currentTimeMillis() - lastJsActivityAt < 3000L

    /** 正在预取解析的曲目 hash，避免同一首重复发请求。 */
    private val prefetchingHashes = mutableSetOf<String>()

    /**
     * 当前曲目若还是占位地址，立刻原生解析并原地替换后重播。
     *
     * 后台随机切歌时，用户可能按得比预取还快：新曲目落到占位条目上，ExoPlayer 报错，
     * 以前要等 2.5 秒兜底才动作。现在一检测到「当前是占位」就马上解析。
     */
    private fun resolveCurrentIfPending(controller: MediaController?) {
        val active = controller ?: return
        val index = active.currentMediaItemIndex
        val item = runCatching { active.getMediaItemAt(index) }.getOrNull() ?: return
        if (item.localConfiguration?.uri?.scheme != PlayerController.PENDING_URI_SCHEME) {
            return
        }
        val hash = item.mediaId ?: return
        if (hash.isBlank() || !prefetchingHashes.add(hash)) {
            return
        }
        if (resolverSession.isEmpty()) {
            prefetchingHashes.remove(hash)
            return
        }
        val quality = playerStoreQuality()
        Thread {
            val resolved = NativeSongResolver.resolve(hash, null, quality, resolverSession)
            mainHandler.post {
                prefetchingHashes.remove(hash)
                if (resolved == null) {
                    Log.w(TAG, "当前曲目原生解析失败：$hash")
                    return@post
                }
                val target = runCatching { active.getMediaItemAt(index) }.getOrNull()
                if (target == null || target.mediaId != hash) {
                    return@post
                }
                if (target.localConfiguration?.uri?.scheme != PlayerController.PENDING_URI_SCHEME) {
                    return@post
                }
                runCatching {
                    active.replaceMediaItem(index, target.buildUpon().setUri(resolved.uri).build())
                    active.seekToDefaultPosition(index)
                    active.play()
                    Log.i(TAG, "当前曲目已补解析并重播 #${index + 1}")
                }
            }
        }.start()
    }

    /**
     * 预取「原生认定的下一首」：解析直链并替换占位条目。
     *
     * 只处理仍然是占位地址的条目；已经替换过的直接跳过。解析在后台线程做，
     * 结果回主线程写回。这样后台按下一首时不再需要等待解析。
     */
    private fun prefetchNextNative(controller: MediaController?) {
        val current = controller ?: return
        if (current.mediaItemCount <= 1) {
            return
        }

        val nextIndex = current.nextMediaItemIndex
        if (nextIndex < 0) {
            return
        }

        val item = runCatching { current.getMediaItemAt(nextIndex) }.getOrNull() ?: return
        val scheme = item.localConfiguration?.uri?.scheme
        if (scheme != PlayerController.PENDING_URI_SCHEME) {
            return
        }

        val hash = item.mediaId ?: return
        if (hash.isBlank() || !prefetchingHashes.add(hash)) {
            return
        }
        if (resolverSession.isEmpty()) {
            prefetchingHashes.remove(hash)
            return
        }

        val quality = playerStoreQuality()
        Thread {
            val resolved = NativeSongResolver.resolve(hash, null, quality, resolverSession)
            mainHandler.post {
                prefetchingHashes.remove(hash)
                val active = mediaController ?: return@post
                if (resolved == null) {
                    Log.w(TAG, "预取失败：$hash")
                    return@post
                }
                // 条目可能已经被 JS 替换或队列已变：只在仍是同一首且仍是占位时写回
                val target = runCatching { active.getMediaItemAt(nextIndex) }.getOrNull()
                if (target == null || target.mediaId != hash) {
                    return@post
                }
                if (target.localConfiguration?.uri?.scheme != PlayerController.PENDING_URI_SCHEME) {
                    return@post
                }
                val rebuilt = target.buildUpon().setUri(resolved.uri).build()
                runCatching {
                    active.replaceMediaItem(nextIndex, rebuilt)
                    Log.i(TAG, "已预取下一首直链 #${nextIndex + 1}")
                }
            }
        }.start()
    }

    /** 连续自动跳过的计数器：整队列都不可播时不能无限空转（参考常见实现的预算 3 首）。 */
    private var autoSkipCount = 0
    private var lastAutoSkipAt = 0L

    /**
     * 消耗一次跳过预算。
     *
     * @return true = 允许跳下一首；false = 预算耗尽，保持暂停并上报错误，等用户处理。
     */
    private fun consumeSkipBudget(controller: MediaController): Boolean {
        val now = System.currentTimeMillis()
        if (now - lastAutoSkipAt > SKIP_BUDGET_RESET_MS) {
            autoSkipCount = 0
        }
        lastAutoSkipAt = now
        autoSkipCount += 1
        if (autoSkipCount > MAX_CONSECUTIVE_AUTO_SKIPS) {
            Log.e(TAG, "连续跳过 $autoSkipCount 首仍然失败，停止自动跳过（保持暂停）")
            autoSkipCount = 0
            controller.pause()
            emitState("连续多首无法播放，已停止自动跳过")
            return false
        }
        Log.w(TAG, "自动跳过第 $autoSkipCount 首（预算 $MAX_CONSECUTIVE_AUTO_SKIPS）")
        return true
    }

    // ---------------------------------------------------------------- 状态回流

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            emitState()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (isPlaying && lastPlayStartAt > 0) {
                Log.i(
                    TAG,
                    "真正开始出声：距下发 ${System.currentTimeMillis() - lastPlayStartAt}ms"
                )
                lastPlayStartAt = 0
            }
            emitState()
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            emitState()
            /*
             * 原生预取下一首的直链。
             *
             * 后台切换之所以有 ~1 秒延迟，是因为「切过去之后才开始解析」。
             * 这里在当前曲目一就位就把**原生认定的下一首**（随机模式下也准确）
             * 解析好并替换掉占位地址 —— 等用户真按下下一首时，条目已经是可播状态，
             * 点击到出声几乎没有间隙。JS 冻结时同样有效。
             */
            mainHandler.post {
                /*
                 * 先把**当前**这首补解析（用户可能按得比预取还快，落到了占位条目上），
                 * 再预取下一首。两步都是后台线程，不阻塞播放。
                 */
                resolveCurrentIfPending(mediaController)
                /*
                 * 原生预取只在**JS 失活**时启用（后台被系统冻结）。
                 *
                 * JS 活着时由它按洗牌袋精确认预取，原生再按 nextMediaItemIndex
                 * （顺序）预取就会目标不一致 + 重复请求，所以此时跳过；
                 * JS 一冻结，原生顺序预取是唯一能保证「切过去有地址可播」的兜底。
                 */
                if (!isJsAlive()) {
                    prefetchNextNative(mediaController)
                }
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            /*
             * 原生侧兜底跳过：JS 在后台可能被系统冻结（或正忙），2.5 秒内没人处理这条错误，
             * 就由原生直接跳下一首并开播 —— 用户要求「播放失败内外都直接跳」。
             * 若 JS 已经处理（错误清除或下标已变），这里什么都不做，不会双跳。
             */
            val failedIndex = mediaController?.currentMediaItemIndex ?: -1
            val failedHash = mediaController?.currentMediaItem?.mediaId
            mainHandler.postDelayed({
                val controller = mediaController ?: return@postDelayed
                if (
                    controller.playerError == null ||
                    controller.currentMediaItemIndex != failedIndex
                ) {
                    return@postDelayed
                }

                /*
                 * 单责任原则：JS 活着（3 秒内有过调用）时，错误由 JS 处理 ——
                 * 它已经「重试当前曲目一次」，原生再插一手会变成两边同时
                 * replaceItem + seek，互相打断（表现为偶发跳歌/封面闪）。
                 */
                if (isJsAlive()) {
                    Log.i(TAG, "JS 活跃，错误交给 JS 处理，原生不接管")
                    return@postDelayed
                }

                // JS 没响应（后台被冻结）：先尝试**原生解析**这首歌的直链并原地重播，
                // 拿不到再跳下一首。这样后台切歌也能正常出声。
                if (!failedHash.isNullOrBlank() && resolverSession.isNotEmpty()) {
                    Thread {
                        val resolved = NativeSongResolver.resolve(
                            hash = failedHash,
                            albumAudioId = null,
                            quality = playerStoreQuality(),
                            session = resolverSession,
                        )
                        mainHandler.post {
                            val current = mediaController ?: return@post
                            if (resolved == null) {
                                Log.w(TAG, "原生解析失败，跳过本首")
                                if (current.mediaItemCount > 1) {
                                    if (consumeSkipBudget(current)) {
                                        current.seekToNextMediaItem()
                                        current.play()
                                    }
                                }
                                return@post
                            }
                            val item = current.currentMediaItem ?: return@post
                            val rebuilt = item.buildUpon()
                                .setUri(resolved.uri)
                                .build()
                            Log.w(TAG, "原生解析成功，原地重播: ${resolved.quality}")
                            current.replaceMediaItem(current.currentMediaItemIndex, rebuilt)
                            current.seekToDefaultPosition(current.currentMediaItemIndex)
                            current.play()
                        }
                    }.start()
                    return@postDelayed
                }

                if (controller.mediaItemCount > 1) {
                    Log.w(TAG, "错误无人处理（JS 可能被冻结），原生跳过本首")
                    if (consumeSkipBudget(controller)) {
                        controller.seekToNextMediaItem()
                        controller.play()
                    }
                }
                /*
                 * 800ms 足够 JS 处理（JS 只要活着，处理一条错误事件是毫秒级）；
                 * 之前等 2.5 秒是为了给 JS「重解析」留时间，但 JS 在后台就是冻着的，
                 * 这 2.5 秒纯属白等 —— 用户听到的就是「后台切歌卡两秒」。
                 */
            }, 800)
            // 记录失败的地址与主机名：ERROR_CODE_IO_NETWORK_CONNECTION_FAILED 时
            // 必须知道是哪个 host 连不上（CDN 域名/IP、协议），否则无从判断是网络、
            // 过期还是服务端拒绝。
            val uri = mediaController?.currentMediaItem?.localConfiguration?.uri
            Log.e(
                TAG,
                "播放出错: ${error.errorCodeName} ${error.message} " +
                    "scheme=${uri?.scheme} host=${uri?.host} path=${uri?.path}"
            )
            emitState(error.message ?: error.errorCodeName)
        }
        // 刻意不监听 onEvents：播放中会被高频触发，每次 emit 都过一次 RN 桥。
        // 播放进度由 JS 侧按需轮询 getState()（且仅在播放中轮询）。
    }

    private fun emitState(error: String? = null) {
        val controller = mediaController ?: return
        val payload = Arguments.createMap().apply {
            putBoolean("playing", controller.isPlaying)
            putBoolean(
                "buffering",
                controller.playbackState == Player.STATE_BUFFERING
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
            putString("error", error)
        }
        emit(EVENT_STATE, payload)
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
                promise?.reject("E_CONTROLLER_TIMEOUT", "连接播放服务超时")
                return
            }
            mainHandler.postDelayed({ withController(promise, retriesLeft - 1, block) }, 50L)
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
            return
        }
        controllerFuture = future

        future.addListener(
            {
                try {
                    val controller = future.get()
                    mediaController = controller
                    controller.addListener(playerListener)
                    Log.i(TAG, "MediaController 已连接")
                    emitState()
                    block(controller)
                } catch (error: Throwable) {
                    Log.e(TAG, "MediaController 连接失败", error)
                    controllerFuture = null
                    promise?.reject("E_CONTROLLER_FAILED", error.message, error)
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
    /** JS 同步登录态（token/userid/mid/dfid…），供原生兜底解析使用。 */
    @ReactMethod
    fun setResolverSession(session: com.facebook.react.bridge.ReadableMap, promise: Promise) {
        val map = mutableMapOf<String, String>()
        val iterator = session.keySetIterator()
        while (iterator.hasNextKey()) {
            val key = iterator.nextKey()
            if (session.hasKey(key)) {
                map[key] = session.getString(key) ?: ""
            }
        }
        Companion.resolverSession = map
        /*
         * 落盘持久化：进程被系统回收后重启，原生依旧能拿到凭证去解析，
         * 不必等 JS 重新启动并把会话再同步一次（这也是后台解析失败的常见原因之一）。
         */
        try {
            val prefs = reactApplicationContext.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_RESOLVER_SESSION, org.json.JSONObject(map as Map<String, String>).toString()).apply()
        } catch (error: Throwable) {
            Log.w(TAG, "保存原生解析会话失败: ${error.message}")
        }
        Log.i(TAG, "原生解析会话已同步并落盘：${map.keys.sorted()}")
        promise.resolve(true)
    }

    /** 从 SharedPreferences 恢复上次同步的会话（进程重启后使用）。 */
    private fun restoreResolverSession() {
        if (Companion.resolverSession.isNotEmpty()) {
            return
        }
        try {
            val prefs = reactApplicationContext.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_RESOLVER_SESSION, null) ?: return
            val json = org.json.JSONObject(raw)
            val map = mutableMapOf<String, String>()
            json.keys().forEach { key -> map[key] = json.optString(key, "") }
            if (map.isNotEmpty()) {
                Companion.resolverSession = map
                Log.i(TAG, "已从磁盘恢复原生解析会话：${map.keys.sorted()}")
            }
        } catch (error: Throwable) {
            Log.w(TAG, "恢复原生解析会话失败: ${error.message}")
        }
    }

    /** JS 同步目标音质（设置变更时调用）。 */
    @ReactMethod
    fun setPreferredQuality(quality: String, promise: Promise) {
        Companion.preferredQuality = quality
        promise.resolve(true)
    }

    /**
     * 原生解析直链（与 JS 侧 `/v6/priv_url` 等价）。
     * 返回 { uri, quality, extName, durationMs } 或 null。
     */
    @ReactMethod
    fun resolveUrl(
        hash: String,
        albumAudioId: String?,
        quality: String,
        promise: Promise,
    ) {
        Thread {
            val result = NativeSongResolver.resolve(
                hash = hash,
                albumAudioId = albumAudioId,
                quality = quality,
                session = Companion.resolverSession,
            )
            mainHandler.post {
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

    @ReactMethod
    fun setPlaylist(items: ReadableArray, startIndex: Double, promise: Promise) {
        lastJsActivityAt = System.currentTimeMillis()
        Log.i(TAG, "setPlaylist() 收到 ${items.size()} 首，startIndex=$startIndex")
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
                    controller.setMediaItems(mediaItems, start, 0L)
                    controller.prepare()
                    controller.play()
                    // 记录下发时刻，用于测量「点击 → 真正出声」耗时（诊断首播慢）
                    lastPlayStartAt = System.currentTimeMillis()
                    Log.i(TAG, "setPlaylist() 已下发：${mediaItems.size} 首，从 $start 开始")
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
    fun appendItems(items: ReadableArray, promise: Promise) {
        lastJsActivityAt = System.currentTimeMillis()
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
                controller.addMediaItems(mediaItems)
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
    fun replaceItem(index: Double, url: String, metadata: ReadableMap, promise: Promise) {
        lastJsActivityAt = System.currentTimeMillis()
        mainHandler.post {
            val controller = mediaController
            if (controller == null) {
                promise.resolve(false)
                return@post
            }
            try {
                val position = index.toInt()
                if (position < 0 || position >= controller.mediaItemCount) {
                    promise.resolve(false)
                    return@post
                }
                controller.replaceMediaItem(position, buildMediaItem(url, metadata))
                Log.i(TAG, "replaceItem($position) 已更新直链")
                promise.resolve(true)
            } catch (error: Throwable) {
                Log.e(TAG, "replaceItem() 失败", error)
                promise.reject("E_REPLACE_ITEM_FAILED", error.message, error)
            }
        }
    }

    /** 按播放列表下标跳转（JS 已确保该下标已解析出直链）。 */
    @ReactMethod
    fun seekToIndex(index: Double, autoPlay: Boolean, promise: Promise) {
        lastJsActivityAt = System.currentTimeMillis()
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
     * 同步播放模式到 ExoPlayer。
     * 有了原生播放列表后，曲目由 ExoPlayer 自己推进，所以循环/随机必须交给它：
     * - single（单曲循环）→ REPEAT_MODE_ONE
     * - sequence（列表循环）→ REPEAT_MODE_ALL
     * - shuffle（随机）→ REPEAT_MODE_ALL + shuffleModeEnabled
     */
    @ReactMethod
    fun setPlaybackMode(repeatMode: Double, shuffleEnabled: Boolean, promise: Promise) {
        mainHandler.post {
            withController(promise) { controller ->
                try {
                    controller.repeatMode = repeatMode.toInt().coerceIn(0, 2)
                    controller.shuffleModeEnabled = shuffleEnabled
                    Log.i(TAG, "setPlaybackMode repeat=$repeatMode shuffle=$shuffleEnabled")
                    promise.resolve(true)
                } catch (error: Throwable) {
                    promise.reject("E_SET_MODE_FAILED", error.message, error)
                }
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
            withController(promise) { it.stop(); it.clearMediaItems(); promise.resolve(true) }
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
            promise.resolve(Arguments.createMap().apply {
                putBoolean("playing", controller.isPlaying)
                putBoolean("buffering", controller.playbackState == Player.STATE_BUFFERING)
                putDouble("positionMs", controller.currentPosition.coerceAtLeast(0L).toDouble())
                val duration = controller.duration
                putDouble("durationMs", if (duration > 0) duration.toDouble() else 0.0)
                putString("mediaId", controller.currentMediaItem?.mediaId)
                putInt("index", controller.currentMediaItemIndex)
                putInt("nextIndex", controller.nextMediaItemIndex)
                putInt("previousIndex", controller.previousMediaItemIndex)
                putString("error", null)
            })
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
        MusicPlayerService.commandListener = null

        // 全部包 try/catch：invalidate 可能在任意时刻被调用，
        // 半个连接状态或已释放的 controller 都不该让进程崩掉。
        try {
            mediaController?.removeListener(playerListener)
            mediaController?.release()
        } catch (error: Throwable) {
            Log.w(TAG, "释放 MediaController 失败", error)
        }
        mediaController = null

        try {
            controllerFuture?.let { future ->
                if (!future.isDone) {
                    MediaController.releaseFuture(future)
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
        const val EVENT_STATE = "MoeKoePlayer:state"

        /** 来自通知栏/锁屏/耳机的切歌命令，值为 "next" 或 "previous"。 */
        const val EVENT_COMMAND = "MoeKoePlayer:command"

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

        /** 等待 MediaController 连接的最长时间 = 该值 × 50ms（当前 5 秒）。 */
        private const val CONNECT_TIMEOUT_TICKS = 100

        /** 连续自动跳过的上限：超过就停下并上报，避免整队列不可播时无限空转。 */
        private const val MAX_CONSECUTIVE_AUTO_SKIPS = 3
        /** 距上次自动跳过超过这个时间就重置预算（30 秒正常播放 ≈ 已经恢复）。 */
        private const val SKIP_BUDGET_RESET_MS = 30_000L

        /** 原生解析会话的持久化位置（进程重启后仍可用）。 */
        private const val PREFS_NAME = "moekoe_player_prefs"
        private const val KEY_RESOLVER_SESSION = "resolver_session"

        /**
         * 允许的倍速区间。与 JS 侧档位（0.5×~2×）同源，放宽到这里只是为了
         * 挡住 NaN/0 这类会让播放器失真或静音的非法值。
         */
        private const val MIN_RATE = 0.5f
        private const val MAX_RATE = 2.0f

        private const val TAG = "MoeKoePlayer"
    }
}
