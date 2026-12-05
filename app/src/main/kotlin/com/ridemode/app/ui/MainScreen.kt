package com.ridemode.app.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridemode.app.audio.AudioRouteState
import com.ridemode.app.permissions.PermissionStatus
import com.ridemode.app.settings.CallVoiceCapability
import com.ridemode.app.state.RideState
import com.ridemode.app.state.isRunning

@Composable
fun MainScreen(
    state: RideState,
    route: AudioRouteState,
    permissions: PermissionStatus,
    callVoiceCapability: CallVoiceCapability,
    onEngineToggle: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenOnboarding: () -> Unit,
) {
    val running = state.isRunning
    val accentColor = when {
        state is RideState.Fault -> RideColors.RedStop
        state is RideState.WaitingForEarbuds -> RideColors.AmberWait
        state is RideState.InCall -> RideColors.BlueAccent
        running -> RideColors.GreenStart
        else -> RideColors.BlueAccent
    }
    val buttonColor = when {
        state is RideState.Fault -> RideColors.AmberWait
        running -> RideColors.RedStop
        else -> RideColors.GreenStart
    }
    val buttonLabel = if (running) "ENGINE\nSTOP" else "ENGINE\nSTART"

    val statusLine = when (state) {
        RideState.Off -> "STANDBY · CORE OFFLINE"
        RideState.Starting -> "IGNITION · LOADING VOICE CORE..."
        RideState.Listening -> "ACTIVE · LISTENING FOR \"RIDE\""
        is RideState.ResponseWindow -> "AWAITING RESPONSE (${state.kind.name.replace('_', ' ')})"
        is RideState.InCall -> "IN CALL · VOICE ASSISTANT MUTED"
        RideState.WaitingForEarbuds -> "PAUSED · WAITING FOR EARBUDS"
        is RideState.Stopping -> "SHUTDOWN · RELEASING AUDIO..."
        is RideState.Fault -> "FAULT · ${state.reason}"
    }

    val infiniteTransition = rememberInfiniteTransition(label = "corePulse")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.88f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF0B101B), RideColors.Background, Color(0xFF05070B)),
                ),
            )
            .padding(horizontal = 22.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Robotic HUD Header
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = "RIDE // AI CO-PILOT",
                fontSize = 15.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                color = RideColors.BlueAccent,
                letterSpacing = 3.sp,
            )
            Spacer(Modifier.height(14.dp))
            Surface(
                color = RideColors.Surface,
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .background(accentColor, CircleShape),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = statusLine,
                        fontSize = 14.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = RideColors.TextPrimary,
                    )
                }
            }

            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TelemetryChip(
                    label = "MIC",
                    value = route.inputLabel,
                    modifier = Modifier.weight(1f),
                )
                TelemetryChip(
                    label = "AUDIO",
                    value = if (route.earbudsConnected) "R50i LINKED" else "NO EARBUDS",
                    modifier = Modifier.weight(1f),
                )
            }

            if (!permissions.essentialGranted) {
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onOpenOnboarding,
                    border = BorderStroke(1.dp, RideColors.AmberWait),
                ) {
                    Text("Permissions needed — Open Setup", color = RideColors.AmberWait)
                }
            }

            if (callVoiceCapability == CallVoiceCapability.UNSUPPORTED) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "End call by voice is not supported on this device",
                    color = RideColors.AmberWait,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                )
            }
        }

        // Reactor / Engine Core Button with animated concentric rings
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(280.dp),
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val radiusBase = size.minDimension / 2f
                val ringScale = if (running) pulse else 0.94f
                drawCircle(
                    color = accentColor.copy(alpha = if (running) 0.22f else 0.10f),
                    radius = radiusBase * ringScale,
                    style = Stroke(width = 3f),
                )
                drawCircle(
                    color = accentColor.copy(alpha = if (running) 0.40f else 0.18f),
                    radius = radiusBase * 0.87f,
                    style = Stroke(width = 2f),
                )
            }

            Button(
                onClick = onEngineToggle,
                shape = CircleShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = buttonColor,
                    contentColor = Color.Black,
                ),
                border = BorderStroke(3.dp, Color.White.copy(alpha = 0.25f)),
                modifier = Modifier.size(210.dp),
            ) {
                Text(
                    text = buttonLabel,
                    fontSize = 27.sp,
                    fontWeight = FontWeight.ExtraBold,
                    textAlign = TextAlign.Center,
                    lineHeight = 33.sp,
                    letterSpacing = 1.sp,
                )
            }
        }

        // Bottom HUD Controls
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = onOpenSettings,
                border = BorderStroke(1.dp, RideColors.BorderGlow),
                modifier = Modifier
                    .weight(1f)
                    .height(58.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("Settings", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = RideColors.TextPrimary)
            }
            OutlinedButton(
                onClick = onOpenDiagnostics,
                border = BorderStroke(1.dp, RideColors.BorderGlow),
                modifier = Modifier
                    .weight(1f)
                    .height(58.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("Diagnostics", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = RideColors.TextPrimary)
            }
        }
    }
}

@Composable
private fun TelemetryChip(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        color = RideColors.Surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, RideColors.BorderGlow),
        modifier = modifier,
    ) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(
                text = label,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace,
                color = RideColors.BlueAccent,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = value,
                fontSize = 12.sp,
                color = RideColors.TextSecondary,
                maxLines = 1,
            )
        }
    }
}
