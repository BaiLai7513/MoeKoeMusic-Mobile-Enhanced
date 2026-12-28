package com.moekoe.music.player

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.File
import androidx.media3.common.MediaItem
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.CompositeMediaSource
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TimelineWithUpdatedMediaItem
import androidx.media3.exoplayer.upstream.Allocator

// Media3 exposes the waiting slot through MaskingMediaSource. Do not give that
// mask a timeline/period to read until the address has actually resolved.
internal class PendingGateFactory(private val real: MediaSource.Factory) : MediaSource.Factory by real {
    override fun createMediaSource(mediaItem: MediaItem): MediaSource =
        if (mediaItem.isWaitingForAddress()) WaitingSource(mediaItem, ::createRealSource) else createRealSource(mediaItem)

    // DefaultMediaSourceFactory lazily initializes its delegate cache. The
    // waiting slot attaches from the playback thread; ordinary items are created on main.
    private fun createRealSource(item: MediaItem): MediaSource = synchronized(real) { real.createMediaSource(item) }
}

private fun MediaItem.isWaitingForAddress() = localConfiguration?.uri?.scheme == PlayerController.PENDING_URI_SCHEME

private class WaitingSource(
    @Volatile private var item: MediaItem,
    private val createRealSource: (MediaItem) -> MediaSource,
) : CompositeMediaSource<Unit>() {
    private var prepared = false
    private var child: MediaSource? = null

    override fun getMediaItem() = item

    // Called on the application thread. Media3 uses this to keep the existing
    // source holder (shuffle slot + window/period UID), not add then remove it.
    override fun canUpdateMediaItem(mediaItem: MediaItem): Boolean {
        val previous = item
        return previous.isWaitingForAddress() && previous.mediaId == mediaItem.mediaId &&
            mediaItem.localConfiguration != null && !mediaItem.isWaitingForAddress()
    }

    // Called on the playback thread. If this slot is not prepared yet, store
    // the real item and let normal lazy preparation attach its child later.
    override fun updateMediaItem(mediaItem: MediaItem) {
        if (!canUpdateMediaItem(mediaItem)) return
        item = mediaItem
        if (prepared) attachResolvedChild()
    }

    override fun prepareSourceInternal(mediaTransferListener: TransferListener?) {
        super.prepareSourceInternal(mediaTransferListener)
        prepared = true
        attachResolvedChild()
    }

    private fun attachResolvedChild() {
        val resolved = item
        if (child != null || resolved.isWaitingForAddress()) return
        val source = createRealSource(resolved)
        child = source // preparation may publish the timeline synchronously
        prepareChildSource(Unit, source)
    }

    override fun onChildSourceInfoRefreshed(id: Unit, source: MediaSource, timeline: androidx.media3.common.Timeline) =
        refreshSourceInfo(TimelineWithUpdatedMediaItem.create(timeline, item))

    // The outer MaskingMediaSource creates its deferred period when the real
    // child publishes its first timeline, preserving the original mask UID.
    override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
        checkNotNull(child).createPeriod(id, allocator, startPositionUs)

    override fun releasePeriod(mediaPeriod: MediaPeriod) = checkNotNull(child).releasePeriod(mediaPeriod)

    override fun releaseSourceInternal() {
        super.releaseSourceInternal()
        prepared = false
        child = null
    }
}

/**
 * ExoPlayer 的构造与持有。
 *
 * ## 职责边界（重要）
 *
 * 这里**只负责把 ExoPlayer 按正确姿势建出来**，不对外暴露播放控制 API。
 * 对外的控制与状态回流全部由 [PlayerModule] 通过 media3 的 `MediaController` 完成 ——
 * 那套机制是 media3 官方推荐的桥接方式，能一并托管前台服务与媒体通知。
 *
 * 之所以不再在这里维护一套 `play/pause/snapshot/listener`：早期的实现是
 * 「Module 直接操作全局 ExoPlayer 实例」，改用 MediaController 后那套 API 就全部失去调用方了。
 * 现在本类只暴露 [player]（交给 MediaSession）与 [release]。
 *
 * ## 设计要点
 *
 * - 在线播放的 URL 是 /song/url 返回的普通 HTTP 直链，不是 KGM 加密流，
 *   因此只需要 DefaultHttpDataSource，不需要自定义解密 DataSource。
 * - 音频焦点交给 ExoPlayer 自己处理（`setAudioAttributes(..., handleAudioFocus = true)`），
 *   电话/其他播放器/导航的避让行为不用手写 AudioFocusManager。
 * - 拔耳机（ACTION_AUDIO_BECOMING_NOISY）由 setHandleAudioBecomingNoisy 处理。
 */
class PlayerController(context: Context) {

    private val appContext = context.applicationContext

    private val httpDataSourceFactory = DefaultHttpDataSource.Factory()
        .setUserAgent(USER_AGENT)
        .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
        .setReadTimeoutMs(READ_TIMEOUT_MS)
        .setAllowCrossProtocolRedirects(true)

