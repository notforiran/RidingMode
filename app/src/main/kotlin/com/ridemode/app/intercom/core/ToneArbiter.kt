package com.ridemode.app.intercom.core

import com.ridemode.app.intercom.audio.IntercomTone

/**
 * Exact §7 ToneArbiter:
 * - Inactive until the very first UP of a session.
 * - desiredTone = CONNECT while UP, DISCONNECT while DOWN.
 * - Plays when lastPlayedTone != desiredTone AND (now - lastPlayedAt >= 4000 ms), with the very
 *   first CONNECT playing immediately.
 * - Invariant: at most one tone per 4s when flapping; last tone always matches current state.
 */
class ToneArbiter(
    private val minIntervalMs: Long = 4_000L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var hasEverConnected = false
    private var currentlyUp = false
    private var lastPlayedTone: IntercomTone? = null
    private var lastPlayedAtMs: Long = -1L

    @Synchronized
    fun onLinkState(isUp: Boolean): IntercomTone? {
        if (isUp) hasEverConnected = true
        currentlyUp = isUp
        return evaluate(now())
    }

    @Synchronized
    fun evaluate(currentMs: Long = now()): IntercomTone? {
        if (!hasEverConnected) return null
        val desired = if (currentlyUp) IntercomTone.CONNECT else IntercomTone.DISCONNECT
        if (lastPlayedTone == desired) return null
        val elapsedOk = lastPlayedAtMs < 0L || (currentMs - lastPlayedAtMs) >= minIntervalMs
        if (!elapsedOk) return null

        lastPlayedTone = desired
        lastPlayedAtMs = currentMs
        return desired
    }

    @Synchronized
    fun reset() {
        hasEverConnected = false
        currentlyUp = false
        lastPlayedTone = null
        lastPlayedAtMs = -1L
    }
}
