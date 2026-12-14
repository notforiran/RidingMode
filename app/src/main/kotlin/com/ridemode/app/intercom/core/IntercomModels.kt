package com.ridemode.app.intercom.core

import com.ridemode.app.settings.IntercomAudioOutput

enum class IntercomMode {
    IDLE,
    VISIBLE,
    FINDING,
    AUTHENTICATING,
    CONNECTED,
    SEARCHING,
    ERROR,
}

enum class IntercomErrorReason(val message: String, val fixLabel: String) {
    EARBUDS_NOT_CONNECTED("Connect your earbuds first", "Bluetooth Settings"),
    PERMISSION_MISSING("Required Intercom permissions are missing", "Grant Permissions"),
    LOCATION_OFF("Location services must be enabled for Nearby discovery", "Open Location Settings"),
    PLAY_SERVICES_MISSING("Google Play Services is missing or outdated", "Check Play Services"),
    BLUETOOTH_OFF("Bluetooth is turned off", "Open Bluetooth Settings"),
    AUDIO_ROUTE_FAILED("Could not open Bluetooth headset audio channel (verify Calls audio is ON)", "Bluetooth Settings"),
}

enum class LinkQuality(val label: String) {
    UNKNOWN("Unknown"),
    LOW("Low (Bluetooth)"),
    MEDIUM("Medium"),
    HIGH("High (Wi-Fi)"),
}

data class PairedRider(
    val peerIdHex: String,
    val peerName: String,
    val pairedAtMs: Long,
)

data class VisibleRider(
    val endpointId: String,
    val displayName: String,
    val pairedPeerIdHex: String? = null,
    val acceptingNewPairs: Boolean = false,
    val blockedUntilMs: Long = 0L,
) {
    val isPaired: Boolean get() = pairedPeerIdHex != null
}

data class IntercomState(
    val mode: IntercomMode = IntercomMode.IDLE,
    val displayName: String = "Rider-0000",
    val standbyActive: Boolean = false,
    val visibleRemainingSec: Int = 0,
    val visibleFailedAttempts: Int = 0,
    val visibleRiders: List<VisibleRider> = emptyList(),
    val pairedRiders: List<PairedRider> = emptyList(),
    val activePeerName: String? = null,
    val hasEverConnected: Boolean = false,
    val sessionStartedAtMonoMs: Long? = null,
    val linkQuality: LinkQuality = LinkQuality.UNKNOWN,
    val isMuted: Boolean = false,
    val peerMuted: Boolean = false,
    val pausedForCall: Boolean = false,
    val authFeedback: String? = null,
    val lastRttMs: Long? = null,
    val error: IntercomErrorReason? = null,
    val loopbackActive: Boolean = false,
    val audioOutput: IntercomAudioOutput = IntercomAudioOutput.AUTO,
    val activeOutputLabel: String = "Auto",
) {
    val isSessionActive: Boolean
        get() = mode == IntercomMode.CONNECTED ||
            mode == IntercomMode.SEARCHING ||
            (mode == IntercomMode.AUTHENTICATING && activePeerName != null)
}
