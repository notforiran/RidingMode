package com.ridemode.app.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnergyVadTest {

    @Test
    fun `vad detects speech above threshold and applies hangover`() {
        val vad = EnergyVad(rmsThreshold = 300.0, hangoverFrames = 2)
        val silence = ShortArray(100) { 10 }
        val speech = ShortArray(100) { 1000 }

        assertFalse(vad.isSpeech(silence))
        assertTrue(vad.isSpeech(speech))
        assertTrue(vad.isSpeech(silence)) // hangover 1
        assertTrue(vad.isSpeech(silence)) // hangover 2
        assertFalse(vad.isSpeech(silence)) // expired
        assertEquals(1000, vad.peakAmplitude(speech))
    }
}
