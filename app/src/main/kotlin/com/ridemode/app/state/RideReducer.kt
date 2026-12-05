package com.ridemode.app.state

import com.ridemode.app.state.RideState.Fault
import com.ridemode.app.state.RideState.InCall
import com.ridemode.app.state.RideState.Listening
import com.ridemode.app.state.RideState.Off
import com.ridemode.app.state.RideState.ResponseWindow
import com.ridemode.app.state.RideState.Starting
import com.ridemode.app.state.RideState.Stopping
import com.ridemode.app.state.RideState.WaitingForEarbuds

data class Transition(val state: RideState, val effects: List<RideEffect> = emptyList())

/** Pure transition function. No Android, no clock, no I/O. Unlisted (state, event) pairs are ignored. */
object RideReducer {

    fun reduce(s: RideState, e: RideEvent): Transition = when (e) {
        is RideEvent.UiStart -> when {
            s !is Off && s !is Fault -> stay(s)
            !e.activityVisible -> stay(s) // Android 15: microphone FGS may only start from a visible app
            !e.permissionsOk -> Transition(s, listOf(RideEffect.ShowPermissionHelp))
            else -> Transition(Starting, listOf(RideEffect.StartService))
        }

        is RideEvent.Started ->
            if (s is Starting) Transition(if (e.earbudsPresent) Listening else WaitingForEarbuds) else stay(s)

        is RideEvent.StopRequested -> shutdown(s, e.reason, fault = null)

        is RideEvent.ErrorRaised -> shutdown(s, StopReason.FAULT, fault = e.reason)

        RideEvent.ShutdownComplete ->
            if (s is Stopping) Transition(s.fault?.let { Fault(it) } ?: Off) else stay(s)

        is RideEvent.WindowRequested -> when {
            s is Listening -> Transition(ResponseWindow(e.kind))
            // An incoming call preempts any other open window.
            s is ResponseWindow && e.kind == WindowKind.INCOMING_CALL && s.kind != WindowKind.INCOMING_CALL ->
                Transition(ResponseWindow(WindowKind.INCOMING_CALL))
            else -> stay(s)
        }

        RideEvent.WindowClosed -> if (s is ResponseWindow) Transition(Listening) else stay(s)

        RideEvent.CallActive -> when (s) {
            Listening, is ResponseWindow -> Transition(InCall(earbudsPresent = true))
            WaitingForEarbuds -> Transition(InCall(earbudsPresent = false))
            else -> stay(s)
        }

        RideEvent.CallEnded ->
            if (s is InCall) Transition(if (s.earbudsPresent) Listening else WaitingForEarbuds) else stay(s)

        RideEvent.EarbudsDisconnected -> when (s) {
            Listening, is ResponseWindow -> Transition(WaitingForEarbuds) // open window is cancelled
            is InCall -> Transition(InCall(earbudsPresent = false))
            else -> stay(s)
        }

        RideEvent.EarbudsConnected -> when (s) {
            WaitingForEarbuds -> Transition(Listening)
            is InCall -> Transition(InCall(earbudsPresent = true))
            else -> stay(s)
        }
    }

    private fun stay(s: RideState) = Transition(s)

    /** Every stop and every fault goes through here: exactly one RunShutdown, idempotent. */
    private fun shutdown(s: RideState, reason: StopReason, fault: FaultReason?): Transition =
        if (s.isRunning) Transition(Stopping(reason, fault), listOf(RideEffect.RunShutdown(reason))) else stay(s)
}
