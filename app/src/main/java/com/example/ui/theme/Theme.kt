package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val NexusDarkScheme = darkColorScheme(
    primary = SignalEmerald,
    onPrimary = TextOnPrimaryDark,
    primaryContainer = SignalEmeraldContainer,
    onPrimaryContainer = SignalEmerald,
    secondary = ElectricCyan,
    onSecondary = TextOnPrimaryDark,
    secondaryContainer = ElectricCyanContainer,
    onSecondaryContainer = ElectricCyan,
    tertiary = SignalAmber,
    onTertiary = TextOnPrimaryDark,
    tertiaryContainer = SignalAmberContainer,
    onTertiaryContainer = SignalAmber,
    error = CoralRose,
    onError = TextOnPrimaryDark,
    errorContainer = CoralRoseContainer,
    onErrorContainer = CoralRose,
    background = ObsidianBg,
    onBackground = TextPrimaryDark,
    surface = ObsidianSurface,
    onSurface = TextPrimaryDark,
    surfaceVariant = ObsidianSurfaceHigh,
    onSurfaceVariant = TextSecondaryDark,
    outline = ObsidianBorder,
    outlineVariant = ObsidianBorder
)

private val LightEmeraldContainer = androidx.compose.ui.graphics.Color(0xFFD1FAE5)

private val NexusLightScheme = lightColorScheme(
    primary = SignalEmeraldDark,
    onPrimary = LightSurface,
    primaryContainer = LightEmeraldContainer,
    onPrimaryContainer = SignalEmeraldDark,
    secondary = ElectricCyan,
    onSecondary = LightSurface,
    secondaryContainer = LightSurfaceHigh,
    onSecondaryContainer = TextPrimaryLight,
    tertiary = SignalAmber,
    onTertiary = LightSurface,
    error = CoralRose,
    onError = LightSurface,
    background = LightBg,
    onBackground = TextPrimaryLight,
    surface = LightSurface,
    onSurface = TextPrimaryLight,
    surfaceVariant = LightSurfaceHigh,
    onSurfaceVariant = TextSecondaryLight,
    outline = LightBorder,
    outlineVariant = LightBorder
)

private val NexusShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun NexusTheme(
    darkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (darkTheme) NexusDarkScheme else NexusLightScheme,
        typography = NexusTypography,
        shapes = NexusShapes,
        content = content
    )
}
