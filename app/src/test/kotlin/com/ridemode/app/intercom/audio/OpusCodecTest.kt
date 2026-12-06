package com.ridemode.app.intercom.audio

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OpusCodecTest {
    @Test
    fun encodeDecodeRoundTripAndPlc() {
        val codec = ConcentusOpusCodec()
        val pcm = ShortArray(ConcentusOpusCodec.FRAME_SAMPLES) { idx ->
            (sin(2.0 * PI * 440.0 * idx / ConcentusOpusCodec.SAMPLE_RATE) * 12000.0).toInt().toShort()
        }
        val encoded = codec.encode(pcm)
        assertTrue("Encoded frame should be non-empty", encoded.isNotEmpty())
        assertTrue("24 kbps 20 ms CBR packet should stay near ~60 bytes", encoded.size in 30..120)

        val decoded = codec.decode(encoded)
        assertEquals(ConcentusOpusCodec.FRAME_SAMPLES, decoded.size)

        val plc = codec.decodePlc()
        assertEquals(ConcentusOpusCodec.FRAME_SAMPLES, plc.size)

        codec.reset()
        codec.release()
    }
}
