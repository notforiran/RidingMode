package com.ridemode.app.phone

import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem
import com.ridemode.app.settings.CallVoiceCapability
import com.ridemode.app.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class CapabilityTestStatus { IDLE, RUNNING_WAIT_PHRASE, COMPLETED }

/**
 * In-app Call Voice Capability Gate (§5.4):
 * During a real active call, checks whether the mic delivers non-silent samples AND
 * whether "Ride, end call" is recognized. NEVER ends the call during the test.
 */
class CallVoiceCapabilityTester(
    private val settingsRepo: SettingsRepository,
    private val diag: DiagSink,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _status = MutableStateFlow(CapabilityTestStatus.IDLE)
    val status: StateFlow<CapabilityTestStatus> = _status.asStateFlow()

    @Volatile private var maxPeakObserved = 0
    @Volatile private var endCallPhraseHeard = false

    fun onMicPeak(peak: Int) {
        if (_status.value == CapabilityTestStatus.RUNNING_WAIT_PHRASE && peak > maxPeakObserved) {
            maxPeakObserved = peak
        }
    }

    fun onEndCallPhraseHeard() {
        if (_status.value == CapabilityTestStatus.RUNNING_WAIT_PHRASE) {
            endCallPhraseHeard = true
        }
    }

    /**
     * Runs a 6-second sampling window while the user is in an active call.
     * Caller (service) temporarily enables mic sampling + end-call grammar for the test only.
     */
    fun runTest(
        enableTestTap: (Boolean) -> Unit,
        onFinished: (CallVoiceCapability) -> Unit,
    ) {
        if (_status.value == CapabilityTestStatus.RUNNING_WAIT_PHRASE) return
        maxPeakObserved = 0
        endCallPhraseHeard = false
        _status.value = CapabilityTestStatus.RUNNING_WAIT_PHRASE
        enableTestTap(true)

        scope.launch {
            try {
                val deadline = now() + 6_000L
                while (now() < deadline && !endCallPhraseHeard) {
                    delay(150L)
                }
                val nonSilent = maxPeakObserved >= 250
                val result = if (nonSilent && endCallPhraseHeard) {
                    diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_VOICE_CAP_SUPPORTED))
                    CallVoiceCapability.SUPPORTED
                } else {
                    diag.record(DiagEvent(now(), Subsystem.PHONE, DiagCode.CALL_VOICE_CAP_UNSUPPORTED, Outcome.REJECTED))
                    CallVoiceCapability.UNSUPPORTED
                }
                settingsRepo.setCallVoiceCapability(result, now())
                _status.value = CapabilityTestStatus.COMPLETED
                onFinished(result)
            } finally {
                enableTestTap(false)
            }
        }
    }
}
