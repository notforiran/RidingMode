package com.ridemode.app.intercom.audio

import android.os.SystemClock
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.settings.InputSource
import com.ridemode.app.settings.IntercomAudioOutput
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Non-blocking, thread-independent [InputStream] backed by a bounded frame queue.
 * Avoids [java.io.PipedInputStream]'s 1s polling and "Write end dead" exceptions across
 * CaptureEngine stop/restart cycles, coalesces queued frames on read to cut Nearby framing
 * overhead, and drops oldest frames on congestion so voice stays real-time.
 */
internal class FrameQueueInputStream(
    capacityFrames: Int = 30,
) : InputStream() {
    private val queue = ArrayBlockingQueue<ByteArray>(capacityFrames)
    private val closed = AtomicBoolean(false)
    private var currentChunk: ByteArray? = null
    private var currentPos: Int = 0

    fun isClosed(): Boolean = closed.get()

    /** Enqueues a frame without blocking; drops oldest queued frame if Nearby temporarily stalls. */
    fun offerFrame(frameBytes: ByteArray): Boolean {
        if (closed.get() || frameBytes.isEmpty()) return false
        while (!queue.offer(frameBytes)) {
            if (closed.get()) return false
            queue.poll()
        }
        return true
    }

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n <= 0) -1 else (single[0].toInt() and 0xFF)
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (off < 0 || len < 0 || len > b.size - off) {
            throw IndexOutOfBoundsException("Invalid read offset/length")
        }
        if (len == 0) return 0

        var totalCopied = 0
        while (totalCopied < len) {
            var chunk = currentChunk
            if (chunk == null || currentPos >= chunk.size) {
                if (closed.get()) {
                    return if (totalCopied > 0) totalCopied else -1
                }
                val next = if (totalCopied == 0) {
                    try {
                        queue.take()
                    } catch (_: InterruptedException) {
                        return -1
                    }
                } else {
                    queue.poll() ?: break
                }
                if (next === EOF_SENTINEL || closed.get()) {
                    return if (totalCopied > 0) totalCopied else -1
                }
                chunk = next
                currentChunk = chunk
                currentPos = 0
            }

            val available = chunk.size - currentPos
            val toCopy = minOf(len - totalCopied, available)
            System.arraycopy(chunk, currentPos, b, off + totalCopied, toCopy)
            currentPos += toCopy
            totalCopied += toCopy
            if (currentPos >= chunk.size) {
                currentChunk = null
                currentPos = 0
            }
        }
        return totalCopied
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            queue.clear()
            queue.offer(EOF_SENTINEL)
        }
    }

    private companion object {
        val EOF_SENTINEL = ByteArray(0)
    }
}

/**
 * Owns the live full-duplex audio pipeline (§8):
 * Output route (BT/Wired/Speaker) -> PlayoutEngine (with local tones + JitterBuffer) &
 * CaptureEngine -> Opus -> FrameCodec -> Stream.
 */
