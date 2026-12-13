package com.ridemode.app.intercom.net

import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class RejectReason(val code: Byte) {
    WRONG_PASSWORD(1),
    LOCKOUT_WAIT(2),
    MAX_ATTEMPTS(3),
    UNKNOWN_PEER(4),
    BAD_PROOF(5),
    BUSY(6);

    companion object {
        fun fromCode(code: Byte): RejectReason? = entries.firstOrNull { it.code == code }
    }
}

sealed class ControlMessage {
    data class HelloChallenge(
        val isReconnect: Boolean,
        val senderId: ByteArray,
        val senderName: String,
        val nonce: ByteArray,
        val salt: ByteArray,
    ) : ControlMessage() {
        override fun equals(other: Any?): Boolean =
            other is HelloChallenge &&
                isReconnect == other.isReconnect &&
                senderId.contentEquals(other.senderId) &&
                senderName == other.senderName &&
                nonce.contentEquals(other.nonce) &&
                salt.contentEquals(other.salt)

        override fun hashCode(): Int {
            var res = isReconnect.hashCode()
            res = 31 * res + senderId.contentHashCode()
            res = 31 * res + senderName.hashCode()
            res = 31 * res + nonce.contentHashCode()
            res = 31 * res + salt.contentHashCode()
            return res
        }
    }

    data class ProofJ(
        val isReconnect: Boolean,
        val senderId: ByteArray,
        val senderName: String,
        val nonce: ByteArray,
        val mac: ByteArray,
    ) : ControlMessage() {
        override fun equals(other: Any?): Boolean =
            other is ProofJ &&
                isReconnect == other.isReconnect &&
                senderId.contentEquals(other.senderId) &&
                senderName == other.senderName &&
                nonce.contentEquals(other.nonce) &&
                mac.contentEquals(other.mac)

        override fun hashCode(): Int {
            var res = isReconnect.hashCode()
            res = 31 * res + senderId.contentHashCode()
            res = 31 * res + senderName.hashCode()
            res = 31 * res + nonce.contentHashCode()
            res = 31 * res + mac.contentHashCode()
            return res
        }
    }

    data class ProofH(
        val isReconnect: Boolean,
        val mac: ByteArray,
    ) : ControlMessage() {
        override fun equals(other: Any?): Boolean =
            other is ProofH && isReconnect == other.isReconnect && mac.contentEquals(other.mac)

        override fun hashCode(): Int = 31 * isReconnect.hashCode() + mac.contentHashCode()
    }

    data class Reject(val reason: RejectReason) : ControlMessage()
    data class Heartbeat(val seq: Int, val muted: Boolean) : ControlMessage()
    data class Ping(val seq: Int, val sentMonoMs: Long) : ControlMessage()
    data class Pong(val seq: Int, val echoMonoMs: Long) : ControlMessage()
    data class MuteState(val muted: Boolean) : ControlMessage()
    data object SessionEnd : ControlMessage()
}

/**
 * Compact binary framing for the Nearby control channel (`Payload.fromBytes`).
 */
object ControlProtocol {
    private const val TAG_HELLO: Byte = 0x01
    private const val TAG_PROOF_J: Byte = 0x02
    private const val TAG_PROOF_H: Byte = 0x03
    private const val TAG_REJECT: Byte = 0x04
    private const val TAG_HB: Byte = 0x10
    private const val TAG_PING: Byte = 0x11
    private const val TAG_PONG: Byte = 0x12
    private const val TAG_MUTE: Byte = 0x13
    private const val TAG_SESSION_END: Byte = 0x14

    private const val MODE_PAIR: Byte = 'P'.code.toByte()
    private const val MODE_RECONNECT: Byte = 'R'.code.toByte()
    private const val ID_LEN = 16
    private const val NONCE_LEN = 16
    private const val MAC_LEN = 32

