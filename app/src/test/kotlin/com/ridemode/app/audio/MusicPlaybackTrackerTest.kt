package com.ridemode.app.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicPlaybackTrackerTest {

    @Test
    fun `starts idle and switches immediately when music plays`() {
        var now = 1_000L
        val tracker = MusicPlaybackTracker(pauseDebounceMs = 800L, pauseHintHoldMs = 700L, now = { now })
        tracker.reset(false)
        assertFalse(tracker.isPlaying)

        assertTrue(tracker.onRawState(true))
        assertTrue(tracker.isPlaying)
    }

    @Test
    fun `brief track gap under debounce stays playing`() {
        var now = 1_000L
        val tracker = MusicPlaybackTracker(pauseDebounceMs = 800L, pauseHintHoldMs = 700L, now = { now })
        tracker.reset(true)

        // Track ends -> gap starts
        assertFalse(tracker.onRawState(false))
        assertTrue(tracker.isPlaying)

        // 400ms later next song starts
        now += 400L
        assertFalse(tracker.onRawState(true))
        assertTrue(tracker.isPlaying)
    }

    @Test
    fun `sustained external pause flips back to false after debounce`() {
        var now = 1_000L
        val tracker = MusicPlaybackTracker(pauseDebounceMs = 800L, pauseHintHoldMs = 700L, now = { now })
        tracker.reset(true)

        assertFalse(tracker.onRawState(false))
        now += 799L
        assertFalse(tracker.onRawState(false))
        assertTrue(tracker.isPlaying)

        now += 1L
        assertTrue(tracker.onRawState(false))
        assertFalse(tracker.isPlaying)
    }

    @Test
    fun `explicit voice pause flips immediately and ignores brief stale audio drain`() {
        var now = 1_000L
        val tracker = MusicPlaybackTracker(pauseDebounceMs = 800L, pauseHintHoldMs = 700L, now = { now })
        tracker.reset(true)

        assertTrue(tracker.onExplicitPauseCommand())
        assertFalse(tracker.isPlaying)

        // Stale true during first 200ms of player stopping audio must not flip back to playing
        now += 200L
        assertFalse(tracker.onRawState(true))
        assertFalse(tracker.isPlaying)

        // Explicit play command clears pause hint immediately
        now += 50L
        tracker.onExplicitPlayCommand()
        assertTrue(tracker.onRawState(true))
        assertTrue(tracker.isPlaying)
    }
}
