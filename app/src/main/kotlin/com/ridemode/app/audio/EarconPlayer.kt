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

/**
 * Short, non-intrusive wake-word confirmation chime (~80 ms) played directly via AudioTrack
 * so it never waits behind queued TTS notifications.
 */
class EarconPlayer(
    private val diag: DiagSink,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val pcm: ShortArray = synthesizeChime()

    fun playWakeChime() {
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
            track.play()
            diag.record(DiagEvent(now(), Subsystem.AUDIO, DiagCode.EARCON_PLAYED))
            // Release after playback completes (~100 ms) on a light background thread.
            Thread {
                try {
                    Thread.sleep(140)
                    track.stop()
                } catch (_: Exception) {
                } finally {
                    try { track.release() } catch (_: Exception) { }
                }
            }.start()
        } catch (_: Exception) {
            // Earcon failure is non-fatal.
        }
    }

    private fun synthesizeChime(): ShortArray {
        val sampleRate = 16_000
        val totalSamples = (sampleRate * 0.085).toInt()
        val out = ShortArray(totalSamples)
        val half = totalSamples / 2
        for (i in 0 until totalSamples) {
            val freq = if (i < half) 880.0 else 1174.66
            val env = when {
                i < 160 -> i / 160.0
                i > totalSamples - 240 -> (totalSamples - i) / 240.0
                else -> 1.0
            }
            val s = sin(2.0 * PI * freq * i / sampleRate) * env * 0.25 * Short.MAX_VALUE
            out[i] = s.toInt().toShort()
        }
        return out
    }
}
