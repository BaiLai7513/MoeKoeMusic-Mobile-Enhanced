package com.moekoe.music.player

/** All calls and asynchronous scheduling are confined to the player's application looper. */
internal class NativeSleepTimer(private val host: Host) {
    interface Host {
        fun nowMs(): Long
        fun playback(): Playback
        fun setVolume(value: Float)
        fun pause()
        fun schedule(delayMs: Long, callback: () -> Unit): () -> Unit
        fun publish(state: State, completed: Boolean)
    }

    data class Playback(val itemRevision: Long, val playing: Boolean, val positionMs: Long,
                        val durationMs: Long, val speed: Float)
    enum class Kind { DURATION, TRACK }
    data class State(val kind: Kind? = null, val minutes: Double? = null,
                     val remainingMs: Long = 0, val fading: Boolean = false)

    var state = State()
        private set
    private var deadline = 0L
    private var generation = 0L
    private var cancelScheduled: (() -> Unit)? = null
    private var fadeTrack: Long? = null
    private var finishing = false

    fun startDuration(minutes: Double): Boolean {
        if (!minutes.isFinite() || minutes !in 1.0..720.0) return false
        val duration = (minutes * 60_000).toLong()
        deadline = host.nowMs() + duration
        start(State(Kind.DURATION, minutes, duration))
        return true
    }

    fun startTrack() = start(State(Kind.TRACK))

    fun refreshTrack() = onPlaybackControlChanged()
    fun onItemChanged() = onPlaybackControlChanged()

    fun onPlaybackControlChanged() {
        if (finishing || state.kind != Kind.TRACK) return
        if (state.fading) {
            val playback = host.playback()
            if (playback.playing && fadeTrack == playback.itemRevision &&
                trackRemaining(playback)?.let { it <= TRACK_THRESHOLD } == true) return
            host.setVolume(1f)
            update(state.copy(fading = false))
        }
        invalidate()
        tick()
    }

    fun cancel(): Boolean {
        if (state.kind == null) return false
        invalidate()
        if (state.fading) host.setVolume(1f)
        update(State())
        return true
    }

    fun release() { cancel() }

    private fun start(next: State) {
        invalidate()
        host.setVolume(1f)
        update(next)
        tick()
    }

    private fun invalidate() {
        generation++
        cancelScheduled?.invoke()
        cancelScheduled = null
        fadeTrack = null
        finishing = false
    }

    private fun later(delayMs: Long, action: () -> Unit) {
        val token = generation
        cancelScheduled = host.schedule(delayMs.coerceAtLeast(1)) {
            if (generation == token) {
                cancelScheduled = null
                action()
            }
        }
    }

    private fun update(next: State, completed: Boolean = false) {
        if (state == next && !completed) return
        state = next
        host.publish(next, completed)
    }

    private fun trackRemaining(playback: Playback): Long? {
        if (playback.durationMs <= 0) return null
        val speed = playback.speed.takeIf { it.isFinite() && it > 0 } ?: 1f
        return ((playback.durationMs - playback.positionMs).coerceAtLeast(0) / speed.toDouble()).toLong()
    }

    private fun tick() {
        when (state.kind) {
            Kind.DURATION -> {
                val remaining = deadline - host.nowMs()
                if (remaining <= 0) return finish()
                if (remaining <= FADE_MS) return fade(1, deadline)
                update(state.copy(remainingMs = remaining))
                later(minOf(1000L, remaining - FADE_MS), ::tick)
            }
            Kind.TRACK -> {
                val playback = host.playback()
                val remaining = trackRemaining(playback)
                if (remaining != null) {
                    if (playback.playing && remaining <= TRACK_THRESHOLD) {
                        fadeTrack = playback.itemRevision
                        val fadeLength = (remaining - END_MARGIN).coerceIn(0, FADE_MS)
                        return fade(1, host.nowMs() + fadeLength)
                    }
                    update(state.copy(remainingMs = remaining))
                }
                val delay = if (playback.playing && remaining != null) minOf(1000L, remaining - TRACK_THRESHOLD) else 1000L
                later(delay, ::tick)
            }
            null -> Unit
        }
    }

    private fun fade(step: Int, endMs: Long) {
        if (state.kind == Kind.TRACK) {
            val p = host.playback()
            if (fadeTrack != p.itemRevision || !p.playing || trackRemaining(p)?.let { it <= TRACK_THRESHOLD } != true) {
                onPlaybackControlChanged()
                return
            }
        }
        val remaining = endMs - host.nowMs()
        if (step > 10 || remaining <= 0) return finish()
        if (step == 1) update(state.copy(remainingMs = 0, fading = true))
        host.setVolume((10 - step) / 10f)
        later(remaining / (11 - step)) { fade(step + 1, endMs) }
    }

    private fun finish() {
        finishing = true // The synchronous pause callback must not restart track mode.
        update(state.copy(remainingMs = 0, fading = true))
        host.pause()
        later(120) {
            host.setVolume(1f)
            invalidate()
            update(State(), completed = true)
        }
    }

    companion object {
        private const val FADE_MS = 2500L
        private const val END_MARGIN = 600L
        private const val TRACK_THRESHOLD = FADE_MS + END_MARGIN
    }
}
