package com.ridemode.app.intercom.audio

import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.intercom.diag.IntercomLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Stage 2 local loopback verifier:
 * Capture -> Opus encode -> FrameCodec.encode -> 200 ms artificial delay -> FrameCodec.decode ->
 * JitterBuffer -> Opus decode -> Playout, plus plays both CONNECT and DISCONNECT tones.
 */
class LoopbackTester(
    private val routeManager: AudioRouteManager,
    private val log: IntercomLog,
    private val scope: CoroutineScope,
) {
    private var job: Job? = null
    private var activeRoute: Boolean = false
    private var capture: CaptureEngine? = null
    private var playout: PlayoutEngine? = null
    private var delayScheduler = Executors.newSingleThreadScheduledExecutor()

    fun start(onStopped: () -> Unit, onRouteError: () -> Unit) {
        stop()
        job = scope.launch(Dispatchers.IO) {
            if (!routeManager.acquireRoute()) {
                onRouteError()
                return@launch
            }
            activeRoute = true
            val codec = ConcentusOpusCodec()
            val jitter = JitterBuffer(
                onOverflowDrop = { log.event(DiagCode.INTERCOM_JITTER_DROP) },
                onUnderrun = { log.event(DiagCode.INTERCOM_JITTER_UNDERRUN) },
            )
            val play = PlayoutEngine(codec, jitter)
            val cap = CaptureEngine(log) { routeManager.findConnectedInputDevice() }
            playout = play
            capture = cap
            delayScheduler = Executors.newSingleThreadScheduledExecutor()

            val target = routeManager.currentPlayoutTarget()
            play.applyOutputTarget(target.device, target.useMediaUsage)
            play.start()
            play.enqueueTone(IntercomTone.CONNECT)
            cap.start(
                onFrame = { seq, muted, pcm ->
                    val opus = if (!muted && pcm != null) codec.encode(pcm) else ByteArray(0)
                    val wire = FrameCodec.encode(seq, muted, opus)
                    delayScheduler.schedule({
                        runCatching {
                            val decodedFrame = FrameCodec.decode(wire)
                            jitter.push(decodedFrame)
                        }
                    }, 200L, TimeUnit.MILLISECONDS)
                },
                onError = { stop(); onStopped() },
            )

            // Play DISCONNECT tone after 3 seconds so both tones can be verified in one loopback run.
            delay(3_000L)
            playout?.enqueueTone(IntercomTone.DISCONNECT)
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        capture?.stop()
        capture = null
        playout?.stop()
        playout = null
        delayScheduler.shutdownNow()
        if (activeRoute) {
            routeManager.releaseRoute()
            activeRoute = false
        }
    }
}
