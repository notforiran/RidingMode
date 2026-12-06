package com.ridemode.app.intercom.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.intercom.diag.IntercomLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 16 kHz mono 20 ms (320-sample) capture engine (§8.2).
 * Always captures continuously while unmuted; when muted sends empty/muted marker callback.
 */
class CaptureEngine(
    private val log: IntercomLog,
) {
    private val running = AtomicBoolean(false)
    @Volatile private var muted = false
    private var worker: Thread? = null

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
    }

    @SuppressLint("MissingPermission")
    fun start(
        onFrame: (seq: Long, muted: Boolean, pcm: ShortArray?) -> Unit,
        onError: () -> Unit,
    ) {
        if (!running.compareAndSet(false, true)) return
        worker = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runCaptureLoop(onFrame, onError)
        }, "IntercomCapture").apply { start() }
    }

    fun stop() {
        running.set(false)
        worker?.let { t ->
            try {
                t.join(1_000L)
            } catch (_: InterruptedException) {
            }
        }
        worker = null
    }

    @SuppressLint("MissingPermission")
    private fun runCaptureLoop(
        onFrame: (seq: Long, muted: Boolean, pcm: ShortArray?) -> Unit,
        onError: () -> Unit,
    ) {
        val sampleRate = ConcentusOpusCodec.SAMPLE_RATE
        val frameSamples = ConcentusOpusCodec.FRAME_SAMPLES
        val minBytes = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBytes <= 0) {
            running.set(false)
            onError()
            return
        }
        val bufBytes = maxOf(minBytes, frameSamples * 2 * 4)
        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufBytes,
            )
        } catch (_: Exception) {
            running.set(false)
            onError()
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            running.set(false)
            onError()
            return
        }

        val aec = if (AcousticEchoCanceler.isAvailable()) {
            try { AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true } } catch (_: Exception) { null }
        } else null
        val ns = if (NoiseSuppressor.isAvailable()) {
            try { NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true } } catch (_: Exception) { null }
        } else null
        val agc = if (AutomaticGainControl.isAvailable()) {
            try { AutomaticGainControl.create(record.audioSessionId)?.apply { enabled = true } } catch (_: Exception) { null }
        } else null

        if (aec?.enabled == true || ns?.enabled == true || agc?.enabled == true) {
            log.event(DiagCode.INTERCOM_ROUTE_READY)
        }

        val actualRate = record.sampleRate
        val readBuf = if (actualRate == sampleRate) {
            ShortArray(frameSamples)
        } else {
            ShortArray(((frameSamples.toLong() * actualRate) / sampleRate).toInt().coerceAtLeast(frameSamples))
        }

        var seq = 0L
        try {
            record.startRecording()
            while (running.get()) {
                var offset = 0
                while (offset < readBuf.size && running.get()) {
                    val n = record.read(readBuf, offset, readBuf.size - offset)
                    if (n < 0) {
                        log.event(DiagCode.INTERCOM_ERROR, Outcome.ERROR)
                        onError()
                        return
                    }
                    offset += n
                }
                if (!running.get()) break

                if (muted) {
                    onFrame(seq++, true, null)
                } else {
                    val pcm16k = if (actualRate == sampleRate) {
                        readBuf.copyOf()
                    } else {
                        resampleLinear(readBuf, frameSamples)
                    }
                    onFrame(seq++, false, pcm16k)
                }
            }
        } catch (_: Exception) {
            if (running.get()) onError()
        } finally {
            try { aec?.release() } catch (_: Exception) { }
            try { ns?.release() } catch (_: Exception) { }
            try { agc?.release() } catch (_: Exception) { }
            try { record.stop() } catch (_: Exception) { }
            try { record.release() } catch (_: Exception) { }
        }
    }

    private fun resampleLinear(input: ShortArray, targetCount: Int): ShortArray {
        val out = ShortArray(targetCount)
        if (input.isEmpty()) return out
        val ratio = (input.size - 1).toDouble() / (targetCount - 1).coerceAtLeast(1)
        for (i in 0 until targetCount) {
            val pos = i * ratio
            val idx = pos.toInt()
            val frac = pos - idx
            val s0 = input[idx].toDouble()
            val s1 = input[(idx + 1).coerceAtMost(input.size - 1)].toDouble()
            out[i] = (s0 + (s1 - s0) * frac).toInt().toShort()
        }
        return out
    }
}
