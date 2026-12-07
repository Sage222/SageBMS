package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

@Immutable
data class TelemetryColors(
    val charging: Color,
    val discharging: Color,
    val idle: Color,
    val warning: Color,
    val fault: Color,
    val balancing: Color,
    val cardStroke: Color,
    val gaugeTrack: Color
)

private val DarkTelemetryColors = TelemetryColors(
    charging = PulseEmerald,
    discharging = PulseAmber,
    idle = PulseSky,
    warning = PulseAmber,
    fault = PulseCoral,
    balancing = PulseSky,
    cardStroke = SlateStrokeDark,
    gaugeTrack = Color(0xFF1F2D3C)
)

private val LightTelemetryColors = TelemetryColors(
    charging = PulseEmeraldLight,
    discharging = PulseAmberLight,
    idle = PulseSkyLight,
    warning = PulseAmberLight,
    fault = PulseCoralLight,
    balancing = PulseSkyLight,
    cardStroke = SlateStrokeLight,
    gaugeTrack = Color(0xFFDCE5EF)
)

val LocalTelemetryColors = staticCompositionLocalOf { DarkTelemetryColors }

private val DarkColorScheme = darkColorScheme(
    primary = PulseEmerald,
    onPrimary = PulseOnPrimaryDark,
    primaryContainer = PulseEmeraldContainer,
    onPrimaryContainer = PulseEmerald,
    secondary = PulseSky,
    onSecondary = Color(0xFF042131),
    secondaryContainer = PulseSkyContainer,
    onSecondaryContainer = PulseSky,
    tertiary = PulseAmber,
    onTertiary = Color(0xFF291A02),
    tertiaryContainer = PulseAmberContainer,
    onTertiaryContainer = PulseAmber,
    error = PulseCoral,
    onError = Color.White,
    errorContainer = PulseCoralContainer,
    onErrorContainer = Color(0xFFFFB4BE),
    background = SlateBgDark,
    onBackground = TextPrimaryDark,
    surface = SlateSurfaceDark,
    onSurface = TextPrimaryDark,
    surfaceVariant = SlateSurfaceVariantDark,
    onSurfaceVariant = TextSecondaryDark,
    surfaceContainerHigh = SlateSurfaceHighDark,
    outline = SlateStrokeDark,
    outlineVariant = Color(0xFF1D2B38)
)

private val LightColorScheme = lightColorScheme(
    primary = PulseEmeraldLight,
    onPrimary = Color.White,
    primaryContainer = PulseEmeraldContainerLight,
    onPrimaryContainer = Color(0xFF064E3B),
    secondary = PulseSkyLight,
    onSecondary = Color.White,
    secondaryContainer = PulseSkyContainerLight,
    onSecondaryContainer = Color(0xFF0C4A6E),
    tertiary = PulseAmberLight,
    onTertiary = Color.White,
    error = PulseCoralLight,
    onError = Color.White,
    background = SlateBgLight,
    onBackground = TextPrimaryLight,
    surface = SlateSurfaceLight,
    onSurface = TextPrimaryLight,
    surfaceVariant = SlateSurfaceVariantLight,
    onSurfaceVariant = TextSecondaryLight,
    outline = SlateStrokeLight,
    outlineVariant = Color(0xFFE2E8F0)
)

@Composable
fun CellPulseTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val telemetryColors = if (darkTheme) DarkTelemetryColors else LightTelemetryColors

    CompositionLocalProvider(LocalTelemetryColors provides telemetryColors) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            content = content
        )
    }
}
