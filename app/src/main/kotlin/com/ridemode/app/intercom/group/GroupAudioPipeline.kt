package com.ridemode.app.intercom.group

import android.os.Process
import android.os.SystemClock
import com.ridemode.app.intercom.audio.AudioRouteManager
import com.ridemode.app.intercom.audio.CaptureEngine
import com.ridemode.app.intercom.audio.ConcentusOpusCodec
import com.ridemode.app.intercom.audio.FrameCodec
import com.ridemode.app.intercom.audio.FrameQueueInputStream
import com.ridemode.app.intercom.audio.IntercomTone
import com.ridemode.app.intercom.audio.JitterBuffer
import com.ridemode.app.intercom.audio.JitterPop
import com.ridemode.app.intercom.audio.PlayoutEngine
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.settings.InputSource
import com.ridemode.app.settings.IntercomAudioOutput
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Dual-mode audio pipeline for Group Intercom (`P2P_STAR`):
 * - **HOST**: Runs a 20 ms N-1 PCM mixer (`GroupAudioMixer`) decoding every peer uplink, mixing
 *   Host playout without Host self-echo, and encoding a personalized echo-free mix to each peer.
 * - **MEMBER**: Single 16 kbps Opus uplink to Host + single mixed downlink into [PlayoutEngine].
 */
