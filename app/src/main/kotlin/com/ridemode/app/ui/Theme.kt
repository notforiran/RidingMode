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
    val Background = Color(0xFF07090F)
    val Surface = Color(0xFF0F141E)
    val SurfaceVariant = Color(0xFF182030)
    val BorderGlow = Color(0xFF1E293B)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextSecondary = Color(0xFF94A3B8)
    val GreenStart = Color(0xFF00F5A0)
    val RedStop = Color(0xFFFF3B5C)
    val AmberWait = Color(0xFFFFB020)
    val BlueAccent = Color(0xFF00E5FF)
}

private val RideDarkColorScheme = darkColorScheme(
    primary = RideColors.BlueAccent,
    secondary = RideColors.GreenStart,
    error = RideColors.RedStop,
    background = RideColors.Background,
    surface = RideColors.Surface,
    surfaceVariant = RideColors.SurfaceVariant,
    onPrimary = Color.Black,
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
