package com.ridemode.app.intercom.group

import com.ridemode.app.intercom.core.IntercomErrorReason
import com.ridemode.app.intercom.core.LinkQuality
import com.ridemode.app.settings.IntercomAudioOutput

enum class GroupRole { NONE, HOST, MEMBER }

enum class GroupMode {
    IDLE,
    SCANNING,
    JOINING,
    HOSTING,
    CONNECTED,
    RECONNECTING,
    ERROR,
}

data class DiscoveredGroup(
    val endpointId: String,
    val groupName: String,
    val hostName: String,
    val memberCount: Int,
    val maxMembers: Int,
    val roomId: Int = 0,
)

data class GroupMemberInfo(
    val memberIdHex: String,
    val displayName: String,
    val isHost: Boolean,
    val isMuted: Boolean,
    val isSpeaking: Boolean = false,
    val linkQuality: LinkQuality = LinkQuality.UNKNOWN,
)

data class GroupState(
    val mode: GroupMode = GroupMode.IDLE,
    val role: GroupRole = GroupRole.NONE,
    val groupName: String = "",
    val displayName: String = "Rider-0000",
    val maxMembers: Int = MAX_GROUP_MEMBERS,
    val discoveredGroups: List<DiscoveredGroup> = emptyList(),
    val members: List<GroupMemberInfo> = emptyList(),
    val isMuted: Boolean = false,
    val pausedForCall: Boolean = false,
    val sessionStartedAtMonoMs: Long? = null,
    val linkQuality: LinkQuality = LinkQuality.UNKNOWN,
    val authFeedback: String? = null,
    val error: IntercomErrorReason? = null,
    val audioOutput: IntercomAudioOutput = IntercomAudioOutput.AUTO,
    val activeOutputLabel: String = "Auto",
    val scanningActive: Boolean = false,
) {
    val isSessionActive: Boolean
        get() = role != GroupRole.NONE && (
            mode == GroupMode.HOSTING ||
                mode == GroupMode.CONNECTED ||
                mode == GroupMode.RECONNECTING ||
                mode == GroupMode.JOINING
            )

    companion object {
        /** Practical offline P2P_STAR room cap (Host + 7 riders = 8 total). */
        const val MAX_GROUP_MEMBERS = 8
    }
}
