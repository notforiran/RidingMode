package com.ridemode.app.intercom.core

import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.intercom.audio.LoopbackTester
import com.ridemode.app.intercom.diag.IntercomLog
import com.ridemode.app.intercom.permissions.IntercomPreconditions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Facade for the Rider Intercom module. Stage 1 provides the full state machine shell and UI
 * flows; Stages 2-6 attach audio loopback, Nearby transport, pairing crypto, and exclusivity.
 */
class IntercomController(
    private val log: IntercomLog,
    private val scope: CoroutineScope,
    private val preconditionsProvider: () -> IntercomPreconditions,
    private val startForegroundService: () -> Unit,
    private val loopbackTester: LoopbackTester? = null,
) {
    private val _state = MutableStateFlow(IntercomState())
    val state: StateFlow<IntercomState> = _state.asStateFlow()

    private var visibleTimerJob: Job? = null

    fun setDisplayName(name: String) {
        val clean = name.take(16)
        _state.update { it.copy(displayName = clean) }
    }

    fun startVisible(password: String) {
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = false)
        if (err != null) {
            reportError(err)
            return
        }
        if (password.length !in 4..12) {
            _state.update { it.copy(authFeedback = "Password must be 4-12 characters") }
            return
        }
        visibleTimerJob?.cancel()
        _state.update {
            it.copy(
                mode = IntercomMode.VISIBLE,
                visibleRemainingSec = 300,
                visibleFailedAttempts = 0,
                authFeedback = null,
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_VISIBLE_START)
        visibleTimerJob = scope.launch {
            while (_state.value.mode == IntercomMode.VISIBLE && _state.value.visibleRemainingSec > 0) {
                delay(1_000L)
                _state.update { s ->
                    val next = (s.visibleRemainingSec - 1).coerceAtLeast(0)
                    if (next == 0) {
                        log.event(DiagCode.INTERCOM_VISIBLE_STOP)
                        s.copy(mode = IntercomMode.IDLE, visibleRemainingSec = 0)
                    } else {
                        s.copy(visibleRemainingSec = next)
                    }
                }
            }
        }
    }

    fun stopVisible() {
        visibleTimerJob?.cancel()
        visibleTimerJob = null
        if (_state.value.mode == IntercomMode.VISIBLE) {
            _state.update { it.copy(mode = IntercomMode.IDLE, visibleRemainingSec = 0) }
            log.event(DiagCode.INTERCOM_VISIBLE_STOP)
        }
    }

    fun startFinding() {
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = false)
        if (err != null) {
            reportError(err)
            return
        }
        _state.update {
            it.copy(
                mode = IntercomMode.FINDING,
                visibleRiders = emptyList(),
                authFeedback = null,
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_FIND_START)
    }

    fun stopFinding() {
        if (_state.value.mode == IntercomMode.FINDING || _state.value.mode == IntercomMode.AUTHENTICATING) {
            _state.update { it.copy(mode = IntercomMode.IDLE, visibleRiders = emptyList(), authFeedback = null) }
            log.event(DiagCode.INTERCOM_FIND_STOP)
        }
    }

    fun pairWithRider(endpointId: String, password: String) {
        if (password.length !in 4..12) {
            _state.update { it.copy(authFeedback = "Wrong password") }
            return
        }
        _state.update { it.copy(mode = IntercomMode.AUTHENTICATING, authFeedback = "Verifying...") }
    }

    fun forgetRider(peerIdHex: String) {
        _state.update { s ->
            s.copy(pairedRiders = s.pairedRiders.filterNot { it.peerIdHex == peerIdHex })
        }
        log.event(DiagCode.INTERCOM_FORGET)
    }

    fun startSession() {
        val st = _state.value
        if (st.pairedRiders.isEmpty()) return
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = true)
        if (err != null) {
            reportError(err)
            return
        }
        val peer = st.pairedRiders.first()
        _state.update {
            it.copy(
                mode = IntercomMode.SEARCHING,
                activePeerName = peer.peerName,
                linkQuality = LinkQuality.UNKNOWN,
                isMuted = false,
                peerMuted = false,
                error = null,
            )
        }
        log.event(DiagCode.INTERCOM_SESSION_START)
        startForegroundService()
    }

    fun onServiceForegroundReady() {
        // Stage 3-5 will start Nearby reconnect loop and audio pipeline here.
    }

    fun toggleMute() {
        val next = !_state.value.isMuted
        _state.update { it.copy(isMuted = next) }
        log.event(if (next) DiagCode.INTERCOM_MUTE_ON else DiagCode.INTERCOM_MUTE_OFF)
    }

    fun endSession() {
        _state.update {
            it.copy(
                mode = IntercomMode.IDLE,
                activePeerName = null,
                linkQuality = LinkQuality.UNKNOWN,
                isMuted = false,
                peerMuted = false,
                pausedForCall = false,
                lastRttMs = null,
            )
        }
        log.event(DiagCode.INTERCOM_SESSION_STOP)
    }

    fun toggleLoopbackDebug() {
        val tester = loopbackTester ?: return
        if (_state.value.loopbackActive) {
            tester.stop()
            _state.update { it.copy(loopbackActive = false) }
            return
        }
        val err = preconditionsProvider().firstBlockingError(requireEarbuds = true)
        if (err != null) {
            reportError(err)
            return
        }
        _state.update { it.copy(loopbackActive = true, error = null) }
        tester.start(
            onStopped = { _state.update { it.copy(loopbackActive = false) } },
            onRouteError = {
                _state.update { it.copy(loopbackActive = false) }
                reportError(IntercomErrorReason.AUDIO_ROUTE_FAILED)
            },
        )
    }

    fun clearError() {
        _state.update { it.copy(mode = IntercomMode.IDLE, error = null) }
    }

    private fun reportError(reason: IntercomErrorReason) {
        _state.update { it.copy(mode = IntercomMode.ERROR, error = reason) }
        log.event(DiagCode.INTERCOM_ERROR, Outcome.REJECTED)
    }
}
