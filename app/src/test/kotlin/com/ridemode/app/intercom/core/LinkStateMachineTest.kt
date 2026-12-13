package com.ridemode.app.intercom.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkStateMachineTest {
    @Test
    fun requiresHandshakeAndTwoHeartbeatsForUp() {
        val sm = LinkStateMachine()
        sm.onTransportConnected()
        // HB before handshake does not bring UP
        assertFalse(sm.onHeartbeatReceived(100L))
        assertFalse(sm.onHeartbeatReceived(200L))
        assertFalse(sm.isUp)

        sm.onTransportConnected()
        sm.onHandshakeVerified(1_000L)
        assertFalse(sm.onHeartbeatReceived(1_200L))
        assertFalse(sm.isUp)
        assertTrue(sm.onHeartbeatReceived(1_700L))
        assertTrue(sm.isUp)
    }

    @Test
    fun dropsLinkAfterTimeoutWithoutHeartbeatOrControlTraffic() {
        val sm = LinkStateMachine()
        sm.onTransportConnected()
        sm.onHandshakeVerified(1_000L)
        sm.onHeartbeatReceived(1_100L)
        sm.onHeartbeatReceived(1_600L)
        assertTrue(sm.isUp)

        assertFalse(sm.evaluateTimeout(1_600L + LinkStateMachine.HB_TIMEOUT_MS))
        assertTrue(sm.isUp)

        // Control traffic (Ping/Pong/Mute) refreshes liveness window
        sm.onControlTrafficReceived(1_600L + LinkStateMachine.HB_TIMEOUT_MS)
        assertFalse(sm.evaluateTimeout(1_600L + LinkStateMachine.HB_TIMEOUT_MS + 1_000L))
        assertTrue(sm.isUp)

        assertTrue(sm.evaluateTimeout(1_600L + (LinkStateMachine.HB_TIMEOUT_MS * 2) + 1L))
        assertFalse(sm.isUp)
        assertFalse(sm.evaluateTimeout(30_000L))
    }

    @Test
    fun streamErrorOrDisconnectBringsUpLinkDownOnce() {
        val sm = LinkStateMachine()
        sm.onTransportConnected()
        sm.onHandshakeVerified(1_000L)
        sm.onHeartbeatReceived(1_100L)
        sm.onHeartbeatReceived(1_600L)
        assertTrue(sm.isUp)

        assertTrue(sm.onStreamFailed())
        assertFalse(sm.isUp)
        assertFalse(sm.onTransportDisconnected())
    }
}
