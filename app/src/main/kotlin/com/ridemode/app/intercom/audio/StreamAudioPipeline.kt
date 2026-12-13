package com.ridemode.app.intercom.audio

import android.os.SystemClock
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.intercom.diag.IntercomLog
import java.io.IOException
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Owns the live full-duplex audio pipeline (§8):
 * BT route -> PlayoutEngine (with local tones + JitterBuffer) & CaptureEngine -> Opus -> FrameCodec -> Stream.
 */
class StreamAudioPipeline(
    val routeManager: AudioRouteManager,
    private val log: IntercomLog,
) {
    private val codec = ConcentusOpusCodec()
    @Volatile private var lastDropLogMs = 0L
    @Volatile private var lastUnderrunLogMs = 0L
    private val jitterBuffer = JitterBuffer(
        targetDepth = 3,
        maxDepth = 10,
        onOverflowDrop = {
            val now = SystemClock.elapsedRealtime()
            if (now - lastDropLogMs >= 5_000L) {
                lastDropLogMs = now
                log.event(DiagCode.INTERCOM_JITTER_DROP, Outcome.REJECTED)
            }
        },
        onUnderrun = {
            val now = SystemClock.elapsedRealtime()
            if (now - lastUnderrunLogMs >= 5_000L) {
                lastUnderrunLogMs = now
                log.event(DiagCode.INTERCOM_JITTER_UNDERRUN, Outcome.REJECTED)
            }
        },
    )
    private val captureEngine = CaptureEngine(log)
    private val playoutEngine = PlayoutEngine(codec, jitterBuffer)

    private val routeLock = Any()
    private val streamLock = Any()
    private var pipedOut: PipedOutputStream? = null
    private var rxStream: InputStream? = null
    private var rxThread: Thread? = null
    private val rxRunning = AtomicBoolean(false)

    @Volatile private var routeAcquired = false
    @Volatile private var pausedForCall = false
    @Volatile private var muted = false

    fun ensurePlayoutReady(): Boolean = synchronized(routeLock) {
        if (!routeAcquired) {
            if (!routeManager.acquireRoute()) return@synchronized false
            routeAcquired = true
        }
        playoutEngine.start()
        true
    }

    fun startTxStream(
        sendStream: (InputStream) -> Unit,
        onStreamError: () -> Unit,
    ) {
        stopTxOnly()
        val pIn = PipedInputStream(65_536)
        val pOut = PipedOutputStream(pIn)
        synchronized(streamLock) {
            pipedOut = pOut
        }
        sendStream(pIn)

        captureEngine.setMuted(muted)
        if (!pausedForCall) {
            captureEngine.start(
                onFrame = { seq, isMuted, pcm ->
                    if (pausedForCall) return@start
                    val out = synchronized(streamLock) { pipedOut } ?: return@start
                    try {
                        val payload = if (isMuted || pcm == null) ByteArray(0) else codec.encode(pcm)
                        val bytes = FrameCodec.encode(seq, isMuted, payload)
                        out.write(bytes)
                        out.flush()
                    } catch (_: IOException) {
                        onStreamError()
                    }
                },
                onError = onStreamError,
            )
        }
    }

    fun startRxStream(
        input: InputStream,
        onPeerMutedChanged: (Boolean) -> Unit,
        onStreamError: () -> Unit,
    ) {
        stopRxOnly()
        jitterBuffer.reset()
        rxStream = input
        rxRunning.set(true)
        rxThread = Thread({
            var lastPeerMuted = false
            try {
                while (rxRunning.get()) {
                    val frame = FrameCodec.readFromStream(input) ?: break
                    if (frame.muted != lastPeerMuted) {
                        lastPeerMuted = frame.muted
                        onPeerMutedChanged(frame.muted)
                    }
                    if (!pausedForCall) {
                        jitterBuffer.push(frame)
                    }
                }
                if (rxRunning.get()) onStreamError()
            } catch (_: Exception) {
                if (rxRunning.get()) onStreamError()
            }
        }, "IntercomRxStream").apply { start() }
    }

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
        captureEngine.setMuted(isMuted)
    }

    fun enqueueLocalTone(tone: IntercomTone) {
        if (!pausedForCall) {
            playoutEngine.enqueueTone(tone)
        }
    }

    fun pauseForCall() {
        pausedForCall = true
        captureEngine.stop()
        playoutEngine.stop()
        jitterBuffer.reset()
        synchronized(routeLock) {
            if (routeAcquired) {
                routeManager.releaseRoute()
                routeAcquired = false
            }
        }
    }

    fun resumeAfterCall(onStreamError: () -> Unit): Boolean {
        pausedForCall = false
        synchronized(routeLock) {
            if (!routeAcquired) {
                if (!routeManager.acquireRoute()) {
                    return false
                }
                routeAcquired = true
            }
            codec.reset()
            jitterBuffer.reset()
            playoutEngine.start()
        }
        val hasTx = synchronized(streamLock) { pipedOut != null }
        if (hasTx) {
            captureEngine.setMuted(muted)
            captureEngine.start(
                onFrame = { seq, isMuted, pcm ->
                    if (pausedForCall) return@start
                    val out = synchronized(streamLock) { pipedOut } ?: return@start
                    try {
                        val payload = if (isMuted || pcm == null) ByteArray(0) else codec.encode(pcm)
                        val bytes = FrameCodec.encode(seq, isMuted, payload)
                        out.write(bytes)
                        out.flush()
                    } catch (_: IOException) {
                        onStreamError()
                    }
                },
                onError = onStreamError,
            )
        }
        return true
    }

    fun stopStreamsKeepPlayout() {
        stopTxOnly()
        stopRxOnly()
        jitterBuffer.reset()
        codec.reset()
    }

    fun stopAll() {
        pausedForCall = false
        muted = false
        stopTxOnly()
        stopRxOnly()
        playoutEngine.stop()
        jitterBuffer.reset()
        codec.reset()
        synchronized(routeLock) {
            if (routeAcquired) {
                routeManager.releaseRoute()
                routeAcquired = false
            }
        }
    }

    private fun stopTxOnly() {
        captureEngine.stop()
        val out = synchronized(streamLock) {
            val prev = pipedOut
            pipedOut = null
            prev
        }
        try { out?.close() } catch (_: Exception) { }
    }

    private fun stopRxOnly() {
        rxRunning.set(false)
        try { rxStream?.close() } catch (_: Exception) { }
        rxStream = null
        rxThread?.let { t ->
            try { t.join(500L) } catch (_: InterruptedException) { }
        }
        rxThread = null
    }
}
