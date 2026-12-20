package com.ridemode.app.intercom.ui

import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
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
import androidx.compose.runtime.collectAsState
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
import com.ridemode.app.intercom.core.IntercomErrorReason
import com.ridemode.app.intercom.core.IntercomMode
import com.ridemode.app.intercom.core.IntercomState
import com.ridemode.app.intercom.core.VisibleRider
import com.ridemode.app.intercom.group.GroupIntercomController
import com.ridemode.app.intercom.group.GroupIntercomSection
import com.ridemode.app.intercom.group.GroupMode
import com.ridemode.app.intercom.permissions.IntercomPreconditions
import com.ridemode.app.settings.IntercomAudioOutput
import com.ridemode.app.ui.RideColors

private enum class IntercomTab { DUO, GROUP }

@Composable
fun IntercomScreen(
    viewModel: IntercomViewModel,
    groupController: GroupIntercomController? = null,
    preconditions: IntercomPreconditions,
    onBack: () -> Unit,
    onRequestPermissions: () -> Unit,
    onOpenLocationSettings: () -> Unit,
    onOpenBluetoothSettings: () -> Unit,
    onOpenLoopbackDebug: (() -> Unit)? = null,
) {
    val st by viewModel.state.collectAsState()
    val groupState = groupController?.state?.collectAsState()?.value
    var activeTab by remember {
        mutableStateOf(
            if (groupState?.isSessionActive == true && !st.isSessionActive) IntercomTab.GROUP else IntercomTab.DUO,
        )
    }
    var showVisiblePasswordDialog by remember { mutableStateOf(false) }
    var selectedRiderForPair by remember { mutableStateOf<VisibleRider?>(null) }
    var debugTaps by remember { mutableStateOf(0) }

    LaunchedEffect(st.isSessionActive, groupState?.isSessionActive) {
        if (groupState?.isSessionActive == true) activeTab = IntercomTab.GROUP
        else if (st.isSessionActive) activeTab = IntercomTab.DUO
    }

    LaunchedEffect(activeTab, st.isSessionActive, groupState?.isSessionActive) {
        if (activeTab == IntercomTab.DUO) {
            if (!st.isSessionActive) viewModel.startStandby()
        } else {
            if (!st.isSessionActive) viewModel.stopStandby()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            viewModel.stopStandby()
        }
    }

    LaunchedEffect(preconditions, activeTab) {
        if (st.mode == IntercomMode.ERROR && preconditions.firstBlockingError(requireEarbuds = false) == null) {
            viewModel.clearError()
        }
        if (activeTab == IntercomTab.DUO &&
            preconditions.allPermissionsGranted &&
            preconditions.locationEnabled &&
            preconditions.bluetoothEnabled
        ) {
            viewModel.startStandby()
        }
    }

    LaunchedEffect(st.mode, st.isSessionActive, st.authFeedback) {
        if (st.isSessionActive || st.mode == IntercomMode.VISIBLE) {
            selectedRiderForPair = null
        } else if (st.mode == IntercomMode.IDLE && st.authFeedback?.startsWith("Synced with") == true) {
            selectedRiderForPair = null
        }
    }

    if (showVisiblePasswordDialog) {
        SetVisibilityPasswordDialog(
            onDismiss = { showVisiblePasswordDialog = false },
            onConfirm = { pw ->
                showVisiblePasswordDialog = false
                viewModel.startVisible(pw)
            },
        )
    }

    selectedRiderForPair?.let { target ->
        EnterPairPasswordDialog(
            riderName = target.displayName,
            feedback = st.authFeedback,
            verifying = st.mode == IntercomMode.AUTHENTICATING,
            onDismiss = {
                selectedRiderForPair = null
                viewModel.clearAuthFeedback()
            },
            onConnect = { pw -> viewModel.pairWithRider(target.endpointId, pw) },
        )
    }

    val isDuoLive = st.isSessionActive &&
        st.mode == IntercomMode.CONNECTED &&
        !st.pausedForCall &&
        st.error == null
    val isGroupLive = groupState?.isSessionActive == true &&
        (groupState.mode == GroupMode.HOSTING || groupState.mode == GroupMode.CONNECTED) &&
        !groupState.pausedForCall &&
        groupState.error == null
    val screenBackground = when {
        activeTab == IntercomTab.GROUP && groupState?.isSessionActive == true ->
            if (isGroupLive) Color(0xFF072315) else Color(0xFF280B10)
        activeTab == IntercomTab.DUO && st.isSessionActive ->
            if (isDuoLive) Color(0xFF072315) else Color(0xFF280B10)
        else -> RideColors.Background
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(screenBackground)
            .systemBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Rider Intercom",
                fontSize = 23.sp,
                fontWeight = FontWeight.Bold,
                color = RideColors.TextPrimary,
                modifier = Modifier.clickable { debugTaps++ },
            )
            TextButton(onClick = onBack) { Text("Back", color = RideColors.BlueAccent, fontSize = 16.sp) }
        }

        // Two-mode switcher: Duo (1-on-1) | Group (2+)
        if (groupController != null && groupState != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IntercomModeTabButton(
                    label = "Duo (1-on-1)",
                    selected = activeTab == IntercomTab.DUO,
                    isLive = st.isSessionActive,
                    onClick = { activeTab = IntercomTab.DUO },
                    modifier = Modifier.weight(1f),
                )
                IntercomModeTabButton(
                    label = "Group (2+)",
                    selected = activeTab == IntercomTab.GROUP,
                    isLive = groupState.isSessionActive,
                    onClick = {
                        groupController.syncDisplayName(st.displayName)
                        activeTab = IntercomTab.GROUP
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Permission / environment error banner
        val blocking = (if (activeTab == IntercomTab.GROUP) groupState?.error else st.error)
            ?: preconditions.firstBlockingError(requireEarbuds = false)
        if (blocking != null) {
            ErrorBanner(
                reason = blocking,
                onFix = {
                    when (blocking) {
                        IntercomErrorReason.PERMISSION_MISSING -> onRequestPermissions()
                        IntercomErrorReason.LOCATION_OFF -> onOpenLocationSettings()
                        IntercomErrorReason.BLUETOOTH_OFF,
                        IntercomErrorReason.EARBUDS_NOT_CONNECTED,
                        IntercomErrorReason.AUDIO_ROUTE_FAILED -> onOpenBluetoothSettings()
                        IntercomErrorReason.PLAY_SERVICES_MISSING -> onRequestPermissions()
                    }
                    viewModel.clearError()
                    groupController?.clearFeedback()
                },
            )
        }

        if (!preconditions.allPermissionsGranted) {
            Surface(color = RideColors.Surface, shape = RoundedCornerShape(12.dp)) {
                Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Permissions Needed", fontWeight = FontWeight.SemiBold, color = RideColors.AmberWait)
                    preconditions.permissions.filterNot { it.granted }.forEach { item ->
                        Text("• ${item.title}: ${item.reason}", fontSize = 12.sp, color = RideColors.TextSecondary)
                    }
                    Button(onClick = onRequestPermissions, modifier = Modifier.fillMaxWidth()) {
                        Text("Grant Intercom Permissions")
                    }
                }
            }
        }

        if (activeTab == IntercomTab.GROUP && groupController != null && groupState != null) {
            GroupIntercomSection(
                state = groupState,
                riderName = st.displayName,
                onCreateGroup = { gName, pin -> groupController.createGroup(gName, pin) },
                onJoinGroup = { group, pin -> groupController.joinGroup(group, pin) },
                onRefreshGroups = { groupController.refreshGroups() },
                onStartScanning = { groupController.startScanning() },
                onStopScanning = { groupController.stopScanning() },
                onToggleMute = { groupController.toggleMute() },
                onSelectAudioOutput = {
                    groupController.setAudioOutput(it)
                    viewModel.setAudioOutput(it)
                },
                onLeaveOrEnd = { groupController.leaveOrEndGroup() },
                onClearFeedback = { groupController.clearFeedback() },
            )
        } else {
            when {
                st.isSessionActive -> SessionView(
                    state = st,
                    onToggleMute = { viewModel.toggleMute() },
                    onSelectAudioOutput = { viewModel.setAudioOutput(it) },
                    onEndSession = { viewModel.endSession() },
                )
                st.mode == IntercomMode.VISIBLE -> VisibleView(
                    displayName = st.displayName,
                    remainingSec = st.visibleRemainingSec,
                    failedAttempts = st.visibleFailedAttempts,
                    onStop = { viewModel.stopVisible() },
                )
                else -> IdleView(
                    state = st,
                    onNameChange = { viewModel.setDisplayName(it) },
                    onMakeVisible = { showVisiblePasswordDialog = true },
                    onRefreshNearby = { viewModel.refreshStandby() },
                    onSelectAudioOutput = { viewModel.setAudioOutput(it) },
                    onConnectRider = { rider ->
                        if (rider.isPaired) {
                            viewModel.connectToRider(rider)
                        } else {
                            viewModel.clearAuthFeedback()
                            selectedRiderForPair = rider
                        }
                    },
                    onOpenLoopbackDebug = if (debugTaps >= 5 || st.loopbackActive) onOpenLoopbackDebug else null,
                )
            }
        }
    }
}

