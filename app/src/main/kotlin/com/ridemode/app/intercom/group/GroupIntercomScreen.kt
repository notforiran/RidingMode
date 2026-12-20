package com.ridemode.app.intercom.group

import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridemode.app.intercom.ui.AudioOutputSelectorCard
import com.ridemode.app.intercom.ui.BatteryPill
import com.ridemode.app.intercom.ui.formatDuration
import com.ridemode.app.intercom.ui.rememberIntercomBatteryTelemetry
import com.ridemode.app.settings.IntercomAudioOutput
import com.ridemode.app.ui.RideColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
fun GroupIntercomSection(
    state: GroupState,
    riderName: String,
    onCreateGroup: (groupName: String, pin: String) -> Unit,
    onJoinGroup: (group: DiscoveredGroup, pin: String) -> Unit,
    onRefreshGroups: () -> Unit,
    onStartScanning: () -> Unit,
    onStopScanning: () -> Unit,
    onToggleMute: () -> Unit,
    onSelectAudioOutput: (IntercomAudioOutput) -> Unit,
    onLeaveOrEnd: () -> Unit,
    onClearFeedback: () -> Unit,
) {
    var showCreateDialog by remember { mutableStateOf(false) }
    var selectedGroupToJoin by remember { mutableStateOf<DiscoveredGroup?>(null) }

    DisposableEffect(Unit) {
        onStartScanning()
        onDispose { onStopScanning() }
    }

    LaunchedEffect(state.isSessionActive) {
        if (state.isSessionActive) {
            showCreateDialog = false
            selectedGroupToJoin = null
        }
    }

    if (showCreateDialog) {
        CreateGroupDialog(
            onDismiss = { showCreateDialog = false },
            onConfirm = { gName, pin ->
                showCreateDialog = false
                onCreateGroup(gName, pin)
            },
        )
    }

    selectedGroupToJoin?.let { target ->
        JoinGroupPinDialog(
            group = target,
            feedback = state.authFeedback,
            onDismiss = {
                selectedGroupToJoin = null
                onClearFeedback()
            },
            onJoin = { pin ->
                selectedGroupToJoin = null
                onJoinGroup(target, pin)
            },
        )
    }

    if (state.isSessionActive) {
        ActiveGroupSessionView(
            state = state,
            onToggleMute = onToggleMute,
            onSelectAudioOutput = onSelectAudioOutput,
            onLeaveOrEnd = onLeaveOrEnd,
        )
    } else {
        GroupIdleView(
            state = state,
            riderName = riderName,
            onCreateClick = { showCreateDialog = true },
            onRefreshClick = onRefreshGroups,
            onSelectAudioOutput = onSelectAudioOutput,
            onJoinClick = { group ->
                onClearFeedback()
                selectedGroupToJoin = group
            },
        )
    }
}

