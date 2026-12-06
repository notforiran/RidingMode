package com.ridemode.app.intercom.audio

import kotlin.math.PI
import kotlin.math.sin

enum class IntercomTone { CONNECT, DISCONNECT }

/**
 * Synthesizes exact §7 tones at 16 kHz PCM16:
 * - Pure sine waves within 400-3000 Hz, peak <= 0.5 full scale, linear 8 ms attack & release,
 *   starting and ending at zero amplitude.
 * - CONNECT: 988 Hz 80 ms, 10 ms gap, 1318 Hz 120 ms.
 * - DISCONNECT: 1175 Hz 110 ms, 40 ms gap, 880 Hz 110 ms, 40 ms gap, 587 Hz 220 ms.
 */
object ToneGenerator {
    const val SAMPLE_RATE = 16_000
    private const val ATTACK_RELEASE_MS = 8
    private const val PEAK_AMPLITUDE = 0.5 * 32767.0 // 16383.5 -> max 16383 (<= 0.5 full scale)

    fun generate(tone: IntercomTone): ShortArray = when (tone) {
        IntercomTone.CONNECT -> concat(
            sineSegment(988.0, 80),
            silenceSegment(10),
            sineSegment(1318.0, 120),
        )
        IntercomTone.DISCONNECT -> concat(
            sineSegment(1175.0, 110),
            silenceSegment(40),
            sineSegment(880.0, 110),
            silenceSegment(40),
            sineSegment(587.0, 220),
        )
    }

    internal fun sineSegment(freqHz: Double, durationMs: Int): ShortArray {
        val count = (SAMPLE_RATE * durationMs) / 1000
        val ramp = (SAMPLE_RATE * ATTACK_RELEASE_MS) / 1000 // 128 samples
        val out = ShortArray(count)
        for (i in 0 until count) {
            val env = when {
                i < ramp -> i.toDouble() / ramp
                i >= count - ramp -> (count - 1 - i).toDouble() / ramp
                else -> 1.0
            }
            val sample = sin(2.0 * PI * freqHz * i / SAMPLE_RATE) * env * PEAK_AMPLITUDE
            out[i] = sample.toInt().toShort()
        }
        return out
    }

    private fun silenceSegment(durationMs: Int): ShortArray =
        ShortArray((SAMPLE_RATE * durationMs) / 1000)

    private fun concat(vararg chunks: ShortArray): ShortArray {
        val total = chunks.sumOf { it.size }
        val out = ShortArray(total)
        var pos = 0
        for (c in chunks) {
            c.copyInto(out, pos)
            pos += c.size
        }
        return out
    }
}
