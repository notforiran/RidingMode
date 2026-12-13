package com.ridemode.app.intercom.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ToneGeneratorTest {

    @Test
    fun `connect disconnect and reconnect pulse tones have soft peaks and start and end at zero`() {
        val connect = ToneGenerator.generate(IntercomTone.CONNECT)
        // 75ms + 15ms + 130ms = 220ms at 16 kHz = 3520 samples
        assertEquals(3520, connect.size)
        assertEquals(0, connect.first().toInt())
        assertEquals(0, connect.last().toInt())
        assertTrue(connect.maxOf { abs(it.toInt()) } <= (0.25 * 32768).toInt())

        val disconnect = ToneGenerator.generate(IntercomTone.DISCONNECT)
        // 75ms + 25ms + 120ms = 220ms at 16 kHz = 3520 samples
        assertEquals(3520, disconnect.size)
        assertEquals(0, disconnect.first().toInt())
        assertEquals(0, disconnect.last().toInt())
        assertTrue(disconnect.maxOf { abs(it.toInt()) } <= (0.20 * 32768).toInt())

        val pulse = ToneGenerator.generate(IntercomTone.RECONNECT_PULSE)
        // 60ms at 16 kHz = 960 samples, ultra-gentle 0.10 full scale
        assertEquals(960, pulse.size)
        assertEquals(0, pulse.first().toInt())
        assertEquals(0, pulse.last().toInt())
        assertTrue(pulse.maxOf { abs(it.toInt()) } <= (0.12 * 32768).toInt())
    }

    @Test
    fun `tone segments match expected frequencies by zero crossings`() {
        assertEquals(523.25, measureFreqByZeroCrossings(ToneGenerator.sineSegment(523.25, 75)), 25.0)
        assertEquals(783.99, measureFreqByZeroCrossings(ToneGenerator.sineSegment(783.99, 130)), 25.0)
        assertEquals(587.33, measureFreqByZeroCrossings(ToneGenerator.sineSegment(587.33, 75)), 25.0)
        assertEquals(440.00, measureFreqByZeroCrossings(ToneGenerator.sineSegment(440.00, 120)), 25.0)
    }

    private fun measureFreqByZeroCrossings(samples: ShortArray): Double {
        // Measure over steady-state interior (skip 12ms attack/release ramps = 192 samples).
        val start = 200
        val end = samples.size - 200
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
