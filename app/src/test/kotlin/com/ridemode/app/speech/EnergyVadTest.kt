package com.ridemode.app.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class EnergyVadTest {

    @Test
    fun `vad detects speech above threshold and applies hangover`() {
        val vad = EnergyVad(rmsThreshold = 140.0, hangoverFrames = 2, snrMultiplier = 1.65)
        val silence = ShortArray(100) { 10 }
        val speech = ShortArray(100) { 400 }

        assertFalse(vad.isSpeech(silence))
        assertTrue(vad.isSpeech(speech))
        assertTrue(vad.isSpeech(silence)) // hangover 1
        assertTrue(vad.isSpeech(silence)) // hangover 2
        assertFalse(vad.isSpeech(silence)) // expired
        assertEquals(400, vad.peakAmplitude(speech))
    }

    @Test
    fun `adaptive noise floor ignores steady crowd chatter while accepting close-mic speech`() {
        val vad = EnergyVad(rmsThreshold = 140.0, hangoverFrames = 1, snrMultiplier = 1.65)
        // Simulate steady 450-RMS ambient chatter until noise floor adapts (~9s).
        val chatter = ShortArray(1600) { 450 }
        repeat(90) { vad.isSpeech(chatter) }
        vad.isSpeech(ShortArray(1600) { 400 }) // clear hangover

        // Distant chatter at ~450 RMS should now be ignored because noise floor adapted upward.
        assertFalse(vad.isSpeech(chatter))

        // Close-mic voice at 1500 RMS (> noiseFloor * 1.65) should still trigger immediately.
        val closeVoice = ShortArray(1600) { 1500 }
        assertTrue(vad.isSpeech(closeVoice))
    }

    @Test
    fun `high pass filter attenuates 35 Hz wind rumble more than 1000 Hz speech`() {
        val hpf = HighPassFilter()
        val lowFreq = ShortArray(1600) { i -> (sin(2.0 * PI * 35.0 * i / 16_000.0) * 2000).toInt().toShort() }
        val highFreq = ShortArray(1600) { i -> (sin(2.0 * PI * 1000.0 * i / 16_000.0) * 2000).toInt().toShort() }

        hpf.processInPlace(lowFreq)
        hpf.reset()
        hpf.processInPlace(highFreq)

        val vad = EnergyVad()
        val lowPeak = vad.peakAmplitude(lowFreq.copyOfRange(400, 1600))
        val highPeak = vad.peakAmplitude(highFreq.copyOfRange(400, 1600))
        assertTrue("Expected 1000 Hz ($highPeak) > 2x 35 Hz ($lowPeak)", highPeak > lowPeak * 2)
    }
}
