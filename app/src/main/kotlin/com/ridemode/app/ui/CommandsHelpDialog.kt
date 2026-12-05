package com.ridemode.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog

@Composable
fun CommandsHelpDialog(onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = RideColors.Surface,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, RideColors.BlueStart.copy(alpha = 0.5f)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 560.dp)
                    .padding(18.dp),
            ) {
                Text(
                    text = "Voice Commands & Guide",
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = RideColors.TextPrimary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Start commands with \"Ride\" (in one sentence or right after the chime).",
                    fontSize = 13.sp,
                    color = RideColors.TextSecondary,
                )
                Spacer(Modifier.height(12.dp))

                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    HelpSection(
                        title = "Ride Control",
                        items = listOf(
                            "\"Ride, stop\" / \"Ride, off\" / \"Ride, power off\" — Turn off Ride Mode & pause music",
                            "\"Ride, cancel\" — Cancel a pending choice",
                        ),
                    )
                    HelpSection(
                        title = "Phone Calls",
                        items = listOf(
                            "\"Ride, call <name>\" — Call a Latin contact or saved English alias",
                            "\"Ride, end call\" / \"hang up\" / \"disconnect\" — End active call (only if supported in Settings)",
                        ),
                    )
                    HelpSection(
                        title = "Quick Answer Windows (No \"Ride\" needed after the beep)",
                        items = listOf(
                            "Incoming call: \"Answer\" / \"Accept\" / \"Pick up\"  or  \"Reject\" / \"Decline\" / \"Ignore\"",
                            "Which SIM?: \"One\" / \"Sim one\"  ·  \"Two\" / \"Sim two\"  ·  \"Cancel\"",
                            "Multiple contacts: \"First\"  ·  \"Second\"  ·  \"Cancel\"",
                            "Confirm name: \"Yes\"  ·  \"No\"",
                        ),
                    )
                    HelpSection(
                        title = "Music & Media",
                        items = listOf(
                            "\"Ride, play\" / \"Ride, play music\" / \"Ride, resume\" — Resume active player or open JetAudio",
                            "\"Ride, pause\" / \"Ride, pause music\" / \"Ride, stop music\" — Pause playback",
                            "\"Ride, next\" / \"Ride, skip\" — Next track",
                            "\"Ride, previous\" / \"Ride, back\" — Previous track",
                            "\"Ride, volume up\" / \"Ride, volume down\" — Adjust media volume",
                            "\"Ride, mute\" / \"Ride, unmute\" — Mute or unmute media",
                        ),
                    )
                    HelpSection(
                        title = "Notes",
                        items = listOf(
                            "• Non-Latin contacts (e.g. Persian): map an English alias in Settings → Contact Aliases.",
                            "• Notifications: only apps checked in Settings are read aloud.",
                            "• If earbuds disconnect, Ride Mode pauses silently until reconnected.",
                        ),
                    )
                }

                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onDismiss,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = RideColors.BlueStart,
                        contentColor = Color.White,
                    ),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth().height(46.dp),
                ) {
                    Text("Close", fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun HelpSection(title: String, items: List<String>) {
    Surface(
        color = RideColors.SurfaceVariant,
        shape = RoundedCornerShape(12.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = RideColors.BlueAccent,
            )
            items.forEach { line ->
                Text(
                    text = line,
                    fontSize = 12.sp,
                    color = RideColors.TextPrimary,
                    lineHeight = 17.sp,
                )
            }
        }
    }
}