@Composable
private fun IdleView(
    state: IntercomState,
    onNameChange: (String) -> Unit,
    onMakeVisible: () -> Unit,
    onRefreshNearby: () -> Unit,
    onSelectAudioOutput: (IntercomAudioOutput) -> Unit,
    onConnectRider: (VisibleRider) -> Unit,
    onOpenLoopbackDebug: (() -> Unit)?,
) {
    Surface(color = RideColors.Surface, shape = RoundedCornerShape(14.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Your Rider Name", fontWeight = FontWeight.SemiBold, color = RideColors.TextPrimary)
            Text(
                "You appear to other riders as: ${state.displayName}",
                fontSize = 12.sp,
                color = RideColors.BlueAccent,
            )
            OutlinedTextField(
                value = state.displayName,
                onValueChange = { onNameChange(it.take(16)) },
                singleLine = true,
                label = { Text("Display name (max 16 chars)") },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = onMakeVisible,
                    colors = ButtonDefaults.buttonColors(containerColor = RideColors.BlueStart, contentColor = Color.White),
                    modifier = Modifier.weight(1f).height(52.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Make me visible", fontWeight = FontWeight.SemiBold)
                }
                OutlinedButton(
                    onClick = onRefreshNearby,
                    border = BorderStroke(1.dp, RideColors.BlueAccent),
                    modifier = Modifier.weight(1f).height(52.dp),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Refresh", color = RideColors.BlueAccent, fontWeight = FontWeight.SemiBold)
                }
            }
            if (state.pairedRiders.isNotEmpty()) {
                Text(
                    "Synced with ${state.pairedRiders.size} rider(s) — no password needed when nearby.",
                    fontSize = 12.sp,
                    color = RideColors.TextSecondary,
                )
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
                Text("Nearby riders", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = RideColors.TextPrimary)
                Text(
                    text = if (state.standbyActive) "Scanning..." else "Paused",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = if (state.standbyActive) RideColors.BlueAccent else RideColors.TextSecondary,
                )
            }
            state.authFeedback?.let { msg ->
                Text(msg, fontSize = 13.sp, color = RideColors.BlueAccent, fontWeight = FontWeight.Medium)
            }
            if (state.visibleRiders.isEmpty()) {
                Text(
                    "No riders nearby right now. Open Rider Intercom on your partner's phone (or tap 'Make me visible' for first-time pairing).",
                    fontSize = 13.sp,
                    color = RideColors.TextSecondary,
                )
            } else {
                state.visibleRiders.forEach { rider ->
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
                                    text = rider.displayName,
                                    color = RideColors.TextPrimary,
                                    fontSize = 16.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = if (rider.isPaired) "Synced · No password needed" else "New rider · 1-time password",
                                    color = if (rider.isPaired) RideColors.BlueAccent else RideColors.TextSecondary,
                                    fontSize = 12.sp,
                                )
                            }
                            Button(
                                onClick = { onConnectRider(rider) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = RideColors.BlueStart,
                                    contentColor = Color.White,
                                ),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text("Connect", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
        }
    }

    if (onOpenLoopbackDebug != null) {
        OutlinedButton(
            onClick = onOpenLoopbackDebug,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                if (state.loopbackActive) "Stop Audio Loopback Test" else "Start Audio Loopback Test (200ms)",
                color = if (state.loopbackActive) RideColors.RedStop else RideColors.TextSecondary,
            )
        }
    }
}

@Composable
private fun VisibleView(displayName: String, remainingSec: Int, failedAttempts: Int, onStop: () -> Unit) {
    val mins = remainingSec / 60
    val secs = remainingSec % 60
    val formatted = "%d:%02d".format(mins, secs)
    Surface(
        color = RideColors.Surface,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, RideColors.BlueStart),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("You are: $displayName", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = RideColors.TextPrimary)
            Text("Visible for $formatted", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = RideColors.BlueAccent)
            Text(
                "Ask your riding partner to tap 'Connect' next to \"$displayName\" in Nearby riders and enter your password.",
                fontSize = 13.sp,
                color = RideColors.TextSecondary,
            )
            if (failedAttempts > 0) {
                Text("Failed attempts: $failedAttempts / 5", fontSize = 12.sp, color = RideColors.AmberWait)
            }
            Button(
                onClick = onStop,
                colors = ButtonDefaults.buttonColors(containerColor = RideColors.RedStop, contentColor = Color.White),
                modifier = Modifier.fillMaxWidth().height(50.dp),
            ) {
                Text("Stop", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun SessionView(
    state: IntercomState,
    onToggleMute: () -> Unit,
    onSelectAudioOutput: (IntercomAudioOutput) -> Unit,
    onEndSession: () -> Unit,
) {
    val peer = state.activePeerName ?: "Rider"
    var showDisconnectConfirm by remember { mutableStateOf(false) }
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

    if (showDisconnectConfirm) {
        AlertDialog(
            onDismissRequest = { showDisconnectConfirm = false },
            title = { Text("Disconnect Intercom?") },
            text = { Text("Are you sure you want to disconnect the intercom session with $peer?") },
            confirmButton = {
                Button(
                    onClick = {
                        showDisconnectConfirm = false
                        onEndSession()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = RideColors.RedStop, contentColor = Color.White),
                ) {
                    Text("Yes, disconnect")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDisconnectConfirm = false }) {
                    Text("Continue call")
                }
            },
        )
    }

    val isConnected = state.mode == IntercomMode.CONNECTED && !state.pausedForCall && state.error == null
    val accentColor = if (isConnected) Color(0xFF22C55E) else Color(0xFFEF4444)
    val brightText = if (isConnected) Color(0xFF4ADE80) else Color(0xFFF87171)
    val cardBg = if (isConnected) Color(0xFF0C3320) else Color(0xFF361017)

    val statusLine = when {
        state.pausedForCall -> "PAUSED FOR CALL"
        state.mode == IntercomMode.CONNECTED -> "CONNECTED"
        state.hasEverConnected -> "DISCONNECTED — RECONNECTING..."
        state.mode == IntercomMode.SEARCHING -> "CONNECTING TO $peer..."
        else -> "STARTING..."
    }

    val clockText = remember(nowClockMs) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowClockMs))
    }
    val elapsedSec = ((nowMonoMs - (state.sessionStartedAtMonoMs ?: nowMonoMs)).coerceAtLeast(0L) / 1000L)
    val elapsedText = formatDuration(elapsedSec)

    // Top digital clock + Headset & Phone battery row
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
            Text(
                text = clockText,
                fontSize = 34.sp,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BatteryPill(
                    label = "Headset",
                    percent = battery.headsetPercent,
                    accent = brightText,
                    modifier = Modifier.weight(1f),
                )
                BatteryPill(
                    label = "Phone",
                    percent = battery.phonePercent,
                    accent = brightText,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }

    // Main green/red connection glow card + center Disconnect + session timer below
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
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(12.dp)
                        .background(brightText, CircleShape),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = statusLine,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.ExtraBold,
                    color = brightText,
                )
            }

            Text("You: ${state.displayName}", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = RideColors.TextSecondary)
            Text("Peer: $peer${if (state.peerMuted) " (muted)" else ""}", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(
                "Link: ${state.linkQuality.label}${state.lastRttMs?.let { " · RTT ${it}ms" } ?: ""}",
                fontSize = 13.sp,
                color = RideColors.TextSecondary,
            )

            Spacer(Modifier.height(4.dp))

            Button(
                onClick = onToggleMute,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (state.isMuted) RideColors.AmberWait else RideColors.BlueStart,
                    contentColor = Color.White,
                ),
                modifier = Modifier.fillMaxWidth().height(58.dp),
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
                onClick = { showDisconnectConfirm = true },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626), contentColor = Color.White),
                modifier = Modifier.fillMaxWidth().height(60.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("Disconnect", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            }

            Text(
                text = "Session time  $elapsedText",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = brightText,
            )
        }
    }
}

