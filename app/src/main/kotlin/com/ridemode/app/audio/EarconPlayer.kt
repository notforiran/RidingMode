package com.ridemode.app.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Subsystem
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Synthesizes short offline audio cues (wake-word chime and Engine Start motorcycle throttle rev)
 * directly via AudioTrack so no external audio assets are required.
 */
class EarconPlayer(
    private val diag: DiagSink,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val wakePcm: ShortArray = synthesizeChime()
    private val readyPipPcm: ShortArray = synthesizeReadyPip()
    private val revPcm: ShortArray = synthesizeMotorcycleRev()

    @Volatile
    var isPlaying: Boolean = false
        private set

    fun playWakeChime() {
        playPcm(wakePcm, recordDiag = true)
    }

    /** Short single pip signaling the user may speak now inside a response window. */
    fun playReadyBeep() {
        playPcm(readyPipPcm, recordDiag = false)
    }

    /** Plays a ~1.0s motorcycle throttle rev sound on ENGINE START. */
    fun playEngineStartRev() {
        playPcm(revPcm, recordDiag = false)
    }

    private fun playPcm(pcm: ShortArray, recordDiag: Boolean) {
        try {
            val sampleRate = 16_000
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.write(pcm, 0, pcm.size)
            isPlaying = true
            track.play()
            if (recordDiag) {
                diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.EARCON_PLAYED))
            }
            val durationMs = (pcm.size * 1000L / sampleRate) + 80L
            Thread {
                try {
                    Thread.sleep(durationMs)
                    track.stop()
                } catch (_: Exception) {
                } finally {
                    isPlaying = false
                    try { track.release() } catch (_: Exception) { }
                }
            }.start()
        } catch (_: Exception) {
            isPlaying = false
            // Audio cue failure is non-fatal.
        }
    }

    private fun synthesizeReadyPip(): ShortArray {
        val sampleRate = 16_000
        val totalSamples = (sampleRate * 0.065).toInt()
        val out = ShortArray(totalSamples)
        for (i in 0 until totalSamples) {
            val env = when {
                i < 120 -> i / 120.0
                i > totalSamples - 180 -> (totalSamples - i) / 180.0
                else -> 1.0
            }
            val s = sin(2.0 * PI * 1046.5 * i / sampleRate) * env * 0.28 * Short.MAX_VALUE
            out[i] = s.toInt().toShort()
        }
        return out
    }

    private fun synthesizeChime(): ShortArray {
        val sampleRate = 16_000
        val totalSamples = (sampleRate * 0.11).toInt()
        val out = ShortArray(totalSamples)
        val half = totalSamples / 2
        for (i in 0 until totalSamples) {
            val freq = if (i < half) 587.33 else 880.0
            // Smooth raised-cosine envelope for a soft, click-free yet clearly audible tone.
            val norm = i.toDouble() / totalSamples
            val env = 0.5 * (1.0 - kotlin.math.cos(2.0 * PI * norm))
            val s = sin(2.0 * PI * freq * i / sampleRate) * env * 0.48 * Short.MAX_VALUE
            out[i] = s.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    /**
     * Synthesizes a twin-cylinder motorcycle rev: idle rumble -> sharp throttle blip -> settle.
     */
    private fun synthesizeMotorcycleRev(): ShortArray {
        val sampleRate = 16_000
        val totalSamples = (sampleRate * 1.05).toInt()
        val out = ShortArray(totalSamples)
        var phase = 0.0
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / totalSamples
            // Frequency curve: 58 Hz idle -> rev up to 195 Hz -> drop back to 82 Hz
            val freq = when {
                t < 0.15 -> 58.0 + (t / 0.15) * 20.0
                t < 0.55 -> 78.0 + ((t - 0.15) / 0.40) * 117.0
                else -> 195.0 - ((t - 0.55) / 0.45) * 113.0
            }
            phase += 2.0 * PI * freq / sampleRate
            // Rich exhaust harmonics + soft saturation
            val raw = sin(phase) * 0.65 +
                sin(phase * 2.0) * 0.42 +
                sin(phase * 3.0) * 0.25 +
                sin(phase * 0.5) * 0.30
            val exhaust = tanh(raw * 1.6)
            val env = when {
                t < 0.06 -> t / 0.06
                t > 0.78 -> (1.0 - t) / 0.22
                else -> 1.0
            }
            out[i] = (exhaust * env * 0.48 * Short.MAX_VALUE).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                .toShort()
        }
        return out
    }
}