class GroupAudioPipeline(
    val routeManager: AudioRouteManager,
    private val log: IntercomLog,
    private val inputSourceProvider: () -> InputSource = { InputSource.AUTO },
) {
    private val routeLock = Any()
    private val memberStreamLock = Any()

    private val hostPeers = ConcurrentHashMap<String, HostPeerAudio>()
    private val hostMicQueue = ArrayBlockingQueue<ShortArray>(6)
    private val hostMixerRunning = AtomicBoolean(false)
    private var hostMixerThread: Thread? = null
    private var onSpeakingChanged: ((Map<String, Boolean>) -> Unit)? = null

    private val memberCodec = ConcentusOpusCodec(
        bitrateBps = ConcentusOpusCodec.GROUP_BITRATE_BPS,
        complexityLevel = ConcentusOpusCodec.GROUP_COMPLEXITY,
    )
    private val memberJitter = JitterBuffer(targetDepth = 3, maxDepth = 10)
    private val playoutEngine = PlayoutEngine(memberCodec, memberJitter)
    private val captureEngine = CaptureEngine(
        log = log,
        preferredInputProvider = { routeManager.findConnectedInputDevice(inputSourceProvider()) },
    )

    private var memberTxQueue: FrameQueueInputStream? = null
    private var memberRxStream: InputStream? = null
    private var memberRxThread: Thread? = null
    private val memberRxRunning = AtomicBoolean(false)

    @Volatile private var routeAcquired = false
    @Volatile private var pausedForCall = false
    @Volatile private var muted = false
    @Volatile private var activeRole: GroupRole = GroupRole.NONE

    fun setOutputMode(mode: IntercomAudioOutput) {
        routeManager.setPreferredOutputMode(mode)
    }

    fun resolveOutputLabel(mode: IntercomAudioOutput = routeManager.getPreferredOutputMode()): String =
        routeManager.resolvePreviewOutputLabel(mode)

    fun setMuted(isMuted: Boolean) {
        muted = isMuted
        captureEngine.setMuted(isMuted)
    }

    fun enqueueLocalTone(tone: IntercomTone) {
        if (!pausedForCall) playoutEngine.enqueueTone(tone)
    }

    fun ensurePlayoutReady(role: GroupRole): Boolean = synchronized(routeLock) {
        activeRole = role
        if (!routeAcquired) {
            if (!routeManager.acquireRoute()) return@synchronized false
            routeAcquired = true
        }
        val target = routeManager.currentPlayoutTarget()
        playoutEngine.setDirectPcmMode(role == GroupRole.HOST)
        playoutEngine.applyOutputTarget(target.device, target.useMediaUsage)
        playoutEngine.start()
        true
    }

    fun switchOutputModeLive(mode: IntercomAudioOutput, onError: () -> Unit): Boolean {
        routeManager.setPreferredOutputMode(mode)
        if (pausedForCall) return true
        val ok = synchronized(routeLock) {
            if (!routeManager.acquireRoute()) {
                routeAcquired = false
                return@synchronized false
            }
            routeAcquired = true
            val target = routeManager.currentPlayoutTarget()
            playoutEngine.setDirectPcmMode(activeRole == GroupRole.HOST)
            playoutEngine.applyOutputTarget(target.device, target.useMediaUsage)
            playoutEngine.start()
            true
        }
        if (!ok) return false
        if (activeRole == GroupRole.HOST) {
            captureEngine.stop()
            captureEngine.setMuted(muted)
            startHostCapture(onError)
        } else if (activeRole == GroupRole.MEMBER && synchronized(memberStreamLock) { memberTxQueue != null }) {
            captureEngine.stop()
            captureEngine.setMuted(muted)
            startMemberCapture(onError)
        }
        return true
    }

    // ---- HOST API ----

    fun startHostMixer(
        onSpeakingUpdate: (Map<String, Boolean>) -> Unit,
        onCaptureError: () -> Unit,
    ) {
        activeRole = GroupRole.HOST
        onSpeakingChanged = onSpeakingUpdate
        playoutEngine.setDirectPcmMode(true)
        hostMicQueue.clear()
        captureEngine.setMuted(muted)
        if (!pausedForCall) startHostCapture(onCaptureError)

        if (!hostMixerRunning.compareAndSet(false, true)) return
        hostMixerThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            runHostMixLoop()
        }, "IntercomGroupMixer").apply { start() }
    }

    private fun startHostCapture(onError: () -> Unit) {
        captureEngine.start(
            onFrame = { _, isMuted, pcm ->
                if (pausedForCall || isMuted || pcm == null) return@start
                while (!hostMicQueue.offer(pcm)) hostMicQueue.poll()
            },
            onError = onError,
        )
    }

    fun attachHostPeerTx(endpointId: String, replaceExisting: Boolean = false, sendStream: (InputStream) -> Unit): Long {
        val peer = if (replaceExisting) {
            val fresh = HostPeerAudio(endpointId)
            val old = hostPeers.put(endpointId, fresh)
            old?.close()
            fresh
        } else {
            hostPeers.computeIfAbsent(endpointId) { HostPeerAudio(it) }
        }
        val nextTx = FrameQueueInputStream()
        val oldTx = peer.swapTx(nextTx)
        oldTx?.close()
        sendStream(nextTx)
        return peer.generation
    }

    fun currentHostPeerGeneration(endpointId: String): Long =
        hostPeers[endpointId]?.generation ?: 0L

    fun attachHostPeerRx(endpointId: String, input: InputStream) {
        val peer = hostPeers.computeIfAbsent(endpointId) { HostPeerAudio(it) }
        peer.startRx(input)
    }

    fun removeHostPeer(endpointId: String, expectedGeneration: Long? = null) {
        val removed = if (expectedGeneration == null) {
            hostPeers.remove(endpointId)
        } else {
            val cur = hostPeers[endpointId]
            if (cur != null && cur.generation == expectedGeneration && hostPeers.remove(endpointId, cur)) cur
            else null
        }
        removed?.close()
    }

    private fun runHostMixLoop() {
        var nextTickMs = SystemClock.elapsedRealtime()
        var seq = 0L
        var lastSpeakingSnapshot: Map<String, Boolean> = emptyMap()
        var lastSpeakingPushMs = 0L

        while (hostMixerRunning.get()) {
            nextTickMs += 20L
            val sources = HashMap<String, ShortArray>(hostPeers.size + 1)
            val speaking = HashMap<String, Boolean>(hostPeers.size + 1)

            val hostPcm = if (!pausedForCall && !muted) hostMicQueue.poll() else null
            if (hostPcm != null) {
                sources[HOST_SOURCE_ID] = hostPcm
                speaking[HOST_SOURCE_ID] = GroupAudioMixer.isSpeaking(hostPcm)
            } else {
                speaking[HOST_SOURCE_ID] = false
            }

            for ((epId, peer) in hostPeers) {
                val pcm = peer.popDecodedPcm()
                if (pcm != null) {
                    sources[epId] = pcm
                    speaking[epId] = GroupAudioMixer.isSpeaking(pcm)
                } else {
                    speaking[epId] = false
                }
            }

            // Host hears every remote rider (excluding Host itself!).
            if (!pausedForCall) {
                GroupAudioMixer.mixExcluding(sources, HOST_SOURCE_ID)?.let { hostMix ->
                    playoutEngine.enqueueDirectPcm(hostMix)
                }
            }

            // Each rider hears Host + all OTHER riders (excluding themselves!).
            val curSeq = seq++
            for ((epId, peer) in hostPeers) {
                val tx = peer.currentTx() ?: continue
                if (tx.isClosed()) continue
                val peerMix = GroupAudioMixer.mixExcluding(sources, epId)
                if (peerMix != null) {
                    val opus = peer.codec.encode(peerMix)
                    tx.offerFrame(FrameCodec.encode(curSeq, false, opus))
                } else if (curSeq % 5L == 0L) {
                    // Keep stream alive lightly every 100ms when room is silent.
                    tx.offerFrame(FrameCodec.encode(curSeq, true, ByteArray(0)))
                }
            }

            val now = SystemClock.elapsedRealtime()
            if (speaking != lastSpeakingSnapshot && (now - lastSpeakingPushMs >= 200L)) {
                lastSpeakingSnapshot = speaking
                lastSpeakingPushMs = now
                onSpeakingChanged?.invoke(speaking)
            }

            val sleepMs = nextTickMs - SystemClock.elapsedRealtime()
            if (sleepMs > 0L) {
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    if (!hostMixerRunning.get()) break
                }
            } else if (sleepMs < -120L) {
                // Re-anchor clock if CPU stalled briefly.
                nextTickMs = SystemClock.elapsedRealtime()
            }
        }
    }

    // ---- MEMBER API ----

    fun startMemberTx(sendStream: (InputStream) -> Unit, onError: () -> Unit) {
        activeRole = GroupRole.MEMBER
        playoutEngine.setDirectPcmMode(false)
        stopMemberTxOnly()
        val q = FrameQueueInputStream()
        synchronized(memberStreamLock) { memberTxQueue = q }
        sendStream(q)
        captureEngine.setMuted(muted)
        if (!pausedForCall) startMemberCapture(onError)
    }

    private fun startMemberCapture(onError: () -> Unit) {
        captureEngine.start(
            onFrame = { seq, isMuted, pcm ->
                if (pausedForCall) return@start
                val q = synchronized(memberStreamLock) { memberTxQueue } ?: return@start
                if (q.isClosed()) {
                    onError()
                    return@start
                }
                val payload = if (isMuted || pcm == null) ByteArray(0) else memberCodec.encode(pcm)
                q.offerFrame(FrameCodec.encode(seq, isMuted, payload))
            },
            onError = onError,
        )
    }

    fun startMemberRx(input: InputStream) {
        stopMemberRxOnly()
        memberJitter.reset()
        memberRxStream = input
        memberRxRunning.set(true)
        memberRxThread = Thread({
            try {
                while (memberRxRunning.get()) {
                    val frame = FrameCodec.readFromStream(input) ?: break
                    if (!pausedForCall) memberJitter.push(frame)
                }
            } catch (_: Exception) {
            }
        }, "IntercomGroupMemberRx").apply { start() }
    }

    // ---- Call pause/resume & teardown ----

    fun pauseForCall() {
        pausedForCall = true
        captureEngine.stop()
        playoutEngine.stop()
        memberJitter.reset()
        hostMicQueue.clear()
        synchronized(routeLock) {
            if (routeAcquired) {
                routeManager.releaseRoute()
                routeAcquired = false
            }
        }
    }

    fun resumeAfterCall(onError: () -> Unit): Boolean {
        pausedForCall = false
        val ok = synchronized(routeLock) {
            if (!routeAcquired) {
                if (!routeManager.acquireRoute()) return@synchronized false
                routeAcquired = true
            }
            val target = routeManager.currentPlayoutTarget()
            playoutEngine.setDirectPcmMode(activeRole == GroupRole.HOST)
            playoutEngine.applyOutputTarget(target.device, target.useMediaUsage)
            memberCodec.reset()
            memberJitter.reset()
            playoutEngine.start()
            true
        }
        if (!ok) return false
        captureEngine.setMuted(muted)
        if (activeRole == GroupRole.HOST) {
            startHostCapture(onError)
        } else if (activeRole == GroupRole.MEMBER && synchronized(memberStreamLock) { memberTxQueue != null }) {
            startMemberCapture(onError)
        }
        return true
    }

    fun stopMemberStreamsKeepPlayout() {
        stopMemberTxOnly()
        stopMemberRxOnly()
        memberJitter.reset()
        memberCodec.reset()
    }

    fun stopAll() {
        pausedForCall = false
        muted = false
        activeRole = GroupRole.NONE
        onSpeakingChanged = null
        hostMixerRunning.set(false)
        hostMixerThread?.let { t ->
            t.interrupt()
            try { t.join(500L) } catch (_: InterruptedException) { }
        }
        hostMixerThread = null
        val peers = hostPeers.values.toList()
        hostPeers.clear()
        peers.forEach { it.close() }
        hostMicQueue.clear()

        stopMemberTxOnly()
        stopMemberRxOnly()
        playoutEngine.stop()
        playoutEngine.setDirectPcmMode(false)
        memberJitter.reset()
        memberCodec.reset()
        synchronized(routeLock) {
            if (routeAcquired) {
                routeManager.releaseRoute()
                routeAcquired = false
            }
        }
    }

    private fun stopMemberTxOnly() {
        captureEngine.stop()
        val old = synchronized(memberStreamLock) {
            val prev = memberTxQueue
            memberTxQueue = null
            prev
        }
        old?.close()
    }

    private fun stopMemberRxOnly() {
        memberRxRunning.set(false)
        try { memberRxStream?.close() } catch (_: Exception) { }
        memberRxStream = null
        memberRxThread?.let { t ->
            try { t.join(400L) } catch (_: InterruptedException) { }
        }
        memberRxThread = null
    }

    private class HostPeerAudio(val endpointId: String) {
        val generation: Long = NEXT_PEER_GEN.incrementAndGet()
        val codec = ConcentusOpusCodec(
            bitrateBps = ConcentusOpusCodec.GROUP_BITRATE_BPS,
            complexityLevel = ConcentusOpusCodec.GROUP_COMPLEXITY,
        )
        private val jitter = JitterBuffer(targetDepth = 3, maxDepth = 10)
        private val rxRunning = AtomicBoolean(false)
        @Volatile private var rxStream: InputStream? = null
        private var rxThread: Thread? = null
        @Volatile private var txQueue: FrameQueueInputStream? = null

        fun currentTx(): FrameQueueInputStream? = txQueue

        fun swapTx(next: FrameQueueInputStream): FrameQueueInputStream? {
            val prev = txQueue
            txQueue = next
            return prev
        }

        fun startRx(input: InputStream) {
            stopRx()
            jitter.reset()
            rxStream = input
            rxRunning.set(true)
            rxThread = Thread({
                try {
                    while (rxRunning.get()) {
                        val frame = FrameCodec.readFromStream(input) ?: break
                        jitter.push(frame)
                    }
                } catch (_: Exception) {
                }
            }, "GroupRx-$endpointId").apply { start() }
        }

        fun popDecodedPcm(): ShortArray? = when (val pop = jitter.pop()) {
            is JitterPop.Frame -> {
                if (pop.frame.muted || pop.frame.opusPayload.isEmpty()) null
                else try { codec.decode(pop.frame.opusPayload) } catch (_: Exception) { null }
            }
            JitterPop.Plc -> try { codec.decodePlc() } catch (_: Exception) { null }
            JitterPop.Silence -> null
        }

        private fun stopRx() {
            rxRunning.set(false)
            try { rxStream?.close() } catch (_: Exception) { }
            rxStream = null
            rxThread?.let { t ->
                try { t.join(300L) } catch (_: InterruptedException) { }
            }
            rxThread = null
        }

        fun close() {
            stopRx()
            txQueue?.close()
            txQueue = null
            jitter.reset()
        }
    }

    companion object {
        const val HOST_SOURCE_ID = "__HOST__"
        private val NEXT_PEER_GEN = java.util.concurrent.atomic.AtomicLong(0L)
    }
}
