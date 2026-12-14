package com.ridemode.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridemode.app.media.InstalledApp
import com.ridemode.app.permissions.PermissionStatus
import com.ridemode.app.phone.ContactEntry
import com.ridemode.app.settings.CallVoiceCapability
import com.ridemode.app.settings.DefaultSimMode
import com.ridemode.app.settings.InputSource
import com.ridemode.app.settings.IntercomAudioOutput
import com.ridemode.app.settings.RideSettings

@Composable
fun SettingsScreen(
    settings: RideSettings,
    permissions: PermissionStatus,
    installedApps: List<InstalledApp>,
    contacts: List<ContactEntry>,
    isInCall: Boolean,
    onBack: () -> Unit,
    onInputSourceChange: (InputSource) -> Unit,
    onIntercomAudioOutputChange: (IntercomAudioOutput) -> Unit,
    onSimModeChange: (DefaultSimMode) -> Unit,
    onPlayerChange: (String?) -> Unit,
    onToggleNotifApp: (String, Boolean) -> Unit,
    onAddAlias: (alias: String, lookupKey: String) -> Unit,
    onRemoveAlias: (alias: String) -> Unit,
    onRunCallVoiceTest: () -> Unit,
    onOpenOnboarding: () -> Unit,
) {
    var aliasInput by remember { mutableStateOf("") }
    var selectedContactKey by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(RideColors.Background)
            .systemBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = RideColors.TextPrimary)
            TextButton(onClick = onBack) { Text("Back", color = RideColors.BlueAccent, fontSize = 16.sp) }
        }

        // 1. Input Source
        SectionCard("Audio Input Source") {
            InputSource.entries.forEach { src ->
                val label = when (src) {
                    InputSource.AUTO -> "Auto (BT mic when idle/paused — Phone mic for Stereo music + BT mic on 'Ride')"
                    InputSource.EARBUD_MIC -> "Always Bluetooth earbud mic (mono music)"
                    InputSource.PHONE_MIC -> "Phone mic only (manual override — stereo music)"
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onInputSourceChange(src) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = settings.inputSource == src, onClick = { onInputSourceChange(src) })
                    Text(label, color = RideColors.TextPrimary, fontSize = 14.sp)
                }
            }
        }

        // 2. Intercom Audio Output Source (aligned with Audio Input Source)
        SectionCard("Audio Output Source (Intercom)") {
            Text(
                "Controls where Rider Intercom plays incoming voice (also switchable live inside Intercom).",
                color = RideColors.TextSecondary,
                fontSize = 12.sp,
            )
            IntercomAudioOutput.entries.forEach { out ->
                val label = when (out) {
                    IntercomAudioOutput.AUTO -> "Auto (Bluetooth earbuds when connected — Phone speaker otherwise)"
                    IntercomAudioOutput.BLUETOOTH -> "Always Bluetooth earbuds (AirPods / headset)"
                    IntercomAudioOutput.PHONE_SPEAKER -> "Phone speaker only (loudspeaker)"
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onIntercomAudioOutputChange(out) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = settings.intercomAudioOutput == out,
                        onClick = { onIntercomAudioOutputChange(out) },
                    )
                    Text(label, color = RideColors.TextPrimary, fontSize = 14.sp)
                }
            }
        }

        // 2. Default SIM
        SectionCard("Default SIM for Voice Calls") {
            DefaultSimMode.entries.forEach { mode ->
                val label = when (mode) {
                    DefaultSimMode.ASK -> "Ask each time"
                    DefaultSimMode.SIM_1 -> "SIM 1"
                    DefaultSimMode.SIM_2 -> "SIM 2"
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onSimModeChange(mode) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = settings.defaultSimMode == mode, onClick = { onSimModeChange(mode) })
                    Text(label, color = RideColors.TextPrimary, fontSize = 14.sp)
                }
            }
        }

        // 3. Call Voice Capability Test
        SectionCard("End Call by Voice Capability") {
            val capText = when (settings.callVoiceCapability) {
                CallVoiceCapability.UNKNOWN -> "Unknown (not tested on this device yet)"
                CallVoiceCapability.SUPPORTED -> "Supported"
                CallVoiceCapability.UNSUPPORTED -> "Unsupported on this device"
            }
            Text("Status: $capText", color = RideColors.TextSecondary, fontSize = 14.sp)
            Spacer(Modifier.height(6.dp))
            Button(
                onClick = onRunCallVoiceTest,
                enabled = isInCall,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (isInCall) "Test \"Ride, end call\" now (6s)" else "Start a real call to run test")
            }
        }

        // 4. Default Offline Player
        SectionCard("Default Offline Player") {
            val currentLabel = installedApps.firstOrNull { it.packageName == settings.defaultPlayerPackage }?.label
                ?: "Auto (JetAudio if installed)"
            Text("Selected: $currentLabel", color = RideColors.TextSecondary, fontSize = 13.sp)
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = { onPlayerChange(null) }, modifier = Modifier.fillMaxWidth()) {
                Text("Reset to Auto (JetAudio)", color = RideColors.TextPrimary)
            }
            installedApps.take(12).forEach { app ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onPlayerChange(app.packageName) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = settings.defaultPlayerPackage == app.packageName,
                        onClick = { onPlayerChange(app.packageName) },
                    )
                    Text(app.label, color = RideColors.TextPrimary, fontSize = 14.sp)
                }
            }
        }

        // 5. Contact Aliases (English alias -> Contact lookupKey)
        SectionCard("English Contact Aliases") {
            Text(
                "Map an English alias to a non-Latin contact (only lookup key is saved).",
                fontSize = 13.sp,
                color = RideColors.TextSecondary,
            )
            OutlinedTextField(
                value = aliasInput,
                onValueChange = { aliasInput = it },
                label = { Text("English alias (e.g. mom)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            contacts.distinctBy { it.lookupKey }.take(8).forEach { c ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { selectedContactKey = c.lookupKey }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = selectedContactKey == c.lookupKey,
                        onClick = { selectedContactKey = c.lookupKey },
                    )
                    Text(c.displayName, color = RideColors.TextPrimary, fontSize = 14.sp)
                }
            }
            Button(
                onClick = {
                    val key = selectedContactKey
                    if (aliasInput.isNotBlank() && key != null) {
                        onAddAlias(aliasInput, key)
                        aliasInput = ""
                    }
                },
                enabled = aliasInput.isNotBlank() && selectedContactKey != null,
            ) {
                Text("Save Alias")
            }
            settings.contactAliases.forEach { (alias, _) ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("• $alias", color = RideColors.TextPrimary, fontSize = 14.sp)
                    TextButton(onClick = { onRemoveAlias(alias) }) {
                        Text("Remove", color = RideColors.RedStop)
                    }
                }
            }
        }

        // 6. Notification Apps
        SectionCard("Read Notifications From (Default: None)") {
            if (!permissions.notificationListenerEnabled) {
                Text(
                    "Notification Access is disabled. Enable it in Setup to read notifications.",
                    color = RideColors.AmberWait,
                    fontSize = 13.sp,
                )
            }
            installedApps.forEach { app ->
                val checked = settings.selectedNotificationApps.contains(app.packageName)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onToggleNotifApp(app.packageName, !checked) }
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = checked, onCheckedChange = { onToggleNotifApp(app.packageName, it) })
                    Text(app.label, color = RideColors.TextPrimary, fontSize = 14.sp)
                }
            }
        }

        OutlinedButton(
            onClick = onOpenOnboarding,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
        ) {
            Text("Permissions & Battery Setup", color = RideColors.TextPrimary)
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Surface(color = RideColors.Surface, shape = RoundedCornerShape(12.dp)) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, color = RideColors.TextPrimary)
            content()
        }
    }
}
