package com.ridemode.app.intercom.audio

import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class AudioFrame(
    val seq: Long,
    val muted: Boolean,
    val opusPayload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AudioFrame) return false
        return seq == other.seq && muted == other.muted && opusPayload.contentEquals(other.opusPayload)
    }

    override fun hashCode(): Int {
        var result = seq.hashCode()
        result = 31 * result + muted.hashCode()
        result = 31 * result + opusPayload.contentHashCode()
        return result
    }
}

class FrameFormatException(message: String) : Exception(message)

/**
 * Wire format (§8.4): [u16 length][u8 flags][u32 seq][Opus payload].
 * flags bit0 = muted (payload must be empty).
 */
object FrameCodec {
    const val HEADER_BYTES = 7
    const val MAX_PAYLOAD_BYTES = 1024
    const val FLAG_MUTED = 0x01

    fun encode(seq: Long, muted: Boolean, opusPayload: ByteArray): ByteArray {
        val payload = if (muted) ByteArray(0) else opusPayload
        require(payload.size <= MAX_PAYLOAD_BYTES) { "Payload exceeds max size: ${payload.size}" }
        val buf = ByteBuffer.allocate(HEADER_BYTES + payload.size).order(ByteOrder.BIG_ENDIAN)
        buf.putShort(payload.size.toShort())
        buf.put((if (muted) FLAG_MUTED else 0).toByte())
        buf.putInt((seq and 0xFFFF_FFFFL).toInt())
        if (payload.isNotEmpty()) buf.put(payload)
        return buf.array()
    }

    fun decode(bytes: ByteArray): AudioFrame {
        if (bytes.size < HEADER_BYTES) throw FrameFormatException("Short frame header: ${bytes.size}")
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val length = buf.short.toInt() and 0xFFFF
        val flags = buf.get().toInt() and 0xFF
        val seq = buf.int.toLong() and 0xFFFF_FFFFL
        val muted = (flags and FLAG_MUTED) != 0
        if (length > MAX_PAYLOAD_BYTES) throw FrameFormatException("Oversized frame: $length")
        if (muted && length != 0) throw FrameFormatException("Muted frame must have zero payload")
        if (!muted && length == 0) throw FrameFormatException("Unmuted frame has empty payload")
        if (bytes.size != HEADER_BYTES + length) {
            throw FrameFormatException("Frame length mismatch: expected=${HEADER_BYTES + length} actual=${bytes.size}")
        }
        val payload = ByteArray(length)
        if (length > 0) buf.get(payload)
        return AudioFrame(seq = seq, muted = muted, opusPayload = payload)
    }

    /** Reads one strict record from a continuous stream; returns null on clean EOF. */
    fun readFromStream(input: InputStream): AudioFrame? {
        val header = ByteArray(HEADER_BYTES)
        val firstRead = input.read(header, 0, 1)
        if (firstRead < 0) return null
        readFully(input, header, 1, HEADER_BYTES - 1)

        val hBuf = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        val length = hBuf.short.toInt() and 0xFFFF
        val flags = hBuf.get().toInt() and 0xFF
        val seq = hBuf.int.toLong() and 0xFFFF_FFFFL
        val muted = (flags and FLAG_MUTED) != 0

        if (length > MAX_PAYLOAD_BYTES) throw FrameFormatException("Oversized stream frame: $length")
        if (muted && length != 0) throw FrameFormatException("Muted frame must have zero payload")
        if (!muted && length == 0) throw FrameFormatException("Unmuted frame has empty payload")

        val payload = ByteArray(length)
        if (length > 0) readFully(input, payload, 0, length)
        return AudioFrame(seq = seq, muted = muted, opusPayload = payload)
    }

    private fun readFully(input: InputStream, dest: ByteArray, offset: Int, len: Int) {
        var remaining = len
        var pos = offset
        while (remaining > 0) {
            val n = input.read(dest, pos, remaining)
            if (n < 0) throw EOFException("Truncated frame stream")
            pos += n
            remaining -= n
        }
    }
}
