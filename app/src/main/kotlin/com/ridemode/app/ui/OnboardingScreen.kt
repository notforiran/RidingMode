package com.ridemode.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridemode.app.permissions.PermissionStatus

@Composable
fun OnboardingScreen(
    permissions: PermissionStatus,
    onRequestRuntimePermissions: () -> Unit,
    onOpenAppInfo: () -> Unit,
    onOpenNotificationAccess: () -> Unit,
    onOpenBatterySettings: () -> Unit,
    onFinish: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(RideColors.Background)
            .systemBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text("Ride Mode Setup", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = RideColors.TextPrimary)
        Text(
            "100% offline voice assistant for riding. No internet permission, no audio saved.",
            color = RideColors.TextSecondary,
            fontSize = 14.sp,
        )

        SetupCard(
            title = "1. Essential & Call Permissions",
            body = "Microphone (wake word \"Ride\"), Bluetooth Connect (R50i detection), Notifications (service status), Contacts & Phone (voice calling & incoming caller name).",
            status = if (permissions.essentialGranted) "Essential granted" else "Action needed",
            ok = permissions.essentialGranted,
            buttonText = "Grant Runtime Permissions",
            onClick = onRequestRuntimePermissions,
        )

        SetupCard(
            title = "2. Notification & Media Access (Optional)",
            body = "Needed to read selected app notifications and control music sessions (JetAudio / Telegram).\n\nAndroid 13+ sideload step: First tap 'Open App Info' → ⋮ (top right) → 'Allow restricted settings', then tap 'Open Notification Access'.",
            status = if (permissions.notificationListenerEnabled) "Enabled" else "Not enabled",
            ok = permissions.notificationListenerEnabled,
            buttonText = "Open Notification Access",
            onClick = onOpenNotificationAccess,
            secondaryButtonText = "Open App Info (Restricted Settings)",
            onSecondaryClick = onOpenAppInfo,
        )

        SetupCard(
            title = "3. Samsung Battery Optimization",
            body = "One UI may sleep background services. Set Ride Mode to Unrestricted battery so listening does not stop mid-ride.",
            status = if (permissions.batteryOptimizationIgnored) "Unrestricted" else "Recommended",
            ok = permissions.batteryOptimizationIgnored,
            buttonText = "Open Battery Settings",
            onClick = onOpenBatterySettings,
        )

        Surface(color = RideColors.Surface, shape = RoundedCornerShape(12.dp)) {
            Column(Modifier.padding(14.dp)) {
                Text("Known Device Limits", fontWeight = FontWeight.SemiBold, color = RideColors.TextPrimary)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Android may mute the microphone during an active phone call. Use Settings → Call Voice Capability Test during a real call to check if \"Ride, end call\" is supported on this phone.",
                    fontSize = 13.sp,
                    color = RideColors.TextSecondary,
                )
            }
        }

        Button(
            onClick = onFinish,
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            colors = ButtonDefaults.buttonColors(containerColor = RideColors.BlueStart, contentColor = Color.White),
            shape = RoundedCornerShape(14.dp),
        ) {
            Text("Continue to Ride Mode", fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun SetupCard(
    title: String,
    body: String,
    status: String,
    ok: Boolean,
    buttonText: String,
    onClick: () -> Unit,
    secondaryButtonText: String? = null,
    onSecondaryClick: (() -> Unit)? = null,
) {
    Surface(color = RideColors.Surface, shape = RoundedCornerShape(12.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, color = RideColors.TextPrimary)
            Text("Status: $status", fontSize = 13.sp, color = if (ok) RideColors.GreenOk else RideColors.AmberWait)
            Text(body, fontSize = 13.sp, color = RideColors.TextSecondary)
            Button(
                onClick = onClick,
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
            ) {
                Text(buttonText)
            }
            if (secondaryButtonText != null && onSecondaryClick != null) {
                OutlinedButton(
                    onClick = onSecondaryClick,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(secondaryButtonText, color = RideColors.TextPrimary)
                }
            }
        }
    }
}
