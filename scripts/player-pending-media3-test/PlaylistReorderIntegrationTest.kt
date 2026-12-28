package com.moekoe.music.player

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ShuffleOrder
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import android.content.Context
import android.os.Looper
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PlaylistReorderIntegrationTest {
    private fun item(id: String) = MediaItem.Builder().setMediaId(id).setUri("test://$id").build()
    private fun ids(player: Player) = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }

    @Test fun validPermutationUsesMoveMediaItemAndPreservesLivePlaybackForBothIntentStates() {
        for (playWhenReady in listOf(true, false)) {
            val context = RuntimeEnvironment.getApplication() as Context
            val factory = object : MediaSource.Factory {
                override fun setDrmSessionManagerProvider(provider: androidx.media3.exoplayer.drm.DrmSessionManagerProvider): MediaSource.Factory = this
                override fun setLoadErrorHandlingPolicy(policy: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy): MediaSource.Factory = this
                override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                    val source = androidx.media3.exoplayer.source.SilenceMediaSource.Factory()
                        .setDurationUs(30_000_000)
                        .createMediaSource()
                    source.updateMediaItem(mediaItem)
                    return source
                }
                override fun getSupportedTypes(): IntArray = intArrayOf(C.CONTENT_TYPE_OTHER)
            }
            val player = ExoPlayer.Builder(context).setMediaSourceFactory(factory).build()
            try {
                val base = listOf("a", "b", "c", "d")
                player.setMediaItems(base.map(::item), 1, 0L)
                player.setShuffleOrder(ShuffleOrder.UnshuffledShuffleOrder(4))
                player.setShuffleModeEnabled(false)
                player.setRepeatMode(Player.REPEAT_MODE_ALL)
                player.prepare(); player.playWhenReady = playWhenReady
                drain(player) { player.playbackState == Player.STATE_READY }
                player.seekTo(1, 5_000)
                drain(player) { player.currentPosition >= 4_900 }
                val oldCurrent = player.currentMediaItem?.mediaId
                val oldPosition = player.currentPosition
                val transitions = mutableListOf<Int>()
                val discontinuities = mutableListOf<Int>()
                player.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(item: MediaItem?, reason: Int) { transitions += reason }
                    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                        discontinuities += reason
                    }
                })
                val desired = listOf("b", "d", "a", "c")
                val plan = PlaylistReorderPlan.create(base, desired, oldCurrent!!, oldCurrent, 7, 7)
                assertTrue("plan=$plan current=$oldCurrent ids=${ids(player)}", plan is PlaylistReorderPlan.Result.Valid)
                (plan as PlaylistReorderPlan.Result.Valid).moves.forEach { player.moveMediaItem(it.from, it.to) }
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                assertEquals(desired, ids(player))
                assertEquals(oldCurrent, player.currentMediaItem?.mediaId)
                assertTrue("position changed: $oldPosition -> ${player.currentPosition}", kotlin.math.abs(oldPosition-player.currentPosition) < 250)
                assertEquals(playWhenReady, player.playWhenReady)
                assertFalse(transitions.contains(Player.MEDIA_ITEM_TRANSITION_REASON_AUTO))
                assertFalse(transitions.contains(Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED))
                assertFalse(discontinuities.contains(Player.DISCONTINUITY_REASON_REMOVE))
                assertTrue("unexpected transition $transitions", transitions.isEmpty())
            } finally { player.release() }
        }
    }

    @Test fun invalidPermutationDoesNotTouchTimeline() {
        val plan = PlaylistReorderPlan.create(listOf("a", "b", "c"), listOf("a", "a", "c"), "b", "b", 3, 3)
        assertSame(PlaylistReorderPlan.Result.Invalid, plan)
        val player = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()
        try {
            val before = listOf("a", "b", "c")
            player.setMediaItems(before.map(::item), 1, 0L)
            val invalid = PlaylistReorderPlan.create(before, listOf("a", "a", "c"), "b", "b", 3, 3)
            if (invalid is PlaylistReorderPlan.Result.Valid) invalid.moves.forEach { player.moveMediaItem(it.from, it.to) }
            assertEquals(before, ids(player))
        } finally { player.release() }
    }

    private fun drain(player: ExoPlayer, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            if (done()) return
            if (player.playerError != null) throw player.playerError!!
        } while (System.nanoTime() < deadline)
        fail("timed out: state=${player.playbackState} error=${player.playerError}")
    }

}
