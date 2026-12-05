package com.ridemode.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridemode.app.audio.AudioRouteState
import com.ridemode.app.diagnostics.DiagEvent
import com.ridemode.app.diagnostics.DiagLine
import com.ridemode.app.permissions.PermissionStatus
import com.ridemode.app.settings.CallVoiceCapability
import com.ridemode.app.state.RideState

@Composable
fun DiagnosticsScreen(
    state: RideState,
    route: AudioRouteState,
    permissions: PermissionStatus,
    callVoiceCapability: CallVoiceCapability,
    wakeCount: Int,
    lastLatencyMs: Long?,
    events: List<DiagEvent>,
    onCopyReport: () -> Unit,
    onBack: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(RideColors.Background)
            .systemBarsPadding()
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Diagnostics", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = RideColors.TextPrimary)
            TextButton(onClick = onBack) { Text("Back", color = RideColors.BlueAccent, fontSize = 16.sp) }
        }

        Surface(color = RideColors.Surface, shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("State: $state", color = RideColors.TextPrimary, fontSize = 14.sp)
                Text("Audio Input: ${route.inputLabel}", color = RideColors.TextSecondary, fontSize = 13.sp)
                Text("Audio Output: ${route.outputLabel}", color = RideColors.TextSecondary, fontSize = 13.sp)
                Text("Call Voice Capability: $callVoiceCapability", color = RideColors.TextSecondary, fontSize = 13.sp)
                Text(
                    "Permissions: essential=${permissions.essentialGranted}, contacts=${permissions.readContacts}, phone=${permissions.callPhone}, notif=${permissions.notificationListenerEnabled}",
                    color = RideColors.TextSecondary,
                    fontSize = 13.sp,
                )
                Text(
                    "Wake count: $wakeCount · Last latency: ${lastLatencyMs?.let { "${it}ms" } ?: "—"}",
                    color = RideColors.TextSecondary,
                    fontSize = 13.sp,
                )
            }
        }

        Button(
            onClick = onCopyReport,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
        ) {
            Text("Copy Report (No PII)")
        }

        Text("Recent Events (${events.size})", fontWeight = FontWeight.SemiBold, color = RideColors.TextPrimary)

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(events.asReversed()) { ev ->
                Text(
                    text = DiagLine.encode(ev),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 11.sp,
                    color = RideColors.TextSecondary,
                )
            }
        }
    }
}