@Composable
private fun IntercomModeTabButton(
    label: String,
    selected: Boolean,
    isLive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedButton(
        onClick = onClick,
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) RideColors.BlueAccent else RideColors.TextSecondary.copy(alpha = 0.35f),
        ),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) RideColors.BlueStart.copy(alpha = 0.25f) else RideColors.Surface,
            contentColor = if (selected) Color.White else RideColors.TextSecondary,
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.height(46.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (isLive) {
                Box(modifier = Modifier.size(8.dp).background(Color(0xFF4ADE80), CircleShape))
            }
            Text(
                text = label,
                fontSize = 14.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun AudioOutputSelectorCard(
    selected: IntercomAudioOutput,
    activeLabel: String,
    containerColor: Color,
    accentColor: Color,
    onSelect: (IntercomAudioOutput) -> Unit,
) {
    Surface(
        color = containerColor,
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.35f)),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Audio Output",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = RideColors.TextPrimary,
                )
                Text(
                    text = activeLabel,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = accentColor,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IntercomAudioOutput.entries.forEach { option ->
                    val label = when (option) {
                        IntercomAudioOutput.AUTO -> "Auto"
                        IntercomAudioOutput.BLUETOOTH -> "Bluetooth"
                        IntercomAudioOutput.PHONE_SPEAKER -> "Speaker"
                    }
                    val isSelected = selected == option
                    OutlinedButton(
                        onClick = { onSelect(option) },
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) accentColor else RideColors.TextSecondary.copy(alpha = 0.35f),
                        ),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = if (isSelected) accentColor.copy(alpha = 0.22f) else Color.Transparent,
                            contentColor = if (isSelected) Color.White else RideColors.TextSecondary,
                        ),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.weight(1f).height(42.dp),
                    ) {
                        Text(
                            text = label,
                            fontSize = 13.sp,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun BatteryPill(
    label: String,
    percent: Int?,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = Color(0x33000000),
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(label, fontSize = 11.sp, color = RideColors.TextSecondary)
            Text(
                text = percent?.let { "$it%" } ?: "N/A",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = Color.White,
            )
        }
    }
}

