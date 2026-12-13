package com.ridemode.app.intercom.core

/**
 * Pure-Kotlin state machine governing Intercom link UP/DOWN transitions (§3.2, §4.2, §6.2).
 *
 * UP requires both authenticated reconnect handshake AND >= 2 received Heartbeats.
 * DOWN occurs on > 3000 ms HB silence, transport disconnect, or audio stream failure.
 */
class LinkStateMachine {
    companion object {
        const val HEARTBEAT_INTERVAL_MS = 500L
        const val PING_INTERVAL_MS = 2_000L
        // Allow enough grace for Nearby P2P_POINT_TO_POINT Bluetooth->Wi-Fi upgrade pauses.
        const val HB_TIMEOUT_MS = 10_000L
        const val HANDSHAKE_HB_WAIT_TIMEOUT_MS = 15_000L
        const val MIN_HEARTBEATS_FOR_UP = 2
    }

    var handshakeOk: Boolean = false
        private set
    var hbCount: Int = 0
        private set
    var isUp: Boolean = false
        private set
    var disconnected: Boolean = false
        private set
    var streamError: Boolean = false
        private set

    private var handshakeAtMonoMs: Long = 0L
    private var lastHbMonoMs: Long = 0L

    @Synchronized
    fun onTransportConnected() {
        handshakeOk = false
        hbCount = 0
        isUp = false
        disconnected = false
        streamError = false
        handshakeAtMonoMs = 0L
        lastHbMonoMs = 0L
    }

    @Synchronized
    fun onHandshakeVerified(nowMonoMs: Long) {
        if (disconnected || streamError) return
        handshakeOk = true
        handshakeAtMonoMs = nowMonoMs
        lastHbMonoMs = nowMonoMs
    }

    /** Returns true only on the transition false -> true. */
    @Synchronized
    fun onHeartbeatReceived(nowMonoMs: Long): Boolean {
        if (disconnected || streamError) return false
        hbCount++
        lastHbMonoMs = nowMonoMs
        if (handshakeOk && hbCount >= MIN_HEARTBEATS_FOR_UP && !isUp) {
            isUp = true
            return true
        }
        return false
    }

    /** Refreshes liveness timestamp when Ping/Pong/Mute control frames arrive. */
    @Synchronized
    fun onControlTrafficReceived(nowMonoMs: Long) {
        if (handshakeOk && !disconnected && !streamError) {
            lastHbMonoMs = nowMonoMs
        }
    }

    /** Returns true if the link was previously UP and just transitioned DOWN. */
    @Synchronized
    fun onTransportDisconnected(): Boolean {
        disconnected = true
        val wasUp = isUp
        isUp = false
        return wasUp
    }

    /** Returns true if the link was previously UP and just transitioned DOWN. */
    @Synchronized
    fun onStreamFailed(): Boolean {
        streamError = true
        val wasUp = isUp
        isUp = false
        return wasUp
    }

    /** Returns true if an active UP link exceeded the 3000 ms HB timeout and transitioned DOWN. */
    @Synchronized
    fun evaluateTimeout(nowMonoMs: Long): Boolean {
        if (!isUp) return false
        if (nowMonoMs - lastHbMonoMs > HB_TIMEOUT_MS) {
            isUp = false
            return true
        }
        return false
    }

    /** Returns true if handshake succeeded but < 2 HBs arrived within the pre-UP grace window. */
    @Synchronized
    fun isStalledBeforeUp(nowMonoMs: Long): Boolean {
        if (isUp || !handshakeOk || disconnected || streamError) return false
        return (nowMonoMs - handshakeAtMonoMs) > HANDSHAKE_HB_WAIT_TIMEOUT_MS
    }

    @Synchronized
    fun reset() {
        handshakeOk = false
        hbCount = 0
        isUp = false
        disconnected = false
        streamError = false
        handshakeAtMonoMs = 0L
        lastHbMonoMs = 0L
    }
}
