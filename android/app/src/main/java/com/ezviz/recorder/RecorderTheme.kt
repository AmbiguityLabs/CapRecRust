package com.ezviz.recorder

import android.content.Context
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    DARK("Dark"),
    LIGHT("Light"),
}

/**
 * UI-process-only appearance preferences so theme selection never touches `:engine`.
 */
object UiThemePrefs {
    private const val PREFS_NAME = "camrecrust_ui_prefs"
    private const val K_THEME_MODE = "theme_mode"
    private const val K_DYNAMIC_COLOR = "dynamic_color"

    fun loadThemeMode(context: Context): ThemeMode {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(K_THEME_MODE, ThemeMode.SYSTEM.name)
        return try {
            ThemeMode.valueOf(raw ?: ThemeMode.SYSTEM.name)
        } catch (_: IllegalArgumentException) {
            ThemeMode.SYSTEM
        }
    }

    fun saveThemeMode(context: Context, mode: ThemeMode) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(K_THEME_MODE, mode.name)
            .apply()
    }

    fun loadDynamicColor(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(K_DYNAMIC_COLOR, false)
    }

    fun saveDynamicColor(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(K_DYNAMIC_COLOR, enabled)
            .apply()
    }
}

@Immutable
data class SemanticStatusColors(
    val recording: Color,
    val recordingContainer: Color,
    val onRecordingContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val onWarningContainer: Color,
)

private val DarkStatusColors = SemanticStatusColors(
    recording = Color(0xFF22C55E),
    recordingContainer = Color(0xFF0F291E),
    onRecordingContainer = Color(0xFF86EFAC),
    warning = Color(0xFFF59E0B),
    warningContainer = Color(0xFF2E2209),
    onWarningContainer = Color(0xFFFCD34D),
)

private val LightStatusColors = SemanticStatusColors(
    recording = Color(0xFF15803D),
    recordingContainer = Color(0xFFDCFCE7),
    onRecordingContainer = Color(0xFF14532D),
    warning = Color(0xFFB45309),
    warningContainer = Color(0xFFFEF3C7),
    onWarningContainer = Color(0xFF78350F),
)

val LocalStatusColors = staticCompositionLocalOf { DarkStatusColors }

private val BrandDarkScheme = darkColorScheme(
    primary = Color(0xFFFF7A3D),
    onPrimary = Color(0xFF330F00),
    primaryContainer = Color(0xFF4A1F0E),
    onPrimaryContainer = Color(0xFFFFDBCC),
    secondary = Color(0xFFB9C7D8),
    onSecondary = Color(0xFF22303F),
    secondaryContainer = Color(0xFF324152),
    onSecondaryContainer = Color(0xFFD6E4F5),
    tertiary = Color(0xFFF59E0B),
    onTertiary = Color(0xFF2E1B00),
    tertiaryContainer = Color(0xFF3F2B07),
    onTertiaryContainer = Color(0xFFFDE68A),
    background = Color(0xFF0E1116),
    onBackground = Color(0xFFECEFF4),
    surface = Color(0xFF0E1116),
    onSurface = Color(0xFFECEFF4),
    surfaceVariant = Color(0xFF1E2530),
    onSurfaceVariant = Color(0xFF9AA7B8),
    surfaceContainerLowest = Color(0xFF0A0D11),
    surfaceContainerLow = Color(0xFF13171E),
    surfaceContainer = Color(0xFF171C24),
    surfaceContainerHigh = Color(0xFF1E242E),
    surfaceContainerHighest = Color(0xFF262E3A),
    outline = Color(0xFF3A4554),
    outlineVariant = Color(0xFF232B36),
    error = Color(0xFFFF6B6B),
    onError = Color(0xFF3B0909),
    errorContainer = Color(0xFF3C1618),
    onErrorContainer = Color(0xFFFFDAD6),
)

private val BrandLightScheme = lightColorScheme(
    primary = Color(0xFFC2410C),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDBCC),
    onPrimaryContainer = Color(0xFF3D1300),
    secondary = Color(0xFF475569),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE2E8F0),
    onSecondaryContainer = Color(0xFF1E293B),
    tertiary = Color(0xFFB45309),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF451A03),
    background = Color(0xFFF6F8FB),
    onBackground = Color(0xFF111827),
    surface = Color(0xFFF6F8FB),
    onSurface = Color(0xFF111827),
    surfaceVariant = Color(0xFFE7ECF3),
    onSurfaceVariant = Color(0xFF4B5563),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF1F4F9),
    surfaceContainer = Color(0xFFEBEEF4),
    surfaceContainerHigh = Color(0xFFE4E8F0),
    surfaceContainerHighest = Color(0xFFDCE1EB),
    outline = Color(0xFF94A3B8),
    outlineVariant = Color(0xFFD5DCE6),
    error = Color(0xFFB91C1C),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEE2E2),
    onErrorContainer = Color(0xFF7F1D1D),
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
fun RecorderTheme(
    themeMode: ThemeMode = ThemeMode.DARK,
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val darkTheme = when (themeMode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
    }

    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> BrandDarkScheme
        else -> BrandLightScheme
    }

    val statusColors = if (darkTheme) DarkStatusColors else LightStatusColors

    CompositionLocalProvider(LocalStatusColors provides statusColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            shapes = RecorderShapes,
            typography = RecorderTypography,
            content = content,
        )
    }
}
