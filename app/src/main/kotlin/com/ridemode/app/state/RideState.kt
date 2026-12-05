package com.ridemode.app.state

enum class WindowKind { INCOMING_CALL, AMBIGUITY, SIM_CHOICE, CONFIRM }

enum class StopReason { USER_UI, NOTIFICATION, VOICE, FAULT }

enum class FaultReason { STT_INIT_FAILED, MIC_UNAVAILABLE, PERMISSION_REVOKED, TTS_UNAVAILABLE, SERVICE_ERROR }

/** The single source of truth for what Ride Mode is doing. UI and notification only observe it. */
sealed interface RideState {
    data object Off : RideState
    data object Starting : RideState
    data object Listening : RideState
    data class ResponseWindow(val kind: WindowKind) : RideState
    /** [earbudsPresent] is tracked so the right state is restored when the call ends. */
    data class InCall(val earbudsPresent: Boolean) : RideState
    data object WaitingForEarbuds : RideState
    data class Stopping(val reason: StopReason, val fault: FaultReason?) : RideState
    /** Stopped, all resources released, reason shown to the user. */
    data class Fault(val reason: FaultReason) : RideState
}

/** States in which the microphone / service may be active. */
val RideState.isRunning: Boolean
    get() = when (this) {
        RideState.Starting, RideState.Listening, RideState.WaitingForEarbuds,
        is RideState.ResponseWindow, is RideState.InCall -> true
        RideState.Off, is RideState.Stopping, is RideState.Fault -> false
    }

sealed interface RideEvent {
    data class UiStart(val permissionsOk: Boolean, val activityVisible: Boolean) : RideEvent
    /** Service finished initialising. [earbudsPresent] is the real current state. */
    data class Started(val earbudsPresent: Boolean) : RideEvent
    data class StopRequested(val reason: StopReason) : RideEvent
    /** Sent by the service after every resource has been released. */
    data object ShutdownComplete : RideEvent
    data class WindowRequested(val kind: WindowKind) : RideEvent
    data object WindowClosed : RideEvent
    data object CallActive : RideEvent
    data object CallEnded : RideEvent
    data object EarbudsDisconnected : RideEvent
    data object EarbudsConnected : RideEvent
    data class ErrorRaised(val reason: FaultReason) : RideEvent
}

sealed interface RideEffect {
    /** Start the foreground service. Only ever emitted from a visible-activity start. */
    data object StartService : RideEffect
    /** The ONE shutdown path: release mic, TTS, audio focus, listeners; remove notification. */
    data class RunShutdown(val reason: StopReason) : RideEffect
    data object ShowPermissionHelp : RideEffect
}
