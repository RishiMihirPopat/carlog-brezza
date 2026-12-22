package com.carlog.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgCanvas = Color(0xFF0B1220)
val BgCard = Color(0xFF131D31)
val BgCardAlt = Color(0xFF1A2742)
val AccentSky = Color(0xFF38BDF8)
val StatusGreen = Color(0xFF22C55E)
val StatusAmber = Color(0xFFF59E0B)
val StatusRed = Color(0xFFEF4444)
val TextPrimary = Color(0xFFF1F5F9)
val TextMuted = Color(0xFF94A3B8)

private val DarkScheme = darkColorScheme(
    primary = AccentSky,
    onPrimary = Color(0xFF062030),
    secondary = StatusGreen,
    tertiary = StatusAmber,
    error = StatusRed,
    background = BgCanvas,
    onBackground = TextPrimary,
    surface = BgCard,
    onSurface = TextPrimary,
    surfaceVariant = BgCardAlt,
    onSurfaceVariant = TextMuted,
)

@Composable
fun CarLogTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        content = content,
    )
}
