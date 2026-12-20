package com.ridemode.app.intercom.audio

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 16 kHz mono low-latency voice playout + local tone mixer (§8.3).
 * Ticks every 20 ms (320 samples), decodes from [JitterBuffer], mixes pending local tone samples
 * (sum with clamp), and writes to AudioTrack. Local tones are never transmitted to the peer.
 */
class PlayoutEngine(
    private val codec: VoiceCodec,
    private val jitterBuffer: JitterBuffer,
) {
    private val running = AtomicBoolean(false)
    private var worker: Thread? = null

    private val trackLock = Any()
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var targetDevice: AudioDeviceInfo? = null
    @Volatile private var targetUseMediaUsage: Boolean = false
    @Volatile private var activeUseMediaUsage: Boolean = false

    private val toneLock = Any()
    private val pendingToneSamples = ArrayDeque<Short>()
    private val directPcmLock = Any()
    private val directPcmQueue = ArrayDeque<ShortArray>()
    @Volatile private var directPcmMode = false

    fun setDirectPcmMode(enabled: Boolean) {
        directPcmMode = enabled
        synchronized(directPcmLock) { directPcmQueue.clear() }
    }

    fun enqueueDirectPcm(pcm: ShortArray) {
        synchronized(directPcmLock) {
            if (directPcmQueue.size >= 8) directPcmQueue.removeFirst()
            directPcmQueue.addLast(pcm)
        }
    }

    fun enqueueTone(tone: IntercomTone) {
        val samples = ToneGenerator.generate(tone)
        synchronized(toneLock) {
            for (s in samples) pendingToneSamples.addLast(s)
        }
    }

    fun clearTones() {
        synchronized(toneLock) { pendingToneSamples.clear() }
    }

    /**
     * Updates the preferred output [AudioDeviceInfo] and audio usage.
     * If playout is already running with the same usage, applies `preferredDevice` live without restart;
     * if usage changed (e.g. SCO voice <-> A2DP media), restarts the AudioTrack cleanly.
     */
    fun applyOutputTarget(device: AudioDeviceInfo?, useMediaUsage: Boolean, onError: () -> Unit = {}) {
        val needRestart = running.get() && (useMediaUsage != activeUseMediaUsage)
        targetDevice = device
        targetUseMediaUsage = useMediaUsage
        if (needRestart) {
            stopKeepingTones()
            start(onError)
        } else {
            synchronized(trackLock) {
                try {
                    activeTrack?.preferredDevice = device
                } catch (_: Exception) {
                }
            }
        }
    }

    fun start(onError: () -> Unit = {}) {
        if (!running.compareAndSet(false, true)) return
        worker = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runPlayoutLoop(onError)
        }, "IntercomPlayout").apply { start() }
    }

    fun stop() {
        stopKeepingTones()
        clearTones()
        synchronized(directPcmLock) { directPcmQueue.clear() }
    }

    private fun stopKeepingTones() {
        running.set(false)
        worker?.let { t ->
            try {
                t.join(1_000L)
            } catch (_: InterruptedException) {
            }
        }
        worker = null
    }

    private fun runPlayoutLoop(onError: () -> Unit) {
        val sampleRate = ConcentusOpusCodec.SAMPLE_RATE
        val frameSamples = ConcentusOpusCodec.FRAME_SAMPLES
        val minBytes = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufBytes = maxOf(minBytes, frameSamples * 2 * 4)
        val useMedia = targetUseMediaUsage
        activeUseMediaUsage = useMedia
        val attrs = AudioAttributes.Builder()
            .setUsage(if (useMedia) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } catch (_: Exception) {
            running.set(false)
            onError()
            return
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            running.set(false)
            onError()
            return
        }

        targetDevice?.let { dev ->
            try {
                track.preferredDevice = dev
            } catch (_: Exception) {
            }
        }
        synchronized(trackLock) {
            activeTrack = track
        }

        val mixBuf = ShortArray(frameSamples)
        try {
            track.play()
            while (running.get()) {
                val remotePcm: ShortArray? = if (directPcmMode) {
                    synchronized(directPcmLock) {
                        if (directPcmQueue.isNotEmpty()) directPcmQueue.removeFirst() else null
                    }
                } else {
                    when (val pop = jitterBuffer.pop()) {
                        is JitterPop.Frame -> {
                            if (pop.frame.muted || pop.frame.opusPayload.isEmpty()) null
                            else try { codec.decode(pop.frame.opusPayload) } catch (_: Exception) { null }
                        }
                        JitterPop.Plc -> try { codec.decodePlc() } catch (_: Exception) { null }
                        JitterPop.Silence -> null
                    }
                }

                synchronized(toneLock) {
                    for (i in 0 until frameSamples) {
                        val voice = remotePcm?.getOrNull(i)?.toInt() ?: 0
                        val tone = if (pendingToneSamples.isNotEmpty()) pendingToneSamples.removeFirst().toInt() else 0
                        mixBuf[i] = (voice + tone).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                    }
                }

                val written = track.write(mixBuf, 0, frameSamples)
                if (written < 0) {
                    onError()
                    break
                }
            }
        } catch (_: Exception) {
            if (running.get()) onError()
        } finally {
            synchronized(trackLock) {
                if (activeTrack === track) activeTrack = null
            }
            try { track.stop() } catch (_: Exception) { }
            try { track.release() } catch (_: Exception) { }
        }
    }
}
