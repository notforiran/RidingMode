package com.ridemode.app.intercom.net

import com.ridemode.app.intercom.security.PairingCrypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ControlProtocolTest {
    @Test
    fun roundTripAllMessageTypes() {
        val id = PairingCrypto.randomBytes(16)
        val nonce = PairingCrypto.randomBytes(16)
        val salt = PairingCrypto.randomBytes(16)
        val mac = PairingCrypto.randomBytes(32)

        val msgs = listOf(
            ControlMessage.HelloChallenge(false, id, "RiderA", nonce, salt),
            ControlMessage.HelloChallenge(true, id, "RiderB", nonce, ByteArray(0)),
            ControlMessage.ProofJ(false, id, "Joiner", nonce, mac),
            ControlMessage.ProofH(true, mac),
            ControlMessage.Reject(RejectReason.LOCKOUT_WAIT),
            ControlMessage.Heartbeat(42, true),
            ControlMessage.Ping(9, 123456789L),
            ControlMessage.Pong(9, 123456789L),
            ControlMessage.MuteState(true),
            ControlMessage.SessionEnd,
        )

        for (m in msgs) {
            val encoded = ControlProtocol.encode(m)
            val decoded = ControlProtocol.decode(encoded)
            assertEquals(m, decoded)
        }
    }

    @Test
    fun invalidPayloadsReturnNull() {
        assertNull(ControlProtocol.decode(ByteArray(0)))
        assertNull(ControlProtocol.decode(byteArrayOf(0x01, 'P'.code.toByte(), 1, 2)))
        assertNull(ControlProtocol.decode(byteArrayOf(0x7F, 1, 2)))
    }
}
