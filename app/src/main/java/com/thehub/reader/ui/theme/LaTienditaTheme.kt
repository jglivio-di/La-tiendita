package com.thehub.reader.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

object LaTienditaColors {
    val CanvasBackground = Color(0xFF0B0C0F)
    val SurfaceBase = Color(0xFF14161C)
    val SurfaceCard = Color(0xFF1B1E26)
    val SurfaceElevated = Color(0xFF232732)
    val HudGlass = Color(0xEB15171E)
    val BorderSubtle = Color(0x24FFFFFF)
    val AccentGold = Color(0xFFF4B942)
    val AccentCyan = Color(0xFF5CD6FF)
    val TextPrimary = Color(0xFFF2F3F7)
    val TextSecondary = Color(0xFF9EA4B3)
    val ErrorRed = Color(0xFFE5534B)
}

private val EditorialDarkScheme = darkColorScheme(
    primary = LaTienditaColors.AccentGold,
    onPrimary = Color(0xFF1B1403),
    primaryContainer = Color(0xFF3B2D0C),
    onPrimaryContainer = Color(0xFFFFDF96),
    secondary = LaTienditaColors.AccentCyan,
    onSecondary = Color(0xFF042029),
    secondaryContainer = Color(0xFF15323E),
    onSecondaryContainer = Color(0xFFBBEFFF),
    background = LaTienditaColors.CanvasBackground,
    onBackground = LaTienditaColors.TextPrimary,
    surface = LaTienditaColors.SurfaceBase,
    onSurface = LaTienditaColors.TextPrimary,
    surfaceVariant = LaTienditaColors.SurfaceCard,
    onSurfaceVariant = LaTienditaColors.TextSecondary,
    surfaceContainerHigh = LaTienditaColors.SurfaceElevated,
    outline = LaTienditaColors.BorderSubtle,
    error = LaTienditaColors.ErrorRed,
    onError = Color.White
)

private val EditorialTypography = Typography(
    headlineMedium = TextStyle(
        fontSize = 26.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.4).sp
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal
    ),
    labelLarge = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.2.sp
    )
)

@Composable
fun LaTienditaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = EditorialDarkScheme,
        typography = EditorialTypography,
        content = content
    )
}
