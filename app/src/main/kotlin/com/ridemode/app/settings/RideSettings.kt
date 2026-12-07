package com.ridemode.app.settings

enum class InputSource {
    /** Smart Auto (default): keeps Stereo A2DP music while idle; switches to BT mic only after hearing "Ride" / active windows. */
    AUTO,
    /** Always prefer Bluetooth earbud mic (forces mono HFP audio continuously while Ride Mode runs). */
    EARBUD_MIC,
    /** Manual override: always keep built-in phone mic to preserve stereo A2DP music quality. */
    PHONE_MIC;

    fun shouldUseContinuousEarbudMic(earbudsConnected: Boolean): Boolean =
        earbudsConnected && this == EARBUD_MIC

    fun shouldUseOnDemandEarbudMic(earbudsConnected: Boolean, windowOrWakeActive: Boolean): Boolean =
        earbudsConnected && (this == EARBUD_MIC || (this == AUTO && windowOrWakeActive))
}

enum class DefaultSimMode { ASK, SIM_1, SIM_2 }

enum class CallVoiceCapability { UNKNOWN, SUPPORTED, UNSUPPORTED }

data class RideSettings(
    val inputSource: InputSource = InputSource.AUTO,
    val defaultSimMode: DefaultSimMode = DefaultSimMode.ASK,
    val defaultPlayerPackage: String? = null,
    val selectedNotificationApps: Set<String> = emptySet(),
    /** Maps lowercase English alias -> ContactsContract lookup key (never stores full contact data). */
    val contactAliases: Map<String, String> = emptyMap(),
    val onboardingCompleted: Boolean = false,
    val callVoiceCapability: CallVoiceCapability = CallVoiceCapability.UNKNOWN,
    val callVoiceCapabilityTestedAtMs: Long? = null,
)
