package com.ridemode.app.settings

enum class InputSource {
    /** Smart Auto (default): automatically uses Bluetooth earbud mic when connected, otherwise phone mic. */
    AUTO,
    /** Always prefer Bluetooth earbud mic when connected. */
    EARBUD_MIC,
    /** Manual override: always keep built-in phone mic to preserve stereo A2DP music quality. */
    PHONE_MIC;

    fun shouldUseEarbudMic(earbudsConnected: Boolean): Boolean =
        earbudsConnected && (this == AUTO || this == EARBUD_MIC)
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
