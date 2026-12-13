package com.ridemode.app.intercom.audio

import kotlin.math.PI
import kotlin.math.sin

enum class IntercomTone { CONNECT, DISCONNECT, RECONNECT_PULSE }

/**
 * Synthesizes warm, unobtrusive 16 kHz PCM16 cues safe for prolonged earbud use:
 * - Pure sine tones with smooth 12 ms linear attack & release (zero amplitude at start/end).
 * - CONNECT: warm uplifting C5 -> G5 chime (75 ms, 15 ms gap, 130 ms) at 0.24 full scale.
 * - DISCONNECT: gentle WhatsApp-style muted D5 -> A4 drop (75 ms, 25 ms gap, 120 ms) at 0.18 full scale.
 * - RECONNECT_PULSE: ultra-soft A4 single tick (60 ms) at 0.10 full scale while waiting to reconnect.
 */
object ToneGenerator {
    const val SAMPLE_RATE = 16_000
    private const val ATTACK_RELEASE_MS = 12
    private const val CONNECT_AMPLITUDE = 0.24 * 32767.0
    private const val DISCONNECT_AMPLITUDE = 0.18 * 32767.0
    private const val PULSE_AMPLITUDE = 0.10 * 32767.0

    fun generate(tone: IntercomTone): ShortArray = when (tone) {
        IntercomTone.CONNECT -> concat(
            sineSegment(523.25, 75, CONNECT_AMPLITUDE),
            silenceSegment(15),
            sineSegment(783.99, 130, CONNECT_AMPLITUDE),
        )
        IntercomTone.DISCONNECT -> concat(
            sineSegment(587.33, 75, DISCONNECT_AMPLITUDE),
            silenceSegment(25),
            sineSegment(440.00, 120, DISCONNECT_AMPLITUDE),
        )
        IntercomTone.RECONNECT_PULSE -> sineSegment(440.00, 60, PULSE_AMPLITUDE)
    }

    internal fun sineSegment(
        freqHz: Double,
        durationMs: Int,
        peakAmplitude: Double = CONNECT_AMPLITUDE,
    ): ShortArray {
        val count = (SAMPLE_RATE * durationMs) / 1000
        val ramp = ((SAMPLE_RATE * ATTACK_RELEASE_MS) / 1000).coerceAtMost(count / 2)
        val out = ShortArray(count)
        for (i in 0 until count) {
            val env = when {
                ramp > 0 && i < ramp -> i.toDouble() / ramp
                ramp > 0 && i >= count - ramp -> (count - 1 - i).toDouble() / ramp
                else -> 1.0
            }
            val sample = sin(2.0 * PI * freqHz * i / SAMPLE_RATE) * env * peakAmplitude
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