@Composable
private fun GroupIdleView(
    state: GroupState,
    riderName: String,
    onCreateClick: () -> Unit,
    onRefreshClick: () -> Unit,
    onSelectAudioOutput: (IntercomAudioOutput) -> Unit,
    onJoinClick: (DiscoveredGroup) -> Unit,
) {
    Surface(color = RideColors.Surface, shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Group Intercom (2–${state.maxMembers})", fontWeight = FontWeight.Bold, fontSize = 17.sp, color = RideColors.TextPrimary)
                Text("Star Mixer", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = RideColors.BlueAccent)
            }
            Text(
                "One rider creates a room (Host); everyone else joins with the PIN. Best stability for 2–4 riders (up to ${state.maxMembers} depending on phone), 100% offline with auto-reconnect.",
                fontSize = 12.sp,
                color = RideColors.TextSecondary,
            )
            Text(
                "Joining as: $riderName",
                fontSize = 12.sp,
                color = RideColors.BlueAccent,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onCreateClick,
                    colors = ButtonDefaults.buttonColors(containerColor = RideColors.BlueStart, contentColor = Color.White),
                    modifier = Modifier.weight(1f).height(52.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Create Group", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onRefreshClick,
                    border = BorderStroke(1.dp, RideColors.BlueAccent),
                    modifier = Modifier.weight(1f).height(52.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Refresh", color = RideColors.BlueAccent, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }

    AudioOutputSelectorCard(
        selected = state.audioOutput,
        activeLabel = state.activeOutputLabel,
        containerColor = RideColors.Surface,
        accentColor = RideColors.BlueAccent,
        onSelect = onSelectAudioOutput,
    )

    Surface(color = RideColors.Surface, shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Nearby Groups", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = RideColors.TextPrimary)
                Text(
                    text = if (state.scanningActive) "Scanning..." else "Paused",
                    fontSize = 12.sp,
                    color = if (state.scanningActive) RideColors.BlueAccent else RideColors.TextSecondary,
                )
            }
            state.authFeedback?.let { msg ->
                Text(msg, fontSize = 13.sp, color = RideColors.AmberWait, fontWeight = FontWeight.Medium)
            }
            if (state.discoveredGroups.isEmpty()) {
                Text(
                    "No active groups nearby. Tap 'Create Group' on the lead rider's phone to start a group room.",
                    fontSize = 13.sp,
                    color = RideColors.TextSecondary,
                )
            } else {
                state.discoveredGroups.forEach { group ->
                    val isFull = group.memberCount >= group.maxMembers
                    Surface(
                        color = RideColors.SurfaceVariant,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    text = group.groupName,
                                    color = RideColors.TextPrimary,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "Host: ${group.hostName} · ${group.memberCount}/${group.maxMembers} riders",
                                    color = RideColors.BlueAccent,
                                    fontSize = 12.sp,
                                )
                            }
                            Button(
                                enabled = !isFull,
                                onClick = { onJoinClick(group) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = RideColors.BlueStart,
                                    contentColor = Color.White,
                                ),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text(if (isFull) "Full" else "Join", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ActiveGroupSessionView(
    state: GroupState,
    onToggleMute: () -> Unit,
    onSelectAudioOutput: (IntercomAudioOutput) -> Unit,
    onLeaveOrEnd: () -> Unit,
) {
    val isHost = state.role == GroupRole.HOST
    val isLive = (state.mode == GroupMode.HOSTING || state.mode == GroupMode.CONNECTED) &&
        !state.pausedForCall &&
        state.error == null
    val accentColor = if (isLive) Color(0xFF22C55E) else Color(0xFFEF4444)
    val brightText = if (isLive) Color(0xFF4ADE80) else Color(0xFFF87171)
    val cardBg = if (isLive) Color(0xFF0C3320) else Color(0xFF361017)

    var showLeaveConfirm by remember { mutableStateOf(false) }
    var nowClockMs by remember { mutableStateOf(System.currentTimeMillis()) }
    var nowMonoMs by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    val battery = rememberIntercomBatteryTelemetry()

    LaunchedEffect(state.sessionStartedAtMonoMs) {
        while (true) {
            nowClockMs = System.currentTimeMillis()
            nowMonoMs = SystemClock.elapsedRealtime()
            delay(1_000L)
        }
    }

    if (showLeaveConfirm) {
        AlertDialog(
            onDismissRequest = { showLeaveConfirm = false },
            title = { Text(if (isHost) "End Group Session?" else "Leave Group?") },
            text = {
                Text(
                    if (isHost) "Ending the group disconnects all ${state.members.size - 1} rider(s) in ${state.groupName}."
                    else "Are you sure you want to leave ${state.groupName}?",
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showLeaveConfirm = false
                        onLeaveOrEnd()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = RideColors.RedStop, contentColor = Color.White),
                ) {
                    Text(if (isHost) "End Group" else "Leave Group")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLeaveConfirm = false }) { Text("Cancel") }
            },
        )
    }

    val statusLine = when {
        state.pausedForCall -> "PAUSED FOR CALL"
        state.mode == GroupMode.HOSTING -> "HOSTING GROUP"
        state.mode == GroupMode.CONNECTED -> "CONNECTED TO GROUP"
        state.mode == GroupMode.RECONNECTING -> "RECONNECTING..."
        else -> "JOINING GROUP..."
    }
    val clockText = remember(nowClockMs) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowClockMs))
    }
    val elapsedSec = ((nowMonoMs - (state.sessionStartedAtMonoMs ?: nowMonoMs)).coerceAtLeast(0L) / 1000L)

    Surface(
        color = cardBg,
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.5f)),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(clockText, fontSize = 32.sp, fontWeight = FontWeight.ExtraBold, color = Color.White)
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BatteryPill("Headset", battery.headsetPercent, brightText, Modifier.weight(1f))
                BatteryPill("Phone", battery.phonePercent, brightText, Modifier.weight(1f))
            }
        }
    }

    Surface(
        color = cardBg,
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(2.dp, accentColor),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                Box(modifier = Modifier.size(12.dp).background(brightText, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(statusLine, fontSize = 19.sp, fontWeight = FontWeight.ExtraBold, color = brightText)
            }
            Text(
                text = "${state.groupName} · ${state.members.size}/${state.maxMembers} riders",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
            if (isHost) {
                Text(
                    text = "Tip: keep Host phone in the middle of the group",
                    fontSize = 11.sp,
                    color = RideColors.TextSecondary,
                )
            }

            // Roster list
            Surface(
                color = Color(0x33000000),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (state.members.isEmpty()) {
                        Text("Waiting for roster...", fontSize = 12.sp, color = RideColors.TextSecondary)
                    } else {
                        state.members.forEach { m ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .size(9.dp)
                                            .background(
                                                when {
                                                    m.isMuted -> RideColors.AmberWait
                                                    m.isSpeaking -> Color(0xFF4ADE80)
                                                    else -> Color(0xFF64748B)
                                                },
                                                CircleShape,
                                            ),
                                    )
                                    Text(
                                        text = m.displayName + if (m.isHost) " (Host)" else "",
                                        color = Color.White,
                                        fontSize = 14.sp,
                                        fontWeight = if (m.isSpeaking) FontWeight.Bold else FontWeight.Medium,
                                    )
                                }
                                Text(
                                    text = when {
                                        m.isMuted -> "Muted"
                                        m.isSpeaking -> "Speaking"
                                        else -> "Ready"
                                    },
                                    fontSize = 11.sp,
                                    color = if (m.isMuted) RideColors.AmberWait else brightText,
                                )
                            }
                        }
                    }
                }
            }

            Button(
                onClick = onToggleMute,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.isMuted) RideColors.AmberWait else RideColors.BlueStart,
                    contentColor = Color.White,
                ),
                modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(if (state.isMuted) "UNMUTE MIC" else "MUTE MIC", fontSize = 17.sp, fontWeight = FontWeight.Bold)
            }

            AudioOutputSelectorCard(
                selected = state.audioOutput,
                activeLabel = state.activeOutputLabel,
                containerColor = Color(0x33000000),
                accentColor = brightText,
                onSelect = onSelectAudioOutput,
            )

            Button(
                onClick = { showLeaveConfirm = true },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626), contentColor = Color.White),
                modifier = Modifier.fillMaxWidth().height(58.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(if (isHost) "End Group" else "Leave Group", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }

            Text(
                text = "Group time  ${formatDuration(elapsedSec)}",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = brightText,
            )
        }
    }
}

