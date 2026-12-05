package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.alkamel.speeds.model.ThemeMode

private val AlkamelLightColorScheme = lightColorScheme(
    primary = LightPrimary,
    onPrimary = LightOnPrimary,
    primaryContainer = LightPrimaryContainer,
    onPrimaryContainer = LightOnPrimaryContainer,
    secondary = LightSecondary,
    onSecondary = LightOnSecondary,
    secondaryContainer = LightSecondaryContainer,
    onSecondaryContainer = LightOnSecondaryContainer,
    tertiary = LightTertiary,
    onTertiary = LightOnTertiary,
    tertiaryContainer = LightTertiaryContainer,
    onTertiaryContainer = LightOnTertiaryContainer,
    background = LightBackground,
    onBackground = LightOnBackground,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant,
    error = LightError,
    onError = LightOnError,
    errorContainer = LightErrorContainer,
    onErrorContainer = LightOnErrorContainer
)

private val AlkamelDarkColorScheme = darkColorScheme(
    primary = DarkPrimary,
    onPrimary = DarkOnPrimary,
    primaryContainer = DarkPrimaryContainer,
    onPrimaryContainer = DarkOnPrimaryContainer,
    secondary = DarkSecondary,
    onSecondary = DarkOnSecondary,
    secondaryContainer = DarkSecondaryContainer,
    onSecondaryContainer = DarkOnSecondaryContainer,
    tertiary = DarkTertiary,
    onTertiary = DarkOnTertiary,
    tertiaryContainer = DarkTertiaryContainer,
    onTertiaryContainer = DarkOnTertiaryContainer,
    background = DarkBackground,
    onBackground = DarkOnBackground,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant,
    outline = DarkOutline,
    outlineVariant = DarkOutlineVariant,
    error = DarkError,
    onError = DarkOnError,
    errorContainer = DarkErrorContainer,
    onErrorContainer = DarkOnErrorContainer
)

private val AlkamelShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(22.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Immutable
data class AlkamelExtendedColors(
    val downloadAccent: Color,
    val uploadAccent: Color,
    val activeGlow: Color,
    val gaugeTrack: Color,
    val heroStart: Color,
    val heroEnd: Color,
    val activePowerBg: Color,
    val activePowerContent: Color,
    val idlePowerBg: Color,
    val idlePowerContent: Color
)

private val LightExtendedColors = AlkamelExtendedColors(
    downloadAccent = Color(0xFF0284C7),
    uploadAccent = Color(0xFF059669),
    activeGlow = Color(0xFF06B6D4),
    gaugeTrack = Color(0xFFDCE6F4),
    heroStart = Color(0xFFFFFFFF),
    heroEnd = Color(0xFFEAF3FF),
    activePowerBg = Color(0xFF1F4278),
    activePowerContent = Color(0xFFFFFFFF),
    idlePowerBg = Color(0xFFE2ECF8),
    idlePowerContent = Color(0xFF1F4278)
)

private val DarkExtendedColors = AlkamelExtendedColors(
    downloadAccent = Color(0xFF22D3EE),
    uploadAccent = Color(0xFF34D399),
    activeGlow = Color(0xFF22D3EE),
    gaugeTrack = Color(0xFF1F3352),
    heroStart = Color(0xFF112038),
    heroEnd = Color(0xFF0B1526),
    activePowerBg = Color(0xFF06B6D4),
    activePowerContent = Color(0xFF04222D),
    idlePowerBg = Color(0xFF1B2E4B),
    idlePowerContent = Color(0xFFD5E9FF)
)

val LocalAlkamelColors = staticCompositionLocalOf { LightExtendedColors }

@Composable
fun AlkamelSpeedsTheme(
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val useDark = when (themeMode) {
        ThemeMode.SYSTEM -> systemDark
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }

    val colorScheme = if (useDark) AlkamelDarkColorScheme else AlkamelLightColorScheme
    val extendedColors = if (useDark) DarkExtendedColors else LightExtendedColors

    CompositionLocalProvider(LocalAlkamelColors provides extendedColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            shapes = AlkamelShapes,
            content = content
        )
    }
}
