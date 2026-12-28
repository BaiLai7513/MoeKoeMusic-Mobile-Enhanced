package com.moekoe.music.player;

import static org.junit.Assert.*;

import android.content.Context;
import android.os.Looper;
import androidx.media3.common.MediaItem;
import androidx.media3.common.Player;
import androidx.media3.common.Timeline;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.source.SilenceMediaSource;
import androidx.media3.exoplayer.source.ShuffleOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class PendingReplacementTest {
  @Test public void lateAddressKeepsSelectedShuffleSlotAndThenPlays() throws Exception {
    Context context = RuntimeEnvironment.getApplication();
    List<String> realSources = new CopyOnWriteArrayList<>();
    MediaSource.Factory real = new MediaSource.Factory() {
      @Override public MediaSource.Factory setDrmSessionManagerProvider(androidx.media3.exoplayer.drm.DrmSessionManagerProvider p) { return this; }
      @Override public MediaSource.Factory setLoadErrorHandlingPolicy(androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy p) { return this; }
      @Override public MediaSource createMediaSource(MediaItem item) {
        assertNotEquals("moekoe-pending", item.localConfiguration.uri.getScheme());
        realSources.add(item.mediaId);
        return new SilenceMediaSource.Factory().setDurationUs(30_000_000).createMediaSource();
      }
      @Override public int[] getSupportedTypes() { return new int[] {androidx.media3.common.C.CONTENT_TYPE_OTHER}; }
    };
    ExoPlayer player = new ExoPlayer.Builder(context)
        .setMediaSourceFactory(new PendingGateFactory(real)).build();
    try {
      MediaItem first = item("first", "file:///first.wav");
      MediaItem pending = item("pending", "moekoe-pending://waiting");
      MediaItem next = item("next", "file:///next.wav");
      player.setMediaItems(List.of(first, pending, next));
      // Seed inserts a replacement after the surviving next item on the old add/remove path.
      player.setShuffleOrder(new ShuffleOrder.DefaultShuffleOrder(new int[] {0, 1, 2}, 256));
      player.setRepeatMode(Player.REPEAT_MODE_ALL);
      player.setShuffleModeEnabled(true);
      player.seekToNextMediaItem();
      player.prepare();
      drain(player, () -> player.getPlaybackState() == Player.STATE_BUFFERING);
      assertEquals(1, player.getCurrentMediaItemIndex());
      assertFalse(realSources.contains("pending"));
      assertNull(player.getPlayerError());
      Timeline.Window window = new Timeline.Window();
      Object windowUid = player.getCurrentTimeline().getWindow(1, window).uid;
      Object periodUid = player.getCurrentTimeline().getUidOfPeriod(window.firstPeriodIndex);
      List<Integer> transitions = new ArrayList<>();
      List<Integer> discontinuities = new ArrayList<>();
      player.addListener(new Player.Listener() {
        @Override public void onMediaItemTransition(MediaItem item, int reason) { transitions.add(reason); }
        @Override public void onPositionDiscontinuity(Player.PositionInfo from, Player.PositionInfo to, int reason) {
          discontinuities.add(reason);
        }
      });
      player.replaceMediaItem(1, item("pending", "file:///resolved.wav"));
      assertEquals("late resolution must not select the shuffle successor", 1, player.getCurrentMediaItemIndex());
      drain(player, () -> player.getPlaybackState() == Player.STATE_READY);
      assertNull(player.getPlayerError());
      assertEquals(1, player.getCurrentMediaItemIndex());
      assertEquals(2, player.getNextMediaItemIndex());
      assertEquals(windowUid, player.getCurrentTimeline().getWindow(1, window).uid);
      assertEquals(periodUid, player.getCurrentTimeline().getUidOfPeriod(window.firstPeriodIndex));
      assertTrue(transitions.toString(), transitions.isEmpty());
      assertFalse(discontinuities.contains(Player.DISCONTINUITY_REASON_REMOVE));
      assertEquals("resolved address still reaches the normal factory", 1,
          realSources.stream().filter("pending"::equals).count());
    } finally { player.release(); }
  }

  private static MediaItem item(String id, String uri) {
    return new MediaItem.Builder().setMediaId(id).setUri(uri).build();
  }

  private static void drain(ExoPlayer player, java.util.function.BooleanSupplier complete) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
    do {
      Shadows.shadowOf(Looper.getMainLooper()).idle();
      if (complete.getAsBoolean()) return;
      if (player.getPlayerError() != null) throw player.getPlayerError();
      Thread.sleep(5);
    } while (System.nanoTime() < deadline);
    fail("Timed out at playbackState=" + player.getPlaybackState());
  }
}
