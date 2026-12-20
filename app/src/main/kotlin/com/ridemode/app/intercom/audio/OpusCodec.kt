package com.ridemode.app.intercom.audio

import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusDecoder
import io.github.jaredmdobson.concentus.OpusEncoder

interface VoiceCodec {
    fun encode(pcm: ShortArray): ByteArray
    fun decode(opus: ByteArray): ShortArray
    fun decodePlc(): ShortArray
    fun reset()
    fun release()
}

/**
 * Pure-Java Opus codec (§2.4): 16 kHz mono, 20 ms (320 samples), 24 kbps CBR, complexity 5, DTX off.
 */
class ConcentusOpusCodec(
    bitrateBps: Int = BITRATE_BPS,
    complexityLevel: Int = COMPLEXITY,
) : VoiceCodec {
    companion object {
        const val SAMPLE_RATE = 16_000
        const val CHANNELS = 1
        const val FRAME_SAMPLES = 320 // 20 ms at 16 kHz
        const val BITRATE_BPS = 24_000
        const val GROUP_BITRATE_BPS = 16_000
        const val COMPLEXITY = 5
        const val GROUP_COMPLEXITY = 3
    }

    private val encLock = Any()
    private val decLock = Any()
    private val encoder = OpusEncoder(SAMPLE_RATE, CHANNELS, OpusApplication.OPUS_APPLICATION_VOIP).apply {
        bitrate = bitrateBps
        complexity = complexityLevel
        useVBR = false
        useDTX = false
    }
    private val decoder = OpusDecoder(SAMPLE_RATE, CHANNELS)
    private val encodeBuf = ByteArray(512)

    override fun encode(pcm: ShortArray): ByteArray {
        require(pcm.size == FRAME_SAMPLES) { "Expected $FRAME_SAMPLES samples, got ${pcm.size}" }
        synchronized(encLock) {
            val len = encoder.encode(pcm, 0, FRAME_SAMPLES, encodeBuf, 0, encodeBuf.size)
            return encodeBuf.copyOf(len)
        }
    }

    override fun decode(opus: ByteArray): ShortArray {
        val out = ShortArray(FRAME_SAMPLES)
        synchronized(decLock) {
            decoder.decode(opus, 0, opus.size, out, 0, FRAME_SAMPLES, false)
        }
        return out
    }

    override fun decodePlc(): ShortArray {
        val out = ShortArray(FRAME_SAMPLES)
        synchronized(decLock) {
            decoder.decode(null, 0, 0, out, 0, FRAME_SAMPLES, false)
        }
        return out
    }

    override fun reset() {
        synchronized(encLock) {
            encoder.resetState()
        }
        synchronized(decLock) {
            decoder.resetState()
        }
    }

    override fun release() = Unit
}
