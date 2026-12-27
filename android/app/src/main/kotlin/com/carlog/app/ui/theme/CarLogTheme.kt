package com.carlog.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// Material 3 Expressive dark palette extracted from the CarLog Brezza design system
val BgCanvas = Color(0xFF121318)
val BgCard = Color(0xFF1E1F25)
val BgSlot = Color(0xFF292A2F)
val BgCardAlt = Color(0xFF444559)

val AccentLavender = Color(0xFFBEC2FF)
val OnAccentLavender = Color(0xFF232A60)
val AccentAqua = Color(0xFF7FD8DA)
val AccentSky = AccentAqua // Backward-compatible alias

val StatusGreen = Color(0xFF6EE7A0)
val StatusAmber = Color(0xFFFF8A4C)
val StatusRed = Color(0xFFFF7A7A)

val TextPrimary = Color(0xFFE4E1E9)
val TextMuted = Color(0xFFC7C5D0)

private val DarkScheme = darkColorScheme(
    primary = AccentLavender,
    onPrimary = OnAccentLavender,
    primaryContainer = BgCardAlt,
    onPrimaryContainer = TextPrimary,
    secondary = AccentAqua,
    onSecondary = Color(0xFF0A2426),
    secondaryContainer = BgCardAlt,
    onSecondaryContainer = TextPrimary,
    tertiary = StatusGreen,
    onTertiary = Color(0xFF0A2616),
    error = StatusRed,
    onError = Color(0xFF2F0C0C),
    background = BgCanvas,
    onBackground = TextPrimary,
    surface = BgCard,
    onSurface = TextPrimary,
    surfaceVariant = BgSlot,
    onSurfaceVariant = TextMuted,
    outline = BgCardAlt,
)

private val CarLogTypography = Typography(
    headlineLarge = TextStyle(
        fontWeight = FontWeight.ExtraBold,
        fontSize = 32.sp,
        lineHeight = 37.sp,
        letterSpacing = (-0.5).sp,
    ),
    headlineMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 24.sp,
        lineHeight = 30.sp,
    ),
    titleLarge = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 25.sp,
    ),
    titleMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    titleSmall = TextStyle(
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 19.sp,
    ),
    bodyMedium = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    bodySmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelMedium = TextStyle(
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
    ),
    labelSmall = TextStyle(
        fontWeight = FontWeight.Normal,
        fontSize = 11.sp,
        lineHeight = 15.sp,
    ),
)

@Composable
fun CarLogTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        typography = CarLogTypography,
        content = content,
    )
}
