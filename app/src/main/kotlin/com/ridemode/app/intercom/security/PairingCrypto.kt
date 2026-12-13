package com.ridemode.app.intercom.security

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

sealed class EndpointAdvertisingPayload {
    data class Visible(val displayName: String) : EndpointAdvertisingPayload()
    data class Reconnect(val token: ByteArray) : EndpointAdvertisingPayload() {
        override fun equals(other: Any?): Boolean = other is Reconnect && token.contentEquals(other.token)
        override fun hashCode(): Int = token.contentHashCode()
    }
    data class Standby(
        val displayName: String,
        val acceptingNewPairs: Boolean,
        val tokens: List<ByteArray>,
    ) : EndpointAdvertisingPayload()
}

/**
 * Cryptographic primitives for Rider Intercom (§2.3, §5).
 * No secrets or keys are ever logged. All temporary key material should be wiped after use.
 */
object PairingCrypto {
    const val ENDPOINT_VERSION: Byte = 1
    const val ENDPOINT_VERSION_V2: Byte = 2
    const val FLAG_RECONNECT: Byte = 0x00
    const val FLAG_VISIBLE: Byte = 0x01
    const val MAX_ADVERTISED_TOKENS = 10

    const val DEVICE_ID_BYTES = 16
    const val NONCE_BYTES = 16
    const val SALT_BYTES = 16
    const val KEY_BYTES = 32
    const val TOKEN_BYTES = 8
    const val RECONNECT_BUCKET_MS = 300_000L
    const val PBKDF2_ITERATIONS = 120_000

    private val rng = SecureRandom()

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { rng.nextBytes(it) }

    fun generateDeviceIdHex(): String = bytesToHex(randomBytes(DEVICE_ID_BYTES))

    fun defaultDisplayName(deviceIdHex: String): String =
        "Rider-" + deviceIdHex.takeLast(4).uppercase()

