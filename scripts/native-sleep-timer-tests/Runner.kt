package com.moekoe.music.player

private class FakeHost : NativeSleepTimer.Host {
    data class Job(val due: Long, val callback: () -> Unit, var cancelled: Boolean = false, var ran: Boolean = false)
    var time = 0L
    var player = NativeSleepTimer.Playback(1, true, 0, 120_000, 1f)
    val jobs = mutableListOf<Job>()
    val volumes = mutableListOf<Float>()
    val pauses = mutableListOf<Long>()
    val events = mutableListOf<Pair<NativeSleepTimer.State, Boolean>>()
    override fun nowMs() = time
    override fun playback() = player
    override fun setVolume(value: Float) { volumes.add(value) }
    override fun pause() { pauses.add(player.itemRevision); player = player.copy(playing = false) }
    override fun schedule(delayMs: Long, callback: () -> Unit): () -> Unit {
        val job = Job(time + delayMs, callback)
        jobs.add(job)
        return { job.cancelled = true }
    }
    override fun publish(state: NativeSleepTimer.State, completed: Boolean) { events.add(state to completed) }
    fun advance(ms: Long) {
        val end = time + ms
        while (true) {
            val next = jobs.filter { !it.cancelled && !it.ran && it.due <= end }.minByOrNull { it.due } ?: break
            time = next.due
            next.ran = true
            next.callback()
        }
        time = end
    }
    fun pending() = jobs.filter { !it.cancelled && !it.ran }.single()
}

private fun durationWhilePaused() {
    val h = FakeHost(); val t = NativeSleepTimer(h)
    check(t.startDuration(1.0))
    h.player = h.player.copy(playing = false)
    h.advance(20_000)
    check(t.state.remainingMs == 40_000L)
    h.advance(38_000)
    check(t.state.fading)
    h.advance(3_000)
    check(t.state.kind == null && h.pauses == listOf(1L))
}

private fun tenStepFade() {
    val h = FakeHost(); val t = NativeSleepTimer(h)
    t.startDuration(1.0)
    h.advance(57_500)
    check(t.state.fading && h.volumes == listOf(1f, 0.9f))
    h.advance(2250)
    check(h.volumes == listOf(1f) + (9 downTo 0).map { it / 10f })
    check(h.pauses.isEmpty())
    h.advance(250)
    check(h.pauses == listOf(1L))
    h.advance(120)
    check(h.volumes.last() == 1f && t.state.kind == null)
    check(h.events.count { it.second } == 1)
}

private fun cancelledCallbacks() {
    val h = FakeHost(); val t = NativeSleepTimer(h)
    t.startDuration(1.0)
    val oldTick = h.pending()
    check(t.cancel())
    val count = h.events.size
    oldTick.callback()
    check(t.state.kind == null && h.events.size == count && h.pauses.isEmpty())
    t.startDuration(1.0)
    h.advance(58_000)
    val oldFade = h.pending()
    check(t.cancel())
    val volumeCount = h.volumes.size
    val eventCount = h.events.size
    oldFade.callback()
    h.advance(3000)
    check(h.volumes.last() == 1f && h.volumes.size == volumeCount && h.events.size == eventCount && h.pauses.isEmpty())
    check(!t.cancel())
}

private fun pausedTrackEnd() {
    val h = FakeHost(); val t = NativeSleepTimer(h)
    h.player = h.player.copy(playing = false, positionMs = 119_000)
    t.startTrack(); h.advance(5000)
    check(!t.state.fading && t.state.remainingMs == 1000L && h.volumes == listOf(1f) && h.pauses.isEmpty())
    h.player = h.player.copy(playing = true)
    h.advance(1000)
    check(t.state.fading)
}

private fun playbackSpeed() {
    val h = FakeHost(); val t = NativeSleepTimer(h)
    h.player = h.player.copy(positionMs = 100_000, speed = 2f)
    t.startTrack(); h.advance(1000)
    check(t.state.remainingMs == 10_000L)
    h.player = h.player.copy(positionMs = 114_000)
    t.refreshTrack()
    check(t.state.fading)
}

private fun changeTrackDuringFade() {
    val h = FakeHost(); val t = NativeSleepTimer(h)
    h.player = h.player.copy(positionMs = 118_000)
    t.startTrack(); h.advance(1000)
    val staleFade = h.pending()
    h.player = h.player.copy(itemRevision = 2, positionMs = 0)
    t.onItemChanged()
    staleFade.callback()
    h.advance(3000)
    check(h.pauses.isEmpty() && !t.state.fading && t.state.kind == NativeSleepTimer.Kind.TRACK && h.volumes.last() == 1f)
    check(h.events.none { it.second })
}

private fun invalidMinutes() {
    val h = FakeHost(); val t = NativeSleepTimer(h)
    for (v in listOf(Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -1.0, 0.0, 0.999, 720.001)) {
        check(!t.startDuration(v))
        check(t.state.kind == null && h.jobs.isEmpty() && h.events.isEmpty() && h.volumes.isEmpty())
    }
    check(t.startDuration(720.0))
    val before = t.state
    check(!t.startDuration(721.0) && t.state == before)
}

private fun shortTrackFade() {
    val h = FakeHost(); val t = NativeSleepTimer(h)
    h.player = h.player.copy(positionMs = 119_000)
    t.startTrack()
    h.advance(399)
    check(h.pauses.isEmpty())
    h.advance(1)
    check(h.pauses == listOf(1L))
    t.refreshTrack() // timer-owned pause is not a manual pause
    h.advance(120)
    check(t.state.kind == null && h.volumes.last() == 1f)
}

private fun abandonFadeOnManualControls() {
    for (mutate in listOf<(NativeSleepTimer.Playback) -> NativeSleepTimer.Playback>(
        { it.copy(playing = false) }, { it.copy(positionMs = 0) }, { it.copy(speed = 0.5f) },
    )) {
        val h = FakeHost(); val t = NativeSleepTimer(h)
        h.player = h.player.copy(positionMs = 118_000)
        t.startTrack()
        val oldFade = h.pending()
        h.player = mutate(h.player)
        t.refreshTrack()
        oldFade.callback()
        check(h.volumes.last() == 1f && h.pauses.isEmpty() && !t.state.fading)
        check(h.pending().due in 900L..1000L)
    }
}

fun main() {
    val tests = listOf(::durationWhilePaused, ::tenStepFade, ::cancelledCallbacks, ::pausedTrackEnd, ::playbackSpeed, ::changeTrackDuringFade, ::invalidMinutes, ::shortTrackFade, ::abandonFadeOnManualControls)
    for (test in tests) { test(); println("PASS ${test.name}") }
    println("${tests.size}/${tests.size} passed")
}