class StreamAudioPipeline(
    val routeManager: AudioRouteManager,
    private val log: IntercomLog,
    private val inputSourceProvider: () -> InputSource = { InputSource.AUTO },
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
    private val captureEngine = CaptureEngine(
        log = log,
        preferredInputProvider = { routeManager.findConnectedInputDevice(inputSourceProvider()) },
    )
    private val playoutEngine = PlayoutEngine(codec, jitterBuffer)

    private val routeLock = Any()
    private val streamLock = Any()
    private var txQueueStream: FrameQueueInputStream? = null
    private var rxStream: InputStream? = null
    private var rxThread: Thread? = null
    private val rxRunning = AtomicBoolean(false)

    @Volatile private var routeAcquired = false
    @Volatile private var pausedForCall = false
    @Volatile private var muted = false

    fun setOutputMode(mode: IntercomAudioOutput) {
        routeManager.setPreferredOutputMode(mode)
    }

    fun resolveOutputLabel(mode: IntercomAudioOutput = routeManager.getPreferredOutputMode()): String =
        routeManager.resolvePreviewOutputLabel(mode)

    fun switchOutputModeLive(
        mode: IntercomAudioOutput,
        onStreamError: () -> Unit,
    ): Boolean {
        routeManager.setPreferredOutputMode(mode)
        if (pausedForCall) return true
        val ok = synchronized(routeLock) {
            if (!routeManager.acquireRoute()) {
                routeAcquired = false
                return@synchronized false
            }
            routeAcquired = true
            val target = routeManager.currentPlayoutTarget()
            playoutEngine.applyOutputTarget(target.device, target.useMediaUsage)
            playoutEngine.start()
            true
        }
        if (!ok) return false
        val hasTx = synchronized(streamLock) { txQueueStream != null }
        if (hasTx) {
            captureEngine.stop()
            captureEngine.setMuted(muted)
            startCaptureIntoQueue(onStreamError)
        }
        return true
    }

    fun ensurePlayoutReady(): Boolean = synchronized(routeLock) {
        if (!routeAcquired) {
            if (!routeManager.acquireRoute()) return@synchronized false
            routeAcquired = true
        }
        val target = routeManager.currentPlayoutTarget()
        playoutEngine.applyOutputTarget(target.device, target.useMediaUsage)
        playoutEngine.start()
        true
    }

    fun startTxStream(
        sendStream: (InputStream) -> Unit,
        onStreamError: () -> Unit,
    ) {
        stopTxOnly()
        val queueStream = FrameQueueInputStream()
        synchronized(streamLock) {
            txQueueStream = queueStream
        }
        sendStream(queueStream)

        captureEngine.setMuted(muted)
        if (!pausedForCall) {
            startCaptureIntoQueue(onStreamError)
        }
    }

    /** Reopens only the TX transport stream without tearing down CaptureEngine or the Nearby link. */
    fun reopenTxStream(
        sendStream: (InputStream) -> Unit,
        onStreamError: () -> Unit,
    ) {
        val nextQueue = FrameQueueInputStream()
        val oldQueue = synchronized(streamLock) {
            val prev = txQueueStream
            txQueueStream = nextQueue
            prev
        }
        oldQueue?.close()
        sendStream(nextQueue)
        if (!pausedForCall) {
            captureEngine.setMuted(muted)
            startCaptureIntoQueue(onStreamError)
        }
    }

    private fun startCaptureIntoQueue(onStreamError: () -> Unit) {
        captureEngine.start(
            onFrame = { seq, isMuted, pcm ->
                if (pausedForCall) return@start
                val q = synchronized(streamLock) { txQueueStream } ?: return@start
                if (q.isClosed()) {
                    onStreamError()
                    return@start
                }
                val payload = if (isMuted || pcm == null) ByteArray(0) else codec.encode(pcm)
                val bytes = FrameCodec.encode(seq, isMuted, payload)
                q.offerFrame(bytes)
            },
            onError = onStreamError,
        )
    }

    fun startRxStream(
        input: InputStream,
        onPeerMutedChanged: (Boolean) -> Unit,
        onStreamEnded: () -> Unit,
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
                if (rxRunning.get()) onStreamEnded()
            } catch (_: Exception) {
                if (rxRunning.get()) onStreamEnded()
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
            val target = routeManager.currentPlayoutTarget()
            playoutEngine.applyOutputTarget(target.device, target.useMediaUsage)
            codec.reset()
            jitterBuffer.reset()
            playoutEngine.start()
        }
        val hasTx = synchronized(streamLock) { txQueueStream != null }
        if (hasTx) {
            captureEngine.setMuted(muted)
            startCaptureIntoQueue(onStreamError)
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
        val q = synchronized(streamLock) {
            val prev = txQueueStream
            txQueueStream = null
            prev
        }
        q?.close()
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
