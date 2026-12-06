package com.ridemode.app.intercom.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class FrameCodecTest {

    @Test
    fun `round-trip normal and muted frames`() {
        val wire = FrameCodec.encode(seq = 42L, muted = false, opusPayload = byteArrayOf(10, 20, 30))
        val decoded = FrameCodec.decode(wire)
        assertEquals(42L, decoded.seq)
        assertEquals(false, decoded.muted)
        assertEquals(listOf<Byte>(10, 20, 30), decoded.opusPayload.toList())

        val mutedWire = FrameCodec.encode(seq = 43L, muted = true, opusPayload = byteArrayOf(1, 2))
        val mutedDecoded = FrameCodec.decode(mutedWire)
        assertEquals(43L, mutedDecoded.seq)
        assertEquals(true, mutedDecoded.muted)
        assertEquals(0, mutedDecoded.opusPayload.size)
    }

    @Test
    fun `stream reader reads consecutive records cleanly`() {
        val a = FrameCodec.encode(1L, false, byteArrayOf(5, 6))
        val b = FrameCodec.encode(2L, true, ByteArray(0))
        val stream = ByteArrayInputStream(a + b)

        assertEquals(1L, FrameCodec.readFromStream(stream)?.seq)
        assertEquals(2L, FrameCodec.readFromStream(stream)?.seq)
        assertNull(FrameCodec.readFromStream(stream))
    }

    @Test(expected = FrameFormatException::class)
    fun `corrupt truncated header is rejected`() {
        FrameCodec.decode(byteArrayOf(1, 2, 3))
    }

    @Test(expected = FrameFormatException::class)
    fun `oversized frame length is rejected`() {
        val bad = byteArrayOf(0x0F, 0x00, 0x00, 0, 0, 0, 1) // length = 3840 > 1024
        FrameCodec.decode(bad)
    }

    @Test(expected = FrameFormatException::class)
    fun `muted frame with non-zero payload is rejected`() {
        val bad = byteArrayOf(0x00, 0x02, 0x01, 0, 0, 0, 1, 9, 9)
        FrameCodec.decode(bad)
    }
}
