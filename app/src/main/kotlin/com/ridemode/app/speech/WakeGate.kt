package com.ridemode.app.speech

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.NoiseSuppressor
import com.ridemode.app.audio.EarconPlayer
import com.ridemode.app.core.CommandParser
import com.ridemode.app.core.DuplicateCommandGuard
import com.ridemode.app.core.ParseResult
import com.ridemode.app.core.RejectReason
import com.ridemode.app.core.SpeechHypothesis
import com.ridemode.app.core.VoiceCommand
import com.ridemode.app.core.WindowCommand
import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem
import com.ridemode.app.state.FaultReason
import com.ridemode.app.state.WindowKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.cancellation.CancellationException

enum class SpeechCyclePhase { IDLE, ARMED, HEARING, COOLDOWN }

private enum class SessionExit { STOPPED_BY_EPOCH, REOPEN_MIC_SWITCH, IO_ERROR }

sealed interface WakeGateEvent {
    data class CommandRecognized(val command: VoiceCommand, val latencyMs: Long) : WakeGateEvent
    data class WindowAnswered(val command: WindowCommand, val kind: WindowKind, val latencyMs: Long) : WakeGateEvent
    data class MicSampleAmplitude(val peak: Int) : WakeGateEvent
    data class FatalError(val reason: FaultReason) : WakeGateEvent
}

/**
 * Epoch-guarded speech capture + wake gate.
 * - Enforces single active capture loop.
 * - Drops stale callbacks using [epoch].
 * - Discards input while TTS is speaking + 300 ms cooldown.
 * - Bounded retry (max 3 with 0.5s / 1s / 2s backoff) on AudioRecord errors.
 */
