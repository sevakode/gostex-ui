/* Copyright (C) 2026 GOSTEX contributors. GPL-2.0-or-later. */
package org.videolan.vlc.gui.video

// Models scheduling around the real URI decision; Android lifecycle integration is tested separately.
private class PlaybackHarness(var uri: String?, var paused: Boolean, var active: Boolean) {
    var pending = false
    var forceLoads = 0
    fun intent(isView: Boolean, next: String?) {
        val newView = gostexNewViewRequest(isView, uri, next)
        if (isView && next != null) pending = newView
        if (active && next != null && next != uri) {
            uri = next
            if (newView || !paused) {
                if (newView) paused = false
                pending = false
                forceLoads++
            }
        }
    }
    fun start() {
        if (pending) { paused = false; forceLoads++; pending = false }
    }
}

fun main() {
    // Android may call onStop(E01) after attachViews(E02) on the same service.
    val output = GostexVideoOutput()
    val first = Any()
    val next = Any()
    output.attach(first)
    output.attach(next)
    check(output.replaced(first) && !output.replaced(next))
    check(!output.release(first))
    check(output.replaced(first))
    check(output.release(next))
    check(!output.release(next))
    // Normal stop, reattach and another service with independent ownership.
    output.attach(first)
    val independent = GostexVideoOutput()
    independent.attach(next)
    check(output.release(first) && independent.release(next))
    println("PASS: a late stop cannot detach the next episode on the same playback service")

    // GOSTEX only retries when a working picture stalls after a break in delivery
    // while the playback clock and audio continue to advance.
    fun beforeGap() = GostexVideoProgress().apply {
        for (i in 1..8) check(sample(i * 1000L, i * 1000L, 24 * i, 48 * i) == null)
    }
    val stuck = beforeGap()
    val moving = beforeGap()
    val silent = beforeGap()
    val stationary = beforeGap()
    val seek = beforeGap()
    val normal = beforeGap()
    val intermittent = beforeGap()
    val resumed = beforeGap()
    val reset = beforeGap()
    val audioOnly = GostexVideoProgress()
    for (i in 0..22) {
        val now = 43000L + 1000L * i
        val clock = 9000L + 1000L * i
        val audio = 432 + 48 * i
        check(stuck.sample(now, clock, 192, audio) == if (i == 4) 8000L else null)
        check(moving.sample(now, clock, 216 + 24 * i, audio) == null)
        check(silent.sample(now, clock, 192, 384) == null)
        check(stationary.sample(now, 8000L, 192, audio) == null)
        check(seek.sample(now, clock + 70000, 192, audio) == null)
        check(normal.sample(clock, clock, 192, audio) == null)
        // JNI counters may stay unchanged for one sample. Require net audio
        // progress and a fresh increment when making a retry decision.
        check(intermittent.sample(now, clock, 192, 432 + 48 * (i / 2)) == if (i == 4) 8000L else null)
        check(resumed.sample(now, clock, if (i < 3) 192 else 192 + i, audio) == null)
        check(reset.sample(now, clock, 0, audio) == null)
        check(audioOnly.sample(now, clock, 0, audio) == null)
    }
    // A real pause in data was followed by two time events 3.3 seconds apart,
    // with just 31 ms of new media time before audio restarted.
    val restart = beforeGap()
    check(restart.sample(76000L, 10319L, 194, 390) == null)
    check(restart.sample(79306L, 10350L, 194, 390) == null)
    for (i in 1..12) {
        val result = restart.sample(79306L + 780 * i, 10350L + 780 * i, 194, 390 + i * 34)
        check(result == if (i == 6) 10319L else null)
    }
    println("PASS: one decoder retry at the last frame, no retry on pause, seek, audio alone or ordinary playback")
    check(gostexOwnsVideoSurface(true, "A", "A", false))
    check(!gostexOwnsVideoSurface(false, "A", "A", false))
    check(!gostexOwnsVideoSurface(true, "A", "B", false))
    check(!gostexOwnsVideoSurface(true, null, "A", false))
    check(!gostexOwnsVideoSurface(true, "A", "A", true))
    check(!gostexNewViewRequest(true, "A", "A"))
    check(!gostexNewViewRequest(true, "A", null))
    check(!gostexNewViewRequest(false, "A", "B"))
    check(gostexNewViewRequest(true, "A", "B"))
    val paused = PlaybackHarness("A", true, true)
    paused.intent(true, "A")
    check(paused.paused && paused.forceLoads == 0)
    paused.intent(true, "B")
    check(paused.uri == "B" && !paused.paused && paused.forceLoads == 1)
    paused.intent(true, "B")
    check(paused.forceLoads == 1)
    val stopped = PlaybackHarness("A", true, false)
    stopped.intent(true, "B")
    check(stopped.pending && stopped.paused && stopped.forceLoads == 0)
    stopped.start()
    check(!stopped.pending && !stopped.paused && stopped.forceLoads == 1)
    val sameStopped = PlaybackHarness("A", true, false)
    sameStopped.intent(true, "A")
    sameStopped.start()
    check(sameStopped.paused && sameStopped.forceLoads == 0)
    val superseded = PlaybackHarness("A", true, false)
    superseded.intent(true, "B")
    superseded.intent(true, "A")
    superseded.start()
    check(superseded.paused && superseded.forceLoads == 0)
    println("PASS: distinct VIEW intent, same media, paused and stopped scheduling")
}
