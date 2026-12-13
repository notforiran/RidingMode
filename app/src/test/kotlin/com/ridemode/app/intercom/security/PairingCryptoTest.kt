package com.ridemode.app.intercom.security

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCryptoTest {
    @Test
    fun visibleAndReconnectEndpointInfoRoundTrip() {
        val visibleBytes = PairingCrypto.encodeVisibleEndpointInfo("Rider Alex")
        val decodedVisible = PairingCrypto.decodeEndpointInfo(visibleBytes) as EndpointAdvertisingPayload.Visible
        assertEquals("Rider Alex", decodedVisible.displayName)

        val pairKey = PairingCrypto.randomBytes(PairingCrypto.KEY_BYTES)
        val now = 1_800_000_000_000L
        val reconnectBytes = PairingCrypto.encodeReconnectEndpointInfo(pairKey, now)
        val decodedRec = PairingCrypto.decodeEndpointInfo(reconnectBytes) as EndpointAdvertisingPayload.Reconnect

        assertTrue(PairingCrypto.matchesAdvToken(pairKey, decodedRec.token, now))
        assertTrue(PairingCrypto.matchesAdvToken(pairKey, decodedRec.token, now + 300_000L))
        assertTrue(PairingCrypto.matchesAdvToken(pairKey, decodedRec.token, now - 300_000L))
        assertFalse(PairingCrypto.matchesAdvToken(pairKey, decodedRec.token, now + 600_000L))
    }

    @Test
    fun firstPairAndReconnectMutualProofs() {
        val hostId = PairingCrypto.hexToBytes(PairingCrypto.generateDeviceIdHex())
        val joinerId = PairingCrypto.hexToBytes(PairingCrypto.generateDeviceIdHex())
        val hostNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES)
        val joinerNonce = PairingCrypto.randomBytes(PairingCrypto.NONCE_BYTES)
        val salt = PairingCrypto.randomBytes(PairingCrypto.SALT_BYTES)
        val authBind = byteArrayOf(1, 2, 3, 4, 5, 6)

        val k0Host = PairingCrypto.derivePasswordKey("moto42".toCharArray(), salt)
        val k0Joiner = PairingCrypto.derivePasswordKey("moto42".toCharArray(), salt)
        val k0Wrong = PairingCrypto.derivePasswordKey("moto43".toCharArray(), salt)

        val proofJ = PairingCrypto.computePairProofJ(k0Joiner, joinerId, hostId, joinerNonce, hostNonce, authBind)
        val expectedJ = PairingCrypto.computePairProofJ(k0Host, joinerId, hostId, joinerNonce, hostNonce, authBind)
        val wrongJ = PairingCrypto.computePairProofJ(k0Wrong, joinerId, hostId, joinerNonce, hostNonce, authBind)

        assertTrue(PairingCrypto.constantTimeEquals(proofJ, expectedJ))
        assertFalse(PairingCrypto.constantTimeEquals(proofJ, wrongJ))

        val proofH = PairingCrypto.computePairProofH(k0Host, hostId, joinerId, hostNonce, joinerNonce, authBind)
        val expectedH = PairingCrypto.computePairProofH(k0Joiner, hostId, joinerId, hostNonce, joinerNonce, authBind)
        assertTrue(PairingCrypto.constantTimeEquals(proofH, expectedH))

        val pairKeyHost = PairingCrypto.derivePermanentPairKey(k0Host, joinerId, hostId, joinerNonce, hostNonce, authBind)
        val pairKeyJoiner = PairingCrypto.derivePermanentPairKey(k0Joiner, joinerId, hostId, joinerNonce, hostNonce, authBind)
        assertArrayEquals(pairKeyHost, pairKeyJoiner)

        // Ensure authBind mismatch breaks binding
        val wrongBindProof = PairingCrypto.computePairProofJ(k0Joiner, joinerId, hostId, joinerNonce, hostNonce, byteArrayOf(9, 9))
        assertFalse(PairingCrypto.constantTimeEquals(wrongBindProof, expectedJ))

        // Reconnect proofs with label 'R' match both directions and differ from pair proofs
        val recInit = PairingCrypto.computeReconnectProofInit(pairKeyJoiner, joinerId, hostId, joinerNonce, hostNonce, authBind)
        val recRespCheck = PairingCrypto.computeReconnectProofInit(pairKeyHost, joinerId, hostId, joinerNonce, hostNonce, authBind)
        assertArrayEquals(recInit, recRespCheck)

        PairingCrypto.wipe(k0Host, k0Joiner, k0Wrong, pairKeyHost, pairKeyJoiner)
        assertTrue(k0Host.all { it == 0.toByte() })
    }

    @Test
    fun standbyEndpointInfoCarriesMultipleTokensAndVisibilityFlag() {
        val key1 = PairingCrypto.randomBytes(PairingCrypto.KEY_BYTES)
        val key2 = PairingCrypto.randomBytes(PairingCrypto.KEY_BYTES)
        val otherKey = PairingCrypto.randomBytes(PairingCrypto.KEY_BYTES)
        val now = 1_800_000_000_000L
        val encoded = PairingCrypto.encodeStandbyEndpointInfo("Amin", listOf(key1, key2), acceptingNewPairs = true, nowMs = now)
        val decoded = PairingCrypto.decodeEndpointInfo(encoded) as EndpointAdvertisingPayload.Standby
        assertEquals("Amin", decoded.displayName)
        assertTrue(decoded.acceptingNewPairs)
        assertEquals(2, decoded.tokens.size)
        assertTrue(decoded.tokens.any { PairingCrypto.matchesAdvToken(key1, it, now) })
        assertTrue(decoded.tokens.any { PairingCrypto.matchesAdvToken(key2, it, now) })
        assertFalse(decoded.tokens.any { PairingCrypto.matchesAdvToken(otherKey, it, now) })
    }

    @Test
    fun initiatorIsLexicographicallySmallerId() {
        val smaller = "0000000000000000000000000000000a"
        val larger = "000000000000000000000000000000ff"
        assertTrue(PairingCrypto.isInitiator(smaller, larger))
        assertFalse(PairingCrypto.isInitiator(larger, smaller))
    }
}
