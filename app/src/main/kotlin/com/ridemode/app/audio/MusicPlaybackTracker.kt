package com.ridemode.app.audio

/**
 * Tracks whether external music/media is actively playing, filtering out brief track-change gaps
 * while allowing immediate switches on explicit voice Pause or playback start.
 */
class MusicPlaybackTracker(
    private val pauseDebounceMs: Long = 800L,
    private val pauseHintHoldMs: Long = 700L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    var isPlaying: Boolean = false
        private set

    private var pendingPauseSinceMs: Long? = null
    private var pauseHintUntilMs: Long = 0L

    fun reset(initiallyPlaying: Boolean) {
        isPlaying = initiallyPlaying
        pendingPauseSinceMs = null
        pauseHintUntilMs = 0L
    }

    /** Immediately marks music paused after an explicit voice Pause command. Returns true if state changed. */
    fun onExplicitPauseCommand(): Boolean {
        pauseHintUntilMs = now() + pauseHintHoldMs
        pendingPauseSinceMs = null
        val changed = isPlaying
        isPlaying = false
        return changed
    }

    /** Clears any active pause hold when an explicit voice Play command starts playback. */
    fun onExplicitPlayCommand() {
        pauseHintUntilMs = 0L
        pendingPauseSinceMs = null
    }

    /** Evaluates raw playback activity from Android audio/media APIs. Returns true if [isPlaying] changed. */
    fun onRawState(rawPlaying: Boolean): Boolean {
        val currentMs = now()
        if (currentMs < pauseHintUntilMs) {
            if (!rawPlaying) {
                pendingPauseSinceMs = null
            }
            return false
        }
        pauseHintUntilMs = 0L

        if (rawPlaying) {
            pendingPauseSinceMs = null
            if (!isPlaying) {
                isPlaying = true
                return true
            }
            return false
        }

        if (!isPlaying) {
            pendingPauseSinceMs = null
            return false
        }

        val since = pendingPauseSinceMs
        if (since == null) {
            pendingPauseSinceMs = currentMs
            return false
        }
        if (currentMs - since >= pauseDebounceMs) {
            pendingPauseSinceMs = null
            isPlaying = false
            return true
        }
        return false
    }
}
