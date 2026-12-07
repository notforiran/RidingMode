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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridemode.app.R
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
    onOpenIntercom: () -> Unit = {},
) {
    var showCommandsHelp by remember { mutableStateOf(false) }

    val running = state.isRunning
    val accentColor = when {
        state is RideState.Fault -> RideColors.RedStop
        state is RideState.WaitingForEarbuds -> RideColors.AmberWait
        running -> RideColors.BlueAccent
        else -> RideColors.BlueStart
    }
    val buttonColor = when {
        state is RideState.Fault -> RideColors.AmberWait
        running -> RideColors.RedStop
        else -> RideColors.BlueStart
    }
    val buttonLabel = if (running) "ENGINE\nSTOP" else "ENGINE\nSTART"

    val statusLine = when (state) {
        RideState.Off -> "Ready to ride"
        RideState.Starting -> "Starting..."
        RideState.Listening -> "Listening"
        is RideState.ResponseWindow -> "Listening for answer..."
        is RideState.InCall -> "In call (muted)"
        RideState.WaitingForEarbuds -> "Waiting for earbuds"
        is RideState.Stopping -> "Stopping..."
        is RideState.Fault -> "Issue: ${state.reason}"
    }

    val infiniteTransition = rememberInfiniteTransition(label = "ringPulse")
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.90f,
        targetValue = 1.06f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulse",
    )

    if (showCommandsHelp) {
        CommandsHelpDialog(onDismiss = { showCommandsHelp = false })
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF0D1326), RideColors.Background, Color(0xFF07080D)),
                ),
            )
            .systemBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // Header with Intercom headphone icon + natural title + small "?" commands button
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = onOpenIntercom,
                modifier = Modifier.size(48.dp),
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_intercom_headset),
                    contentDescription = "Rider Intercom",
                    tint = RideColors.BlueAccent,
                    modifier = Modifier.size(26.dp),
                )
            }
            Text(
                text = "Ride Mode",
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                color = RideColors.TextPrimary,
            )
            OutlinedButton(
                onClick = { showCommandsHelp = true },
                shape = CircleShape,
                border = BorderStroke(1.dp, RideColors.BlueAccent.copy(alpha = 0.65f)),
                contentPadding = PaddingValues(0.dp),
                modifier = Modifier.size(48.dp),
            ) {
                Text(
                    text = "?",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = RideColors.BlueAccent,
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        Surface(
            color = RideColors.Surface,
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 11.dp),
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
                    fontSize = 16.sp,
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
            InfoChip(
                label = "Mic",
                value = if (route.earbudsConnected && route.inputLabel == "Phone mic") {
                    "Phone mic (Stereo)"
                } else {
                    route.inputLabel
                },
                modifier = Modifier.weight(1f),
            )
            InfoChip(
                label = "Audio",
                value = route.outputLabel,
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
            Spacer(Modifier.height(6.dp))
            Text(
                text = "End call by voice is not supported on this device",
                color = RideColors.RedStop,
                fontSize = 12.sp,
                textAlign = TextAlign.Center,
            )
        }

        // Center ENGINE START / STOP button scaled to always fit safely inside viewport
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.size(248.dp),
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val radiusBase = size.minDimension / 2f
                    val ringScale = if (running) pulse else 0.94f
                    drawCircle(
                        color = buttonColor.copy(alpha = if (running) 0.28f else 0.16f),
                        radius = radiusBase * ringScale,
                        style = Stroke(width = 3f),
                    )
                    drawCircle(
                        color = RideColors.BlueAccent.copy(alpha = if (running) 0.35f else 0.20f),
                        radius = radiusBase * 0.87f,
                        style = Stroke(width = 2f),
                    )
                }

                Button(
                    onClick = onEngineToggle,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = buttonColor,
                        contentColor = Color.White,
                    ),
                    border = BorderStroke(2.dp, Color.White.copy(alpha = 0.25f)),
                    modifier = Modifier.size(196.dp),
                ) {
                    Text(
                        text = buttonLabel,
                        fontSize = 25.sp,
                        fontWeight = FontWeight.ExtraBold,
                        textAlign = TextAlign.Center,
                        lineHeight = 31.sp,
                    )
                }
            }
        }

        // Bottom controls
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(
                onClick = onOpenSettings,
                border = BorderStroke(1.dp, RideColors.BlueStart.copy(alpha = 0.6f)),
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("Settings", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = RideColors.TextPrimary)
            }
            OutlinedButton(
                onClick = onOpenDiagnostics,
                border = BorderStroke(1.dp, RideColors.RedStop.copy(alpha = 0.6f)),
                modifier = Modifier
                    .weight(1f)
                    .height(54.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text("Diagnostics", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = RideColors.TextPrimary)
            }
        }
    }
}

@Composable
private fun InfoChip(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        color = RideColors.Surface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, RideColors.BorderGlow),
        modifier = modifier,
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text = label,
                fontSize = 11.sp,
                color = RideColors.BlueAccent,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = value,
                fontSize = 13.sp,
                color = RideColors.TextSecondary,
                maxLines = 1,
            )
        }
    }
}
