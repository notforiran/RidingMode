package com.ridemode.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridemode.app.permissions.PermissionStatus
import com.ridemode.app.settings.CallVoiceCapability
import com.ridemode.app.state.RideState
import com.ridemode.app.state.isRunning

@Composable
fun MainScreen(
    state: RideState,
    permissions: PermissionStatus,
    callVoiceCapability: CallVoiceCapability,
    onEngineToggle: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenOnboarding: () -> Unit,
) {
    val running = state.isRunning
    val buttonColor = when {
        state is RideState.Fault -> RideColors.AmberWait
        running -> RideColors.RedStop
        else -> RideColors.GreenStart
    }
    val buttonLabel = if (running) "ENGINE\nSTOP" else "ENGINE\nSTART"

    val statusLine = when (state) {
        RideState.Off -> "Off"
        RideState.Starting -> "Starting..."
        RideState.Listening -> "Listening for \"Ride\""
        is RideState.ResponseWindow -> "Waiting for answer (${state.kind.name.lowercase().replace('_', ' ')})"
        is RideState.InCall -> "In call (TTS muted)"
        RideState.WaitingForEarbuds -> "Waiting for earbuds"
        is RideState.Stopping -> "Stopping..."
        is RideState.Fault -> "Fault: ${state.reason}"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(RideColors.Background)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(16.dp))
            Text(
                text = "RIDE MODE",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = RideColors.TextSecondary,
                letterSpacing = 2.sp,
            )
            Spacer(Modifier.height(12.dp))
            Surface(
                color = RideColors.Surface,
                shape = RoundedCornerShape(12.dp),
            ) {
                Text(
                    text = statusLine,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = when (state) {
                        is RideState.Fault -> RideColors.RedStop
                        RideState.WaitingForEarbuds -> RideColors.AmberWait
                        RideState.Listening -> RideColors.GreenStart
                        else -> RideColors.TextPrimary
                    },
                )
            }

            if (!permissions.essentialGranted) {
                Spacer(Modifier.height(12.dp))
                OutlinedButton(onClick = onOpenOnboarding) {
                    Text("Permissions needed — Open Setup", color = RideColors.AmberWait)
                }
            }

            if (callVoiceCapability == CallVoiceCapability.UNSUPPORTED) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "End call by voice is not supported on this device",
                    color = RideColors.AmberWait,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }

        Button(
            onClick = onEngineToggle,
            shape = CircleShape,
            colors = ButtonDefaults.buttonColors(
                containerColor = buttonColor,
                contentColor = Color.Black,
            ),
            modifier = Modifier.size(220.dp),
        ) {
            Text(
                text = buttonLabel,
                fontSize = 28.sp,
                fontWeight = FontWeight.ExtraBold,
                textAlign = TextAlign.Center,
                lineHeight = 34.sp,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = onOpenSettings,
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("Settings", fontSize = 16.sp, color = RideColors.TextPrimary)
            }
            OutlinedButton(
                onClick = onOpenDiagnostics,
                modifier = Modifier
                    .weight(1f)
                    .height(56.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("Diagnostics", fontSize = 16.sp, color = RideColors.TextPrimary)
            }
        }
    }
}