    /**
     * 播放缓存数据源：**读缓存优先**，未命中或缓存数据不完整时再回落到网络。
     *
     * 效果就是需求里的「播过的歌自动落盘，之后无论在线离线都优先走本地缓存」：
     * 省流量、起播更快，断网时听过的歌还能重放。
     */
    private val cacheDataSourceFactory: CacheDataSource.Factory
        get() = CacheDataSource.Factory()
            .setCache(playbackCache(appContext))
            .setUpstreamDataSourceFactory(httpDataSourceFactory)
            // 缓存层自身出错（例如缓存被系统清理）时直接走网络，不要因此让播放失败
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            /*
             * 关键：**不能用默认的「以 URI 为键」**。
             *
             * 酷狗直链里带时间戳（形如 /202610101256/…），每次解析出来的 URL 都不同，
             * 用 URI 当键会永远 miss —— 缓存看着装上了其实一次都不会命中。
             * 这里改用 MediaItem 的自定义缓存键（PlayerModule 里填的是歌曲 hash），
             * 于是同一首歌无论直链怎么变都命中同一份缓存。
             */
            .setCacheKeyFactory { dataSpec -> dataSpec.key ?: dataSpec.uri.toString() }

    /** 交给 [MusicPlayerService] 构建 MediaSession 用；不要在本类之外调它的控制方法。 */
    val player: ExoPlayer = ExoPlayer.Builder(appContext)
        .setMediaSourceFactory(
            PendingGateFactory(DefaultMediaSourceFactory(
                /*
                 * DefaultDataSource 按 scheme 分流：
                 * - content:// / file:// 等本地地址它自己处理 —— **不经过播放缓存**，
                 *   否则每次播本地文件都会往缓存里再抄一份，纯属浪费；
                 * - http(s) 延续设备版本的直连行为，不回放历史磁盘缓存。
                 */
                DefaultDataSource.Factory(appContext, httpDataSourceFactory)
            )
                // Only real media reaches the load policy; pending items never open a DataSource.
                .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
                    override fun getRetryDelayMsFor(
                        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo
                    ): Long {

                        /*
                         * 真实直链的网络错误：先**快速重试 3 次**（0.3s / 0.6s / 0.9s）。
                         *
                         * 真机日志里大量失败是 ERROR_CODE_IO_NETWORK_CONNECTION_FAILED，
                         * 而解析本身是成功的 —— 说明是 CDN/网络瞬时抖动，不是地址无效。
                         * 默认策略的退避太长（1s→2s→4s），期间用户看到的就是「卡住不出声」；
                         * 改成短间隔快速重试，扛不过去再抛给 JS 直接跳过，两头都不耽误。
                         */
                        /*
                         * 4xx（408/429 除外）= 权限/地址问题，重试没有任何意义：
                         * 立即把错误抛给上层去跳过，别耗几秒钟在重试上。
                         */
                        val httpError = loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException
                        if (httpError != null) {
                            val code = httpError.responseCode
                            if (code in 400..499 && code != 408 && code != 429) {
                                return C.TIME_UNSET
                            }
                        }

                        if (loadErrorInfo.errorCount > 2) {
                            return C.TIME_UNSET
                        }
                        return 1000L * loadErrorInfo.errorCount
                    }
                }))
        )
        // 拔耳机/断开蓝牙时自动暂停
        .setHandleAudioBecomingNoisy(true)
        // 关键：ExoPlayer 默认 WAKE_MODE_NONE，息屏后 CPU 进入休眠，
        // 长音频播放与缓冲会被系统打断（表现为息屏一会儿就断/卡）。
        // 用 WAKE_MODE_NETWORK 让它在播放期间持有 PARTIAL_WAKE_LOCK。
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()
        .apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true
            )
        }

    fun release() {
        player.release()
    }

    companion object {
        private const val USER_AGENT = "MoeKoeMusic"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000

        /**
         * 未解析直链时的占位 URI scheme。
         * 必须与 JS 侧 `PlayerManager.PENDING_URI_PREFIX` 保持一致。
         */
        const val PENDING_URI_SCHEME = "moekoe-pending"

        /** Preserve the existing one-time migration; never target user downloads. */
        fun purgePlaybackCacheOnce(context: Context) {
            val prefs = context.getSharedPreferences("moekoe_player_prefs", Context.MODE_PRIVATE)
            if (prefs.getBoolean("media_cache_purged_v3", false)) return
            try {
                val old = File(context.applicationContext.filesDir, "media-cache")
                if (!old.exists() || (old.canonicalFile == old.absoluteFile && old.deleteRecursively())) {
                    prefs.edit().putBoolean("media_cache_purged_v3", true).apply()
                }
            } catch (e: Exception) {
                android.util.Log.w("MoeKoePlayer", "旧播放缓存未清理", e)
            }
        }

        /** 播放缓存上限 512MB：音频体积不大，够存几十首无损。超出按 LRU 淘汰。 */
        private const val CACHE_MAX_BYTES = 512L * 1024 * 1024

        @Volatile
        private var sharedCache: SimpleCache? = null

        /**
         * 进程内唯一的播放缓存。
         *
         * **必须单例**：`SimpleCache` 会锁定其目录，同目录创建第二个实例会直接抛异常
         * （播放服务被系统重建时就会踩到）。所以这里做懒初始化 + 双重检查。
         *
         * 目录选 `filesDir` 而不是 `cacheDir`：后者会被系统在存储紧张时清掉，
         * 而我们希望「听过的歌」能长期留着供离线重放。
         */
        fun playbackCache(context: Context): SimpleCache {
            sharedCache?.let { return it }
            return synchronized(this) {
                sharedCache ?: SimpleCache(
                    File(context.applicationContext.filesDir, "media-cache"),
                    LeastRecentlyUsedCacheEvictor(CACHE_MAX_BYTES),
                    StandaloneDatabaseProvider(context.applicationContext)
                ).also { sharedCache = it }
            }
        }
    }
}
