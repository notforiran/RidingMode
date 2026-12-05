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
        val vad = EnergyVad(rmsThreshold = 420.0, hangoverFrames = 2, snrMultiplier = 2.0)
        val silence = ShortArray(100) { 10 }
        val speech = ShortArray(100) { 1200 }

        assertFalse(vad.isSpeech(silence))
        assertTrue(vad.isSpeech(speech))
        assertTrue(vad.isSpeech(silence)) // hangover 1
        assertTrue(vad.isSpeech(silence)) // hangover 2
        assertFalse(vad.isSpeech(silence)) // expired
        assertEquals(1200, vad.peakAmplitude(speech))
    }

    @Test
    fun `adaptive noise floor ignores steady crowd chatter while accepting close-mic speech`() {
        val vad = EnergyVad(rmsThreshold = 420.0, hangoverFrames = 1, snrMultiplier = 2.2)
        // Simulate steady 700-RMS ambient chatter over several frames.
        val chatter = ShortArray(1600) { 700 }
        repeat(45) { vad.isSpeech(chatter) }
        vad.isSpeech(ShortArray(1600) { 650 }) // settles non-speech

        // Distant chatter at ~700 RMS should now be ignored because noise floor adapted upward.
        assertFalse(vad.isSpeech(chatter))

        // Close-mic voice at 2500 RMS (> noiseFloor * 2.2) should still trigger immediately.
        val closeVoice = ShortArray(1600) { 2500 }
        assertTrue(vad.isSpeech(closeVoice))
    }

    @Test
    fun `high pass filter attenuates 60 Hz rumble more than 1000 Hz speech`() {
        val hpf = HighPassFilter()
        val lowFreq = ShortArray(1600) { i -> (sin(2.0 * PI * 60.0 * i / 16_000.0) * 2000).toInt().toShort() }
        val highFreq = ShortArray(1600) { i -> (sin(2.0 * PI * 1000.0 * i / 16_000.0) * 2000).toInt().toShort() }

        hpf.processInPlace(lowFreq)
        hpf.reset()
        hpf.processInPlace(highFreq)

        val vad = EnergyVad()
        val lowPeak = vad.peakAmplitude(lowFreq.copyOfRange(400, 1600))
        val highPeak = vad.peakAmplitude(highFreq.copyOfRange(400, 1600))
        assertTrue("Expected 1000 Hz ($highPeak) >> 60 Hz ($lowPeak)", highPeak > lowPeak * 3)
    }
}
