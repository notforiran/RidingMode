package com.ridemode.app.speech

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Adaptive Noise-Floor Voice Activity Detector.
 * Tracks ambient background noise (chatter/traffic) and requires the close-mic voice to exceed
 * both [rmsThreshold] and `noiseFloor * snrMultiplier`, filtering out distant crowd noise.
 */
class EnergyVad(
    private val rmsThreshold: Double = 420.0,
    private val hangoverFrames: Int = 4,
    private val snrMultiplier: Double = 2.3,
) {
    private var remainingHangover = 0
    private var noiseFloorRms = 200.0
    private var consecutiveSpeechFrames = 0

    fun isSpeech(pcm: ShortArray, length: Int = pcm.size): Boolean {
        if (length <= 0) return false
        var sumSq = 0.0
        for (i in 0 until length) {
            val s = pcm[i].toDouble()
            sumSq += s * s
        }
        val rms = sqrt(sumSq / length)
        val dynamicThreshold = max(rmsThreshold, noiseFloorRms * snrMultiplier)

        return if (rms >= dynamicThreshold) {
            consecutiveSpeechFrames++
            // If "speech" lasts > 35 frames (3.5s) continuously, adapt noise floor slowly in case
            // ambient environment jumped suddenly (e.g. entering loud traffic).
            if (consecutiveSpeechFrames > 35) {
                noiseFloorRms = (noiseFloorRms * 0.95 + rms * 0.05).coerceIn(120.0, 2200.0)
            }
            remainingHangover = hangoverFrames
            true
        } else {
            consecutiveSpeechFrames = 0
            // Update ambient noise floor estimate during non-speech frames.
            val alpha = if (rms > noiseFloorRms) 0.06 else 0.14
            noiseFloorRms = (noiseFloorRms * (1.0 - alpha) + rms * alpha).coerceIn(120.0, 2200.0)

            if (remainingHangover > 0) {
                remainingHangover--
                true
            } else {
                false
            }
        }
    }

    fun currentNoiseFloor(): Double = noiseFloorRms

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
        consecutiveSpeechFrames = 0
        noiseFloorRms = 200.0
    }
}