    fun bytesToHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append("0123456789abcdef"[v ushr 4])
            append("0123456789abcdef"[v and 0x0F])
        }
    }

    fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Invalid hex length" }
        return ByteArray(hex.length / 2) { idx ->
            val hi = Character.digit(hex[idx * 2], 16)
            val lo = Character.digit(hex[idx * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character" }
            ((hi shl 4) or lo).toByte()
        }
    }

    fun compareHexIds(aHex: String, bHex: String): Int =
        aHex.lowercase().compareTo(bHex.lowercase())

    fun isInitiator(localIdHex: String, peerIdHex: String): Boolean =
        compareHexIds(localIdHex, peerIdHex) < 0

    fun encodeVisibleEndpointInfo(displayName: String): ByteArray {
        val cleanBytes = displayName.trim().ifEmpty { "Rider" }.take(16).toByteArray(Charsets.UTF_8)
        return ByteArray(2 + cleanBytes.size).apply {
            this[0] = ENDPOINT_VERSION
            this[1] = FLAG_VISIBLE
            cleanBytes.copyInto(this, destinationOffset = 2)
        }
    }

    fun encodeReconnectEndpointInfo(pairKey: ByteArray, nowMs: Long = System.currentTimeMillis()): ByteArray {
        val bucket = Math.floorDiv(nowMs, RECONNECT_BUCKET_MS)
        val token = computeAdvToken(pairKey, bucket)
        return ByteArray(2 + TOKEN_BYTES).apply {
            this[0] = ENDPOINT_VERSION
            this[1] = FLAG_RECONNECT
            token.copyInto(this, destinationOffset = 2)
        }
    }

    fun encodeStandbyEndpointInfo(
        displayName: String,
        pairKeys: List<ByteArray>,
        acceptingNewPairs: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
    ): ByteArray {
        val cleanBytes = displayName.trim().ifEmpty { "Rider" }.take(16).toByteArray(Charsets.UTF_8)
        val bucket = Math.floorDiv(nowMs, RECONNECT_BUCKET_MS)
        val count = pairKeys.size.coerceAtMost(MAX_ADVERTISED_TOKENS)
        val out = ByteArray(4 + cleanBytes.size + count * TOKEN_BYTES)
        var pos = 0
        out[pos++] = ENDPOINT_VERSION_V2
        out[pos++] = if (acceptingNewPairs) FLAG_VISIBLE else FLAG_RECONNECT
        out[pos++] = cleanBytes.size.toByte()
        cleanBytes.copyInto(out, destinationOffset = pos)
        pos += cleanBytes.size
        out[pos++] = count.toByte()
        for (i in 0 until count) {
            val token = computeAdvToken(pairKeys[i], bucket)
            token.copyInto(out, destinationOffset = pos)
            pos += TOKEN_BYTES
        }
        return out
    }

    fun decodeEndpointInfo(bytes: ByteArray): EndpointAdvertisingPayload? {
        if (bytes.size < 2) return null
        return when (bytes[0]) {
            ENDPOINT_VERSION -> {
                val isVisible = (bytes[1].toInt() and 0x01) != 0
                if (isVisible) {
                    val name = String(bytes, 2, bytes.size - 2, Charsets.UTF_8).trim().ifEmpty { "Rider" }.take(16)
                    EndpointAdvertisingPayload.Visible(name)
                } else {
                    if (bytes.size != 2 + TOKEN_BYTES) return null
                    EndpointAdvertisingPayload.Reconnect(bytes.copyOfRange(2, bytes.size))
                }
            }
            ENDPOINT_VERSION_V2 -> {
                if (bytes.size < 4) return null
                val acceptingNew = (bytes[1].toInt() and 0x01) != 0
                val nameLen = bytes[2].toInt() and 0xFF
                if (nameLen > 32 || 4 + nameLen > bytes.size) return null
                val name = if (nameLen == 0) "Rider" else {
                    String(bytes, 3, nameLen, Charsets.UTF_8).trim().ifEmpty { "Rider" }.take(16)
                }
                val tokenCount = bytes[3 + nameLen].toInt() and 0xFF
                val expectedTotal = 4 + nameLen + tokenCount * TOKEN_BYTES
                if (bytes.size != expectedTotal) return null
                val tokens = ArrayList<ByteArray>(tokenCount)
                var offset = 4 + nameLen
                for (i in 0 until tokenCount) {
                    tokens.add(bytes.copyOfRange(offset, offset + TOKEN_BYTES))
                    offset += TOKEN_BYTES
                }
                EndpointAdvertisingPayload.Standby(name, acceptingNew, tokens)
            }
            else -> null
        }
    }

    fun computeAdvToken(pairKey: ByteArray, bucket: Long): ByteArray {
        val data = ByteBuffer.allocate(3 + Long.SIZE_BYTES)
            .put("adv".toByteArray(Charsets.US_ASCII))
            .putLong(bucket)
            .array()
        return hmacSha256(pairKey, data).copyOf(TOKEN_BYTES)
    }

    fun matchesAdvToken(
        pairKey: ByteArray,
        token: ByteArray,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        if (token.size != TOKEN_BYTES) return false
        val currentBucket = Math.floorDiv(nowMs, RECONNECT_BUCKET_MS)
        var matched = false
        for (offset in -1L..1L) {
            val expected = computeAdvToken(pairKey, currentBucket + offset)
            if (constantTimeEquals(expected, token)) {
                matched = true
            }
        }
        return matched
    }

    fun derivePasswordKey(password: CharArray, salt: ByteArray): ByteArray {
        require(salt.size == SALT_BYTES) { "Expected $SALT_BYTES-byte salt" }
        val spec = PBEKeySpec(password, salt, PBKDF2_ITERATIONS, KEY_BYTES * 8)
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    fun computePairProofJ(
        k0: ByteArray,
        joinerId: ByteArray,
        hostId: ByteArray,
        joinerNonce: ByteArray,
        hostNonce: ByteArray,
        authBind: ByteArray,
    ): ByteArray {
        val data = concat("P-J".toByteArray(Charsets.US_ASCII), joinerId, hostId, joinerNonce, hostNonce, authBind)
        return hmacSha256(k0, data)
    }

    fun computePairProofH(
        k0: ByteArray,
        hostId: ByteArray,
        joinerId: ByteArray,
        hostNonce: ByteArray,
        joinerNonce: ByteArray,
        authBind: ByteArray,
    ): ByteArray {
        val data = concat("P-H".toByteArray(Charsets.US_ASCII), hostId, joinerId, hostNonce, joinerNonce, authBind)
        return hmacSha256(k0, data)
    }

    /** HKDF-SHA256 derivation of the 32-byte permanent [pairKey] from temporary [k0]. */
    fun derivePermanentPairKey(
        k0: ByteArray,
        joinerId: ByteArray,
        hostId: ByteArray,
        joinerNonce: ByteArray,
        hostNonce: ByteArray,
        authBind: ByteArray,
    ): ByteArray {
        val salt = concat(joinerNonce, hostNonce)
        val prk = hmacSha256(salt, k0)
        return try {
            val info = concat(
                "pairKey".toByteArray(Charsets.US_ASCII),
                joinerId,
                hostId,
                authBind,
                byteArrayOf(0x01),
            )
            hmacSha256(prk, info)
        } finally {
            wipe(prk)
        }
    }

    fun computeReconnectProofInit(
        pairKey: ByteArray,
        initId: ByteArray,
        respId: ByteArray,
        initNonce: ByteArray,
        respNonce: ByteArray,
        authBind: ByteArray,
    ): ByteArray {
        val data = concat("R-I".toByteArray(Charsets.US_ASCII), initId, respId, initNonce, respNonce, authBind)
        return hmacSha256(pairKey, data)
    }

    fun computeReconnectProofResp(
        pairKey: ByteArray,
        respId: ByteArray,
        initId: ByteArray,
        respNonce: ByteArray,
        initNonce: ByteArray,
        authBind: ByteArray,
    ): ByteArray {
        val data = concat("R-R".toByteArray(Charsets.US_ASCII), respId, initId, respNonce, initNonce, authBind)
        return hmacSha256(pairKey, data)
    }

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun wipe(vararg arrays: ByteArray?) {
        for (arr in arrays) {
            arr?.fill(0)
        }
    }

    fun wipeChars(chars: CharArray?) {
        chars?.fill('\u0000')
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val total = parts.sumOf { it.size }
        val out = ByteArray(total)
        var pos = 0
        for (p in parts) {
            p.copyInto(out, destinationOffset = pos)
            pos += p.size
        }
        return out
    }
}
