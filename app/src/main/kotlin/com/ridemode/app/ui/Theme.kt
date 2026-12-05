package com.ridemode.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object RideColors {
    val Background = Color(0xFF090B10)
    val Surface = Color(0xFF121622)
    val SurfaceVariant = Color(0xFF1B2234)
    val BorderGlow = Color(0xFF253252)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFF94A3B8)
    val BlueStart = Color(0xFF2563EB)
    val BlueAccent = Color(0xFF38BDF8)
    val RedStop = Color(0xFFEF4444)
    val AmberWait = Color(0xFFF59E0B)
    val GreenOk = Color(0xFF22C55E)
}

private val RideDarkColorScheme = darkColorScheme(
    primary = RideColors.BlueStart,
    secondary = RideColors.BlueAccent,
    error = RideColors.RedStop,
    background = RideColors.Background,
    surface = RideColors.Surface,
    surfaceVariant = RideColors.SurfaceVariant,
    onPrimary = Color.White,
    onBackground = RideColors.TextPrimary,
    onSurface = RideColors.TextPrimary,
    onSurfaceVariant = RideColors.TextSecondary,
)

private val RideTypography = Typography(
    headlineMedium = TextStyle(fontSize = 26.sp, fontWeight = FontWeight.Bold, color = RideColors.TextPrimary),
    titleLarge = TextStyle(fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = RideColors.TextPrimary),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = RideColors.TextPrimary),
    bodyLarge = TextStyle(fontSize = 16.sp, color = RideColors.TextPrimary),
    bodyMedium = TextStyle(fontSize = 14.sp, color = RideColors.TextSecondary),
)

@Composable
fun RideModeTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = RideDarkColorScheme,
        typography = RideTypography,
        content = content,
    )
}
