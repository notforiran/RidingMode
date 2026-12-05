package com.ridemode.app.state

import com.ridemode.app.diagnostics.DiagCode
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagSink
import com.ridemode.app.diagnostics.Outcome
import com.ridemode.app.diagnostics.Subsystem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.coroutines.cancellation.CancellationException

/** Executes side effects. Must be quick and non-blocking: it runs inside [RideController.dispatch]. */
fun interface RideEffectHandler {
    fun handle(effect: RideEffect)
}

class RideController(
    private val handler: RideEffectHandler,
    private val diag: DiagSink,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow<RideState>(RideState.Off)
    val state: StateFlow<RideState> = _state.asStateFlow()

    /** Serialised: events are applied one at a time, in order. Re-entrant for failure handling. */
    @Synchronized
    fun dispatch(event: RideEvent) {
        val t = RideReducer.reduce(_state.value, event)
        if (t.state != _state.value) {
            _state.value = t.state
            diag.record(DiagEvent(now(), Subsystem.STATE, t.state.diagCode(), t.state.diagOutcome()))
        }
        for (effect in t.effects) run(effect)
    }

    private fun run(effect: RideEffect) {
        try {
            handler.handle(effect)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            diag.record(DiagEvent(now(), Subsystem.SERVICE, effect.diagCode(), Outcome.ERROR))
            when (effect) {
                // Could not start: report a fault; the user sees the reason and nothing keeps running.
                RideEffect.StartService -> dispatch(RideEvent.ErrorRaised(FaultReason.SERVICE_ERROR))
                // Release failed: never stay stuck in Stopping. The error is in Diagnostics.
                is RideEffect.RunShutdown -> dispatch(RideEvent.ShutdownComplete)
                RideEffect.ShowPermissionHelp -> Unit
            }
        }
    }
}

internal fun RideState.diagCode(): DiagCode = when (this) {
    RideState.Off -> DiagCode.STATE_OFF
    RideState.Starting -> DiagCode.STATE_STARTING
    RideState.Listening -> DiagCode.STATE_LISTENING
    is RideState.ResponseWindow -> DiagCode.STATE_RESPONSE_WINDOW
    is RideState.InCall -> DiagCode.STATE_IN_CALL
    RideState.WaitingForEarbuds -> DiagCode.STATE_WAITING_EARBUDS
    is RideState.Stopping -> DiagCode.STATE_STOPPING
    is RideState.Fault -> when (reason) {
        FaultReason.STT_INIT_FAILED -> DiagCode.FAULT_STT_INIT_FAILED
        FaultReason.MIC_UNAVAILABLE -> DiagCode.FAULT_MIC_UNAVAILABLE
        FaultReason.PERMISSION_REVOKED -> DiagCode.FAULT_PERMISSION_REVOKED
        FaultReason.TTS_UNAVAILABLE -> DiagCode.FAULT_TTS_UNAVAILABLE
        FaultReason.SERVICE_ERROR -> DiagCode.FAULT_SERVICE_ERROR
    }
}

private fun RideState.diagOutcome(): Outcome = if (this is RideState.Fault) Outcome.ERROR else Outcome.OK

private fun RideEffect.diagCode(): DiagCode = when (this) {
    RideEffect.StartService -> DiagCode.EFFECT_START_SERVICE
    is RideEffect.RunShutdown -> DiagCode.EFFECT_SHUTDOWN
    RideEffect.ShowPermissionHelp -> DiagCode.EFFECT_PERMISSION_HELP
}