    fun encode(msg: ControlMessage): ByteArray = when (msg) {
        is ControlMessage.HelloChallenge -> {
            require(msg.senderId.size == ID_LEN && msg.nonce.size == NONCE_LEN && msg.salt.size <= 64)
            val nameBytes = msg.senderName.take(16).toByteArray(Charsets.UTF_8)
            val buf = ByteBuffer.allocate(1 + 1 + ID_LEN + 1 + nameBytes.size + NONCE_LEN + 1 + msg.salt.size)
                .order(ByteOrder.BIG_ENDIAN)
            buf.put(TAG_HELLO)
            buf.put(if (msg.isReconnect) MODE_RECONNECT else MODE_PAIR)
            buf.put(msg.senderId)
            buf.put(nameBytes.size.toByte())
            buf.put(nameBytes)
            buf.put(msg.nonce)
            buf.put(msg.salt.size.toByte())
            buf.put(msg.salt)
            buf.array()
        }
        is ControlMessage.ProofJ -> {
            require(msg.senderId.size == ID_LEN && msg.nonce.size == NONCE_LEN && msg.mac.size == MAC_LEN)
            val nameBytes = msg.senderName.take(16).toByteArray(Charsets.UTF_8)
            val buf = ByteBuffer.allocate(1 + 1 + ID_LEN + 1 + nameBytes.size + NONCE_LEN + MAC_LEN)
                .order(ByteOrder.BIG_ENDIAN)
            buf.put(TAG_PROOF_J)
            buf.put(if (msg.isReconnect) MODE_RECONNECT else MODE_PAIR)
            buf.put(msg.senderId)
            buf.put(nameBytes.size.toByte())
            buf.put(nameBytes)
            buf.put(msg.nonce)
            buf.put(msg.mac)
            buf.array()
        }
        is ControlMessage.ProofH -> {
            require(msg.mac.size == MAC_LEN)
            ByteBuffer.allocate(1 + 1 + MAC_LEN).order(ByteOrder.BIG_ENDIAN)
                .put(TAG_PROOF_H)
                .put(if (msg.isReconnect) MODE_RECONNECT else MODE_PAIR)
                .put(msg.mac)
                .array()
        }
        is ControlMessage.Reject -> byteArrayOf(TAG_REJECT, msg.reason.code)
        is ControlMessage.Heartbeat -> ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
            .put(TAG_HB)
            .putInt(msg.seq)
            .put(if (msg.muted) 1 else 0)
            .array()
        is ControlMessage.Ping -> ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            .put(TAG_PING)
            .putInt(msg.seq)
            .putLong(msg.sentMonoMs)
            .array()
        is ControlMessage.Pong -> ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            .put(TAG_PONG)
            .putInt(msg.seq)
            .putLong(msg.echoMonoMs)
            .array()
        is ControlMessage.MuteState -> byteArrayOf(TAG_MUTE, if (msg.muted) 1 else 0)
        ControlMessage.SessionEnd -> byteArrayOf(TAG_SESSION_END)
    }

    fun decode(bytes: ByteArray): ControlMessage? {
        if (bytes.isEmpty()) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        return when (buf.get()) {
            TAG_HELLO -> {
                if (buf.remaining() < 1 + ID_LEN + 1 + NONCE_LEN + 1) return null
                val isReconnect = parseMode(buf.get()) ?: return null
                val id = ByteArray(ID_LEN).also { buf.get(it) }
                val nameLen = buf.get().toInt() and 0xFF
                if (buf.remaining() < nameLen + NONCE_LEN + 1) return null
                val nameBytes = ByteArray(nameLen).also { buf.get(it) }
                val nonce = ByteArray(NONCE_LEN).also { buf.get(it) }
                val saltLen = buf.get().toInt() and 0xFF
                if (buf.remaining() != saltLen) return null
                val salt = ByteArray(saltLen).also { buf.get(it) }
                ControlMessage.HelloChallenge(isReconnect, id, String(nameBytes, Charsets.UTF_8), nonce, salt)
            }
            TAG_PROOF_J -> {
                if (buf.remaining() < 1 + ID_LEN + 1 + NONCE_LEN + MAC_LEN) return null
                val isReconnect = parseMode(buf.get()) ?: return null
                val id = ByteArray(ID_LEN).also { buf.get(it) }
                val nameLen = buf.get().toInt() and 0xFF
                if (buf.remaining() != nameLen + NONCE_LEN + MAC_LEN) return null
                val nameBytes = ByteArray(nameLen).also { buf.get(it) }
                val nonce = ByteArray(NONCE_LEN).also { buf.get(it) }
                val mac = ByteArray(MAC_LEN).also { buf.get(it) }
                ControlMessage.ProofJ(isReconnect, id, String(nameBytes, Charsets.UTF_8), nonce, mac)
            }
            TAG_PROOF_H -> {
                if (buf.remaining() != 1 + MAC_LEN) return null
                val isReconnect = parseMode(buf.get()) ?: return null
                val mac = ByteArray(MAC_LEN).also { buf.get(it) }
                ControlMessage.ProofH(isReconnect, mac)
            }
            TAG_REJECT -> {
                if (buf.remaining() != 1) return null
                val reason = RejectReason.fromCode(buf.get()) ?: return null
                ControlMessage.Reject(reason)
            }
            TAG_HB -> {
                if (buf.remaining() != 5) return null
                ControlMessage.Heartbeat(buf.int, buf.get() != 0.toByte())
            }
            TAG_PING -> {
                if (buf.remaining() != 12) return null
                ControlMessage.Ping(buf.int, buf.long)
            }
            TAG_PONG -> {
                if (buf.remaining() != 12) return null
                ControlMessage.Pong(buf.int, buf.long)
            }
            TAG_MUTE -> {
                if (buf.remaining() != 1) return null
                ControlMessage.MuteState(buf.get() != 0.toByte())
            }
            TAG_SESSION_END -> {
                if (buf.remaining() != 0) return null
                ControlMessage.SessionEnd
            }
            else -> null
        }
    }

    private fun parseMode(b: Byte): Boolean? = when (b) {
        MODE_PAIR -> false
        MODE_RECONNECT -> true
        else -> null
    }
}
