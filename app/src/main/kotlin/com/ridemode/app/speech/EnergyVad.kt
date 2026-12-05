package com.ridemode.app.speech

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Lightweight RMS energy Voice Activity Detector with hangover frames to save CPU on idle listening.
 */
class EnergyVad(
    private val rmsThreshold: Double = 320.0,
    private val hangoverFrames: Int = 6,
) {
    private var remainingHangover = 0

    fun isSpeech(pcm: ShortArray, length: Int = pcm.size): Boolean {
        if (length <= 0) return false
        var sumSq = 0.0
        for (i in 0 until length) {
            val s = pcm[i].toDouble()
            sumSq += s * s
        }
        val rms = sqrt(sumSq / length)
        return if (rms >= rmsThreshold) {
            remainingHangover = hangoverFrames
            true
        } else if (remainingHangover > 0) {
            remainingHangover--
            true
        } else {
            false
        }
    }

    fun peakAmplitude(pcm: ShortArray, length: Int = pcm.size): Int {
        var peak = 0
        for (i in 0 until length) {
            val a = abs(pcm[i].toInt())
            if (a > peak) peak = a
        }
        return peak
    }

    fun reset() {
        remainingHangover = 0
    }
}
