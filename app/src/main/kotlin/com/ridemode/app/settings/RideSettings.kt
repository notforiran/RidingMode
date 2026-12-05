package com.ridemode.app.settings

enum class InputSource {
    /** Always use built-in phone mic to preserve stereo A2DP music quality (default). */
    PHONE_MIC,
    /** Bluetooth earbud mic (forces mono HFP audio and degrades music quality). */
    EARBUD_MIC,
}

enum class DefaultSimMode { ASK, SIM_1, SIM_2 }

enum class CallVoiceCapability { UNKNOWN, SUPPORTED, UNSUPPORTED }

data class RideSettings(
    val inputSource: InputSource = InputSource.PHONE_MIC,
    val defaultSimMode: DefaultSimMode = DefaultSimMode.ASK,
    val defaultPlayerPackage: String? = null,
    val selectedNotificationApps: Set<String> = emptySet(),
    /** Maps lowercase English alias -> ContactsContract lookup key (never stores full contact data). */
    val contactAliases: Map<String, String> = emptyMap(),
    val onboardingCompleted: Boolean = false,
    val callVoiceCapability: CallVoiceCapability = CallVoiceCapability.UNKNOWN,
    val callVoiceCapabilityTestedAtMs: Long? = null,
)
