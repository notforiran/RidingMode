package com.ridemode.app.intercom.core

import com.ridemode.app.intercom.audio.IntercomTone

/**
 * Coordinates CONNECT / DISCONNECT tones plus gentle periodic RECONNECT_PULSE ticks while separated:
 * - Inactive until the very first UP of a session (no DISCONNECT during initial connect).
 * - Enforces >= 4000 ms between CONNECT/DISCONNECT transitions when flapping at range edge.
 * - While disconnected after having connected, emits a quiet RECONNECT_PULSE every 12 s so the rider
 *   knows Intercom is still searching without fatigue over long gaps, while letting CONNECT chime
 *   immediately when the peer returns in range.
 */
class ToneArbiter(
    private val minIntervalMs: Long = 4_000L,
    private val reconnectPulseIntervalMs: Long = 12_000L,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var hasEverConnected = false
    private var currentlyUp = false
    private var lastStateTone: IntercomTone? = null
    private var lastStateToneAtMs: Long = -1L
    private var lastAnyToneAtMs: Long = -1L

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
        if (lastStateTone != desired) {
            val elapsedOk = lastStateToneAtMs < 0L || (currentMs - lastStateToneAtMs) >= minIntervalMs
            if (!elapsedOk) return null
            lastStateTone = desired
            lastStateToneAtMs = currentMs
            lastAnyToneAtMs = currentMs
            return desired
        }

        if (!currentlyUp && reconnectPulseIntervalMs > 0L && lastAnyToneAtMs >= 0L &&
            (currentMs - lastAnyToneAtMs) >= reconnectPulseIntervalMs
        ) {
            lastAnyToneAtMs = currentMs
            return IntercomTone.RECONNECT_PULSE
        }
        return null
    }

    @Synchronized
    fun reset() {
        hasEverConnected = false
        currentlyUp = false
        lastStateTone = null
        lastStateToneAtMs = -1L
        lastAnyToneAtMs = -1L
    }
}
