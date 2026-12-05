package com.ridemode.app.speech

/**
 * Lightweight 1st-order IIR high-pass filter (~180 Hz cutoff at 16 kHz) that removes wind,
 * traffic, and engine rumble before VAD and speech recognition with zero per-frame allocations.
 */
class HighPassFilter(private val alpha: Float = 0.93f) {
    private var prevX = 0f
    private var prevY = 0f

    fun processInPlace(pcm: ShortArray, length: Int = pcm.size) {
        for (i in 0 until length) {
            val x = pcm[i].toFloat()
            val y = alpha * (prevY + x - prevX)
            prevX = x
            prevY = y
            pcm[i] = y.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    fun reset() {
        prevX = 0f
        prevY = 0f
    }
}