class WakeGate(
    private val engine: SpeechEngine,
    private val earcon: EarconPlayer,
    private val diag: DiagSink,
    private val scope: CoroutineScope,
    private val onEvent: (WakeGateEvent) -> Unit,
    private val preferredInputProvider: () -> AudioDeviceInfo? = { null },
    private val shouldUseBtScoProvider: () -> Boolean = { false },
    private val onSwitchBtRoute: (Boolean) -> Unit = {},
    private val onCaptureClosed: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val epoch = AtomicLong(0L)
    private val vad = EnergyVad()
    private val highPass = HighPassFilter()
    private val dupGuard = DuplicateCommandGuard(now = now)

    private var captureJob: Job? = null
    @Volatile private var cooldownUntilMs: Long = 0L
    @Volatile private var ttsMuteUntilMs: Long = 0L
    @Volatile private var awakeUntilMs: Long = 0L
    @Volatile private var activeWindow: WindowKind? = null
    @Volatile private var includeEndCall: Boolean = false
    @Volatile private var earconPlayedForUtterance: Boolean = false
    @Volatile private var samplePeakTap: Boolean = false
    @Volatile private var knownContactTokens: Set<String> = emptySet()
    @Volatile private var btScoPromotedForWake: Boolean = false
    private var hearingStartedAtMs: Long = 0L
    private var lastPartialCmdId: String? = null
    private var partialStableHits: Int = 0

    fun isBtScoRequestedForSpeech(): Boolean = btScoPromotedForWake || activeWindow != null

    companion object {
        private const val AWAKE_WINDOW_MS = 8_000L
        private const val MAX_STALE_HEARING_MS = 4_500L
    }

    private val _phase = MutableStateFlow(SpeechCyclePhase.IDLE)
    val phase: StateFlow<SpeechCyclePhase> = _phase.asStateFlow()

    private val _wakeCount = MutableStateFlow(0)
    val wakeCount: StateFlow<Int> = _wakeCount.asStateFlow()

    private val _lastLatencyMs = MutableStateFlow<Long?>(null)
    val lastLatencyMs: StateFlow<Long?> = _lastLatencyMs.asStateFlow()

    fun setTtsSpeaking(speaking: Boolean, cooldownMs: Long = 300L) {
        if (speaking) {
            // Bounded safety cap (8s max) so a dropped TTS callback can never mute the mic forever.
            ttsMuteUntilMs = now() + 8_000L
        } else {
            ttsMuteUntilMs = 0L
            cooldownUntilMs = now() + cooldownMs
            engine.reset()
            vad.reset()
        }
    }

    fun setWindowMode(kind: WindowKind?) {
        activeWindow = kind
        lastPartialCmdId = null
        partialStableHits = 0
        engine.reset()
    }

    fun setIncludeEndCall(enabled: Boolean) {
        includeEndCall = enabled
    }

    fun setSamplePeakTap(enabled: Boolean) {
        samplePeakTap = enabled
    }

    fun setKnownContactTokens(tokens: Set<String>) {
        knownContactTokens = tokens
    }

    @Synchronized
    fun startListening() {
        val myEpoch = epoch.incrementAndGet()
        val prevJob = captureJob
        dupGuard.reset()
        awakeUntilMs = 0L
        btScoPromotedForWake = false
        ttsMuteUntilMs = 0L
        cooldownUntilMs = 0L
        hearingStartedAtMs = 0L
        earconPlayedForUtterance = false
        lastPartialCmdId = null
        partialStableHits = 0
        vad.reset()
        highPass.reset()
        captureJob = scope.launch(Dispatchers.IO) {
            // Wait for any previous AudioRecord session to fully stop & release before opening a new one.
            prevJob?.cancelAndJoin()
            if (epoch.get() != myEpoch) return@launch
            if (!engine.initialize()) {
                if (epoch.get() == myEpoch) {
                    _phase.value = SpeechCyclePhase.IDLE
                    onEvent(WakeGateEvent.FatalError(FaultReason.STT_INIT_FAILED))
                }
                return@launch
            }
            engine.reset()
            runCaptureLoopWithRetry(myEpoch)
        }
    }

    @Synchronized
    fun stopListening() {
        epoch.incrementAndGet()
        captureJob?.cancel()
        captureJob = null
        awakeUntilMs = 0L
        btScoPromotedForWake = false
        ttsMuteUntilMs = 0L
        hearingStartedAtMs = 0L
        earconPlayedForUtterance = false
        _phase.value = SpeechCyclePhase.IDLE
        vad.reset()
    }

    fun release() {
        stopListening()
        engine.release()
    }

    @SuppressLint("MissingPermission")
    private suspend fun runCaptureLoopWithRetry(myEpoch: Long) {
        val backoffs = longArrayOf(500L, 1_000L, 2_000L)
        var attempt = 0
        var desiredBt = shouldUseBtScoProvider()
        onSwitchBtRoute(desiredBt)
        if (desiredBt) delay(200L)

        while (scope.isActive && epoch.get() == myEpoch) {
            val exit = runSingleAudioRecordSession(myEpoch, desiredBt)
            if (epoch.get() != myEpoch || !scope.isActive) return
            when (exit) {
                SessionExit.STOPPED_BY_EPOCH -> return
                SessionExit.REOPEN_MIC_SWITCH -> {
                    attempt = 0
                    desiredBt = shouldUseBtScoProvider()
                    onSwitchBtRoute(desiredBt)
                    if (desiredBt) {
                        delay(200L)
                        if (awakeUntilMs > 0L) {
                            awakeUntilMs = maxOf(awakeUntilMs, now() + AWAKE_WINDOW_MS)
                        }
                    }
                    engine.reset()
                    vad.reset()
                }
                SessionExit.IO_ERROR -> {
                    if (attempt >= backoffs.size) {
                        diag.record(DiagEvent(now(), Subsystem.SPEECH, DiagCode.SPEECH_MIC_ERROR, Outcome.ERROR))
                        onEvent(WakeGateEvent.FatalError(FaultReason.MIC_UNAVAILABLE))
                        return
                    }
                    diag.record(DiagEvent(now(), Subsystem.SPEECH, DiagCode.SPEECH_SESSION_RETRY))
                    delay(backoffs[attempt])
                    attempt++
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun runSingleAudioRecordSession(myEpoch: Long, sessionUsesBtSco: Boolean): SessionExit {
        val sampleRate = 16_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) return SessionExit.IO_ERROR
        val bufferSize = maxOf(minBuf * 2, 6400)
        val btInput = if (sessionUsesBtSco) preferredInputProvider() else null
        val audioSource = if (sessionUsesBtSco) {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION
        } else {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        }
        val record = try {
            AudioRecord(
                audioSource,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize,
            ).also { rec ->
                if (btInput != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                    rec.preferredDevice = btInput
                }
            }
        } catch (_: Exception) {
            return SessionExit.IO_ERROR
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return SessionExit.IO_ERROR
        }

        val ns = if (NoiseSuppressor.isAvailable()) {
            try { NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true } } catch (_: Exception) { null }
        } else null

        val frame = ShortArray(1600) // 100 ms chunks at 16 kHz
        var consecutiveZeroFrames = 0
        return try {
            record.startRecording()
            _phase.value = SpeechCyclePhase.ARMED
            while (epoch.get() == myEpoch) {
                if (shouldUseBtScoProvider() != sessionUsesBtSco) {
                    return SessionExit.REOPEN_MIC_SWITCH
                }
                val read = record.read(frame, 0, frame.size)
                if (read < 0) return SessionExit.IO_ERROR
                if (read == 0) continue

                val rawPeak = vad.peakAmplitude(frame, read)
                if (rawPeak == 0) {
                    consecutiveZeroFrames++
                    if (consecutiveZeroFrames >= 15) {
                        // Post-call HAL deadlock: reopen AudioRecord cleanly.
                        return SessionExit.IO_ERROR
                    }
                } else {
                    consecutiveZeroFrames = 0
                }

                if (samplePeakTap) {
                    onEvent(WakeGateEvent.MicSampleAmplitude(rawPeak))
                }

                // Strip low-frequency wind/engine rumble before VAD and Vosk.
                highPass.processInPlace(frame, read)

                val currentMs = now()

                // 8-second awake timeout: if no command followed "Ride", exit awake state cleanly
                // and reset the recognizer so the next "Ride" is heard immediately.
                if (awakeUntilMs > 0L && currentMs >= awakeUntilMs) {
                    awakeUntilMs = 0L
                    btScoPromotedForWake = false
                    earconPlayedForUtterance = false
                    lastPartialCmdId = null
                    partialStableHits = 0
                    hearingStartedAtMs = 0L
                    engine.reset()
                    vad.reset()
                    _phase.value = SpeechCyclePhase.ARMED
                    if (shouldUseBtScoProvider() != sessionUsesBtSco) {
                        return SessionExit.REOPEN_MIC_SWITCH
                    }
                }

                if (currentMs < ttsMuteUntilMs || currentMs < cooldownUntilMs) {
                    _phase.value = SpeechCyclePhase.COOLDOWN
                    continue
                }

                if (!vad.isSpeech(frame, read)) {
                    hearingStartedAtMs = 0L
                    _phase.value = SpeechCyclePhase.ARMED
                    continue
                }

                if (hearingStartedAtMs == 0L) {
                    hearingStartedAtMs = currentMs
                } else if (activeWindow == null && (currentMs - hearingStartedAtMs) > MAX_STALE_HEARING_MS) {
                    // Prevent continuous road/music noise from jamming Vosk's partial buffer.
                    hearingStartedAtMs = currentMs
                    earconPlayedForUtterance = false
                    lastPartialCmdId = null
                    partialStableHits = 0
                    engine.reset()
                }

                _phase.value = SpeechCyclePhase.HEARING
                val speechEnd = engine.acceptWaveform(frame, read)
                if (!speechEnd) {
                    if (checkPartialEarlyDispatch(myEpoch, now())) {
                        engine.reset()
                        vad.reset()
                        hearingStartedAtMs = 0L
                        earconPlayedForUtterance = false
                        lastPartialCmdId = null
                        partialStableHits = 0
                        cooldownUntilMs = now() + 600L
                        _phase.value = SpeechCyclePhase.COOLDOWN
                        if (shouldUseBtScoProvider() != sessionUsesBtSco) {
                            return SessionExit.REOPEN_MIC_SWITCH
                        }
                    } else {
                        checkPartialWake(myEpoch)
                    }
                } else {
                    val hyp = engine.finalResult()
                    hearingStartedAtMs = 0L
                    earconPlayedForUtterance = false
                    lastPartialCmdId = null
                    partialStableHits = 0
                    if (hyp != null) {
                        dispatchHypothesis(myEpoch, hyp, speechEndMs = now())
                    }
                    _phase.value = SpeechCyclePhase.ARMED
                    if (shouldUseBtScoProvider() != sessionUsesBtSco) {
                        return SessionExit.REOPEN_MIC_SWITCH
                    }
                }
            }
            SessionExit.STOPPED_BY_EPOCH
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            SessionExit.IO_ERROR
        } finally {
            try { ns?.release() } catch (_: Exception) { }
            highPass.reset()
            try { record.stop() } catch (_: Exception) { }
            try { record.release() } catch (_: Exception) { }
            if (epoch.get() != myEpoch) {
                onCaptureClosed()
            }
        }
    }

    private fun checkPartialEarlyDispatch(myEpoch: Long, currentMs: Long): Boolean {
        if (epoch.get() != myEpoch) return false
        val partialText = engine.partialResult()?.text ?: return false
        val window = activeWindow
        if (window != null) {
            val wCmd = CommandParser.parseWindowEarlyPartial(partialText, window) ?: run {
                lastPartialCmdId = null
                partialStableHits = 0
                return false
            }
            val wId = "WIN:${window.name}:${wCmd::class.simpleName}"
            if (wId == lastPartialCmdId) {
                partialStableHits++
            } else {
                lastPartialCmdId = wId
                partialStableHits = 1
            }
            if (partialStableHits < 2) return false
            _lastLatencyMs.value = 0L
            diag.record(DiagEvent(currentMs, Subsystem.SPEECH, DiagCode.SPEECH_COMMAND_ACCEPTED, Outcome.OK, 0L))
            onEvent(WakeGateEvent.WindowAnswered(wCmd, window, 0L))
            return true
        }

        val cmd = CommandParser.parseEarlyPartial(
            partialText = partialText,
            includeEndCall = includeEndCall,
            knownContactTokens = knownContactTokens,
            allowWithoutWake = currentMs <= awakeUntilMs,
        )
        if (cmd == null) {
            lastPartialCmdId = null
            partialStableHits = 0
            return false
        }
        if (cmd.id == lastPartialCmdId) {
            partialStableHits++
        } else {
            lastPartialCmdId = cmd.id
            partialStableHits = 1
        }
        if (partialStableHits < 2) return false
        if (!dupGuard.shouldAccept(cmd.id)) return false

        awakeUntilMs = 0L
        btScoPromotedForWake = false
        _lastLatencyMs.value = 0L
        diag.record(DiagEvent(currentMs, Subsystem.SPEECH, DiagCode.SPEECH_COMMAND_ACCEPTED, Outcome.OK, 0L))
        onEvent(WakeGateEvent.CommandRecognized(cmd, 0L))
        return true
    }

    private fun checkPartialWake(myEpoch: Long) {
        if (epoch.get() != myEpoch || earconPlayedForUtterance || activeWindow != null) return
        val partial = engine.partialResult()?.text?.lowercase() ?: return
        if (partial == "ride" || partial.startsWith("ride ")) {
            earconPlayedForUtterance = true
            awakeUntilMs = now() + AWAKE_WINDOW_MS
            _wakeCount.value = _wakeCount.value + 1
            diag.record(DiagEvent(now(), Subsystem.SPEECH, DiagCode.SPEECH_WAKE_DETECTED))
            earcon.playWakeChime()
        }
    }

    private fun dispatchHypothesis(myEpoch: Long, hyp: SpeechHypothesis, speechEndMs: Long) {
        if (epoch.get() != myEpoch) return
        val window = activeWindow
        if (window != null) {
            val wCmd = CommandParser.parseWindow(hyp, window)
            if (wCmd != null) {
                val latency = (now() - speechEndMs).coerceAtLeast(0L)
                _lastLatencyMs.value = latency
                diag.record(DiagEvent(now(), Subsystem.SPEECH, DiagCode.SPEECH_COMMAND_ACCEPTED, Outcome.OK, latency))
                onEvent(WakeGateEvent.WindowAnswered(wCmd, window, latency))
            } else {
                diag.record(DiagEvent(now(), Subsystem.SPEECH, DiagCode.SPEECH_COMMAND_REJECTED, Outcome.REJECTED))
            }
            return
        }

        val allowWithoutWake = now() <= awakeUntilMs
        when (val res = CommandParser.parseListening(hyp, includeEndCall = includeEndCall, allowWithoutWake = allowWithoutWake)) {
            is ParseResult.Matched -> {
                awakeUntilMs = 0L
                btScoPromotedForWake = false
                if (!dupGuard.shouldAccept(res.command.id)) {
                    diag.record(DiagEvent(now(), Subsystem.SPEECH, DiagCode.SPEECH_DUPLICATE_IGNORED, Outcome.REJECTED))
                    return
                }
                val latency = (now() - speechEndMs).coerceAtLeast(0L)
                _lastLatencyMs.value = latency
                diag.record(DiagEvent(now(), Subsystem.SPEECH, DiagCode.SPEECH_COMMAND_ACCEPTED, Outcome.OK, latency))
                onEvent(WakeGateEvent.CommandRecognized(res.command, latency))
            }
            ParseResult.WakeOnly -> {
                // User said "Ride" and paused after hearing the chime: allow 8s for the follow-up command
                // and promote BT SCO earbud mic ONLY during this active command window if AUTO mode is on.
                awakeUntilMs = now() + AWAKE_WINDOW_MS
                btScoPromotedForWake = true
                _wakeCount.value = _wakeCount.value + 1
                diag.record(DiagEvent(now(), Subsystem.SPEECH, DiagCode.SPEECH_WAKE_DETECTED))
                if (!earconPlayedForUtterance) earcon.playWakeChime()
            }
            is ParseResult.Rejected -> {
                val code = when (res.reason) {
                    RejectReason.EMPTY_OR_UNK -> DiagCode.SPEECH_REJECTED_UNK
                    RejectReason.LOW_CONFIDENCE -> DiagCode.SPEECH_LOW_CONFIDENCE
                    RejectReason.MISSING_WAKE_WORD -> DiagCode.SPEECH_REJECTED_NO_WAKE
                    RejectReason.NOT_IN_CATALOG -> DiagCode.SPEECH_REJECTED_NOT_CATALOG
                }
                diag.record(DiagEvent(now(), Subsystem.SPEECH, code, Outcome.REJECTED))
            }
        }
    }
}
