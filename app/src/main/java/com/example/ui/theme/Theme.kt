package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val NexlinkDarkColorScheme =
  darkColorScheme(
    primary = ElectricCyan,
    onPrimary = DeepObsidian,
    primaryContainer = CyanContainer,
    onPrimaryContainer = IceWhite,
    secondary = SignalEmerald,
    onSecondary = DeepObsidian,
    secondaryContainer = EmeraldContainer,
    onSecondaryContainer = IceWhite,
    tertiary = AmberPulse,
    error = CoralAlert,
    background = DeepObsidian,
    onBackground = IceWhite,
    surface = NavySurface,
    onSurface = IceWhite,
    surfaceVariant = NavyCard,
    onSurfaceVariant = SlateMuted,
    outline = NavyBorder,
  )

private val NexlinkLightColorScheme =
  lightColorScheme(
    primary = DeepCyanLight,
    onPrimary = LightCard,
    primaryContainer = ElectricCyan.copy(alpha = 0.16f),
    onPrimaryContainer = InkNavy,
    secondary = DeepEmeraldLight,
    onSecondary = LightCard,
    secondaryContainer = SignalEmerald.copy(alpha = 0.16f),
    onSecondaryContainer = InkNavy,
    tertiary = AmberPulse,
    error = CoralAlert,
    background = LightCanvas,
    onBackground = InkNavy,
    surface = LightCard,
    onSurface = InkNavy,
    surfaceVariant = LightCanvas,
    onSurfaceVariant = SlateDark,
    outline = LightBorder,
  )

@Composable
fun NexlinkTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  content: @Composable () -> Unit,
) {
  val colorScheme = if (darkTheme) NexlinkDarkColorScheme else NexlinkLightColorScheme
  MaterialTheme(
    colorScheme = colorScheme,
    typography = NexlinkTypography,
    content = content,
  )
}
