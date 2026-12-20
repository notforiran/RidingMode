package com.ridemode.app.intercom.group

import kotlin.math.abs

/**
 * Pure-Kotlin N-1 PCM audio mixer for Group Intercom (`16 kHz` mono, `320`-sample / `20 ms` frames).
 *
 * For every participant `i`, sums all OTHER active participants' PCM (zero self-echo!) and applies
 * smooth soft-clipping headroom so multiple simultaneous riders never harshly distort.
 */
object GroupAudioMixer {
    const val FRAME_SAMPLES = 320
    const val SPEAKING_PEAK_THRESHOLD = 900

    /**
     * Produces a mixed 320-sample frame containing every entry in [sources] EXCEPT [excludeId].
     * Returns null when no other source has audio (callers can emit a silent/muted frame to save bandwidth).
     */
    fun mixExcluding(
        sources: Map<String, ShortArray>,
        excludeId: String,
        frameSamples: Int = FRAME_SAMPLES,
    ): ShortArray? {
        var activeCount = 0
        val acc = IntArray(frameSamples)
        for ((id, pcm) in sources) {
            if (id == excludeId || pcm.isEmpty()) continue
            activeCount++
            val len = minOf(frameSamples, pcm.size)
            for (i in 0 until len) {
                acc[i] += pcm[i].toInt()
            }
        }
        if (activeCount == 0) return null

        val out = ShortArray(frameSamples)
        for (i in 0 until frameSamples) {
            out[i] = softClip(acc[i])
        }
        return out
    }

    /** Detects whether a 20ms PCM frame contains active voice above [threshold]. */
    fun isSpeaking(pcm: ShortArray?, threshold: Int = SPEAKING_PEAK_THRESHOLD): Boolean {
        if (pcm == null || pcm.isEmpty()) return false
        var peak = 0
        for (sample in pcm) {
            val a = abs(sample.toInt())
            if (a > peak) peak = a
            if (peak >= threshold) return true
        }
        return false
    }

    /**
     * Keeps normal single-speaker levels untouched (1:1 linear up to +/- 24000) and gently compresses
     * peaks between 24000..infinity into +/- 32767 to eliminate harsh digital clipping.
     */
    fun softClip(sum: Int): Short {
        val knee = 24_000
        val maxVal = Short.MAX_VALUE.toInt()
        if (sum in -knee..knee) return sum.toShort()
        val sign = if (sum >= 0) 1 else -1
        val excess = abs(sum) - knee
        val headroom = maxVal - knee
        val compressed = (excess.toLong() * headroom) / (excess.toLong() + headroom)
        val result = (sign * (knee + compressed.toInt())).coerceIn(Short.MIN_VALUE.toInt(), maxVal)
        return result.toShort()
    }
}