@Composable
private fun CreateGroupDialog(
    onDismiss: () -> Unit,
    onConfirm: (groupName: String, pin: String) -> Unit,
) {
    var groupName by remember { mutableStateOf("Ride Group") }
    var pin by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create Group Room") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = groupName,
                    onValueChange = { groupName = it.take(16) },
                    label = { Text("Group name") },
                    singleLine = true,
                )
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.take(12) },
                    label = { Text("Group PIN (4-12 chars)") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                err?.let { Text(it, color = RideColors.RedStop, fontSize = 12.sp) }
            }
        },
        confirmButton = {
            Button(onClick = {
                if (pin.length !in 4..12) err = "PIN must be 4-12 characters"
                else onConfirm(groupName.trim().ifEmpty { "Ride Group" }, pin)
            }) { Text("Start Group") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun JoinGroupPinDialog(
    group: DiscoveredGroup,
    feedback: String?,
    onDismiss: () -> Unit,
    onJoin: (String) -> Unit,
) {
    var pin by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Join ${group.groupName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Host: ${group.hostName} (${group.memberCount}/${group.maxMembers})", fontSize = 12.sp)
                OutlinedTextField(
                    value = pin,
                    onValueChange = { pin = it.take(12) },
                    label = { Text("Group PIN") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                feedback?.let { Text(it, color = RideColors.AmberWait, fontSize = 12.sp) }
            }
        },
        confirmButton = {
            Button(enabled = pin.length in 4..12, onClick = { onJoin(pin) }) {
                Text("Join")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
