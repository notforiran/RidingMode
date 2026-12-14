package com.ridemode.app.settings

enum class InputSource {
    /**
     * Smart Auto (default):
     * - When music is NOT playing -> uses BT earbud mic continuously (no music to degrade).
     * - When music IS playing -> keeps Phone mic for Stereo A2DP music, switching to BT earbud mic
     *   immediately when "Ride" / an active response window is open, and restoring BT earbud mic
     *   when music pauses/stops.
     */
    AUTO,
    /** Always prefer Bluetooth earbud mic (forces mono HFP audio continuously while Ride Mode runs). */
    EARBUD_MIC,
    /** Manual override: always keep built-in phone mic to preserve stereo A2DP music quality. */
    PHONE_MIC;

    fun shouldUseEarbudMic(
        earbudsConnected: Boolean,
        musicPlaying: Boolean,
        windowOrWakeActive: Boolean,
    ): Boolean {
        if (!earbudsConnected) return false
        return when (this) {
            EARBUD_MIC -> true
            PHONE_MIC -> false
            AUTO -> !musicPlaying || windowOrWakeActive
        }
    }
}

enum class IntercomAudioOutput {
    /** Auto (default): Bluetooth / wired headset when connected, otherwise Phone speaker. */
    AUTO,
    /** Bluetooth earbuds (AirPods / SCO / BLE / A2DP). */
    BLUETOOTH,
    /** Phone speaker (loudspeaker). */
    PHONE_SPEAKER,
}

enum class DefaultSimMode { ASK, SIM_1, SIM_2 }

enum class CallVoiceCapability { UNKNOWN, SUPPORTED, UNSUPPORTED }

data class RideSettings(
    val inputSource: InputSource = InputSource.AUTO,
    val intercomAudioOutput: IntercomAudioOutput = IntercomAudioOutput.AUTO,
    val defaultSimMode: DefaultSimMode = DefaultSimMode.ASK,
    val defaultPlayerPackage: String? = null,
    val selectedNotificationApps: Set<String> = emptySet(),
    /** Maps lowercase English alias -> ContactsContract lookup key (never stores full contact data). */
    val contactAliases: Map<String, String> = emptyMap(),
    val onboardingCompleted: Boolean = false,
    val callVoiceCapability: CallVoiceCapability = CallVoiceCapability.UNKNOWN,
    val callVoiceCapabilityTestedAtMs: Long? = null,
)
