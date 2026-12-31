package com.ezviz.recorder

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Complete Material 3 dark tonal palette harmonized with the CamRecRust logo
 * (Rust Orange ring `#E44D26` / `#FF7A3D` on deep carbon slate `#0E1116`).
 */
object RecorderColors {
    val Background = Color(0xFF0E1116)
    val SurfaceLowest = Color(0xFF0B0D11)
    val SurfaceLow = Color(0xFF13171E)
    val Surface = Color(0xFF171C24)
    val SurfaceHigh = Color(0xFF1E242E)
    val SurfaceHighest = Color(0xFF252D39)
    val SurfaceVariant = Color(0xFF1E2530)

    val Border = Color(0xFF2A3340)
    val BorderSubtle = Color(0xFF212833)

    // Rust-orange primary harmonized with ic_launcher_fg.xml
    val Accent = Color(0xFFFF7A3D)
    val AccentStrong = Color(0xFFE44D26)
    val AccentContainer = Color(0xFF3E1C10)
    val OnAccent = Color(0xFF230A02)
    val OnAccentContainer = Color(0xFFFFD6C4)

    val Recording = Color(0xFF22C55E)
    val RecordingContainer = Color(0xFF0F291E)
    val OnRecordingContainer = Color(0xFF86EFAC)

    val Warning = Color(0xFFF59E0B)
    val WarningContainer = Color(0xFF2E2209)
    val OnWarningContainer = Color(0xFFFCD34D)

    val Danger = Color(0xFFEF4444)
    val DangerContainer = Color(0xFF311417)
    val OnDangerContainer = Color(0xFFFCA5A5)

    val TextPrimary = Color(0xFFF1F5F9)
    val TextSecondary = Color(0xFF9AA7B8)
    val TextMuted = Color(0xFF6B788A)
}

private val RecorderDarkScheme = darkColorScheme(
    primary = RecorderColors.Accent,
    onPrimary = RecorderColors.OnAccent,
    primaryContainer = RecorderColors.AccentContainer,
    onPrimaryContainer = RecorderColors.OnAccentContainer,
    secondary = RecorderColors.Recording,
    onSecondary = Color(0xFF052E16),
    secondaryContainer = RecorderColors.RecordingContainer,
    onSecondaryContainer = RecorderColors.OnRecordingContainer,
    tertiary = RecorderColors.Warning,
    onTertiary = Color(0xFF261900),
    tertiaryContainer = RecorderColors.WarningContainer,
    onTertiaryContainer = RecorderColors.OnWarningContainer,
    background = RecorderColors.Background,
    onBackground = RecorderColors.TextPrimary,
    surface = RecorderColors.Surface,
    onSurface = RecorderColors.TextPrimary,
    surfaceVariant = RecorderColors.SurfaceVariant,
    onSurfaceVariant = RecorderColors.TextSecondary,
    surfaceContainerLowest = RecorderColors.SurfaceLowest,
    surfaceContainerLow = RecorderColors.SurfaceLow,
    surfaceContainer = RecorderColors.Surface,
    surfaceContainerHigh = RecorderColors.SurfaceHigh,
    surfaceContainerHighest = RecorderColors.SurfaceHighest,
    outline = RecorderColors.Border,
    outlineVariant = RecorderColors.BorderSubtle,
    error = RecorderColors.Danger,
    onError = Color.White,
    errorContainer = RecorderColors.DangerContainer,
    onErrorContainer = RecorderColors.OnDangerContainer,
)

private val RecorderShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

private val RecorderTypography = Typography(
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.3).sp,
    ),
    titleLarge = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.2).sp,
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.1.sp,
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal,
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal,
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold,
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.SemiBold,
        fontFamily = FontFamily.Monospace,
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.4.sp,
    ),
)

@Composable
fun RecorderTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = RecorderDarkScheme,
        shapes = RecorderShapes,
        typography = RecorderTypography,
        content = content,
    )
}