internal fun formatDuration(totalSec: Long): String {
    val hrs = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hrs > 0L) "%d:%02d:%02d".format(hrs, mins, secs) else "%02d:%02d".format(mins, secs)
}

@Composable
private fun ErrorBanner(reason: IntercomErrorReason, onFix: () -> Unit) {
    Surface(
        color = RideColors.Surface,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, RideColors.RedStop),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(reason.message, color = RideColors.RedStop, fontSize = 13.sp, modifier = Modifier.weight(1f))
            TextButton(onClick = onFix) { Text(reason.fixLabel, color = RideColors.BlueAccent) }
        }
    }
}

@Composable
private fun SetVisibilityPasswordDialog(onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var pw1 by remember { mutableStateOf("") }
    var pw2 by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set Visibility Password") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Enter a 4-12 character password twice.", fontSize = 13.sp)
                OutlinedTextField(
                    value = pw1,
                    onValueChange = { pw1 = it.take(12) },
                    label = { Text("Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = pw2,
                    onValueChange = { pw2 = it.take(12) },
                    label = { Text("Confirm password") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                err?.let { Text(it, color = RideColors.RedStop, fontSize = 12.sp) }
            }
        },
        confirmButton = {
            Button(onClick = {
                when {
                    pw1.length !in 4..12 -> err = "Password must be 4-12 characters"
                    pw1 != pw2 -> err = "Passwords do not match"
                    else -> onConfirm(pw1)
                }
            }) { Text("Start") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun EnterPairPasswordDialog(
    riderName: String,
    feedback: String?,
    verifying: Boolean,
    onDismiss: () -> Unit,
    onConnect: (String) -> Unit,
) {
    var pw by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Pair with $riderName") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = pw,
                    onValueChange = { pw = it.take(12) },
                    label = { Text("Password") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                feedback?.let { Text(it, color = RideColors.AmberWait, fontSize = 13.sp) }
            }
        },
        confirmButton = {
            Button(enabled = pw.length in 4..12 && !verifying, onClick = { onConnect(pw) }) {
                Text(if (verifying) "Verifying..." else "Connect")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
