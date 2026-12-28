# Pending Media3 regression (no phone)

From `android/`, use the Gradle wrapper and JDK supported by this project:

```text
./gradlew -I ../scripts/player-pending-media3-test/init.gradle :app:testDebugUnitTest --tests com.moekoe.music.player.PendingReplacementTest --tests com.moekoe.music.player.PlaylistReorderIntegrationTest
```

The tests drive the real ExoPlayer timeline in Robolectric, with deterministic shuffle order and a silent in-memory source. `PendingReplacementTest` selects a pending slot, verifies the real media factory has not seen it, then resolves that slot and checks the selected/next indices, window/period UIDs, readiness and absence of a removal discontinuity. `PlaylistReorderIntegrationTest` executes the production `PlaylistReorderPlan` moves against a real ExoPlayer timeline and checks order/current media/position/playWhenReady for both intent states, plus invalid-permutation no-op behavior. It does not use network audio, acquire a device or publish anything.

Gate 5 capture: index 17 (`#18`) was selected, its address was ready after 184 ms and index 23 (`#24`) was selected 4 ms later. No matching `is_playing` was recorded for index 17. The old capture did not record transport reasons or command sources, so it cannot prove what caused that exact jump.

Media3 1.11.1 has two relevant layers. `ExoPlayerImpl.replaceMediaItems` adds the new holder and removes the old one if the existing source cannot update the item. `resolveSubsequentPeriod` then finds the next surviving period in shuffle/repeat order, giving a `REMOVE` discontinuity and a `PLAYLIST_CHANGED` transition, not EOF `AUTO`. Separately, `MediaControllerImplBase.replaceMediaItemsInternal` can mask the current selection as a removal even when the session's ExoPlayer updates in place. The pending-address-only private session command bypasses the controller mask; the MediaSource keeps its slot and attaches the real child. Explicit transport stays native and is not bounced through JS.

For a future authorized device run, capture `MoeKoeTransport:I` alongside `MoeKoeStep:I`; match using monotonic `ms`. `MoeKoeTransport` includes session command source, address install target, authoritative ExoPlayer transition/discontinuity reasons and UID-change booleans (no IDs or URLs). Transition reasons: repeat=0, auto=1, seek=2, playlist_changed=3. Discontinuity: auto=0, seek=1, seek_adjustment=2, skip=3, remove=4, internal=5. A same-index transition is not evidence of a second selection; correlate old/new indices and reasons with command and address events.
