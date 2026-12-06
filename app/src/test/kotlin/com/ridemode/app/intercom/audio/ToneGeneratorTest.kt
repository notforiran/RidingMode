package com.ridemode.app.intercom.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ToneGeneratorTest {

    @Test
    fun `connect and disconnect tones have exact durations, peak under 0_5, and start and end at zero`() {
        val connect = ToneGenerator.generate(IntercomTone.CONNECT)
        // 80ms + 10ms + 120ms = 210ms at 16 kHz = 3360 samples
        assertEquals(3360, connect.size)
        assertEquals(0, connect.first().toInt())
        assertEquals(0, connect.last().toInt())
        assertTrue(connect.maxOf { abs(it.toInt()) } <= 16384)

        val disconnect = ToneGenerator.generate(IntercomTone.DISCONNECT)
        // 110ms + 40ms + 110ms + 40ms + 220ms = 520ms at 16 kHz = 8320 samples
        assertEquals(8320, disconnect.size)
        assertEquals(0, disconnect.first().toInt())
        assertEquals(0, disconnect.last().toInt())
        assertTrue(disconnect.maxOf { abs(it.toInt()) } <= 16384)
    }

    @Test
    fun `tone segments match expected frequencies by zero crossings`() {
        assertEquals(988.0, measureFreqByZeroCrossings(ToneGenerator.sineSegment(988.0, 80)), 25.0)
        assertEquals(1318.0, measureFreqByZeroCrossings(ToneGenerator.sineSegment(1318.0, 120)), 25.0)
        assertEquals(1175.0, measureFreqByZeroCrossings(ToneGenerator.sineSegment(1175.0, 110)), 25.0)
        assertEquals(880.0, measureFreqByZeroCrossings(ToneGenerator.sineSegment(880.0, 110)), 25.0)
        assertEquals(587.0, measureFreqByZeroCrossings(ToneGenerator.sineSegment(587.0, 220)), 25.0)
    }

    private fun measureFreqByZeroCrossings(samples: ShortArray): Double {
        // Measure over steady-state interior (skip 8ms attack/release ramps = 128 samples).
        val start = 160
        val end = samples.size - 160
        var crossings = 0
        for (i in start + 1 until end) {
            val prev = samples[i - 1].toInt()
            val cur = samples[i].toInt()
            if ((prev <= 0 && cur > 0) || (prev >= 0 && cur < 0)) {
                crossings++
            }
        }
        val durationSec = (end - start).toDouble() / ToneGenerator.SAMPLE_RATE
        return crossings / (2.0 * durationSec)
    }
}
