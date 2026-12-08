package com.venturewatch.companion.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

/** Minimum size for anything you can tap (larger than Material's 48dp). */
val MinTouchTarget = 56.dp

/** Width of the keyboard/switch-access focus outline. */
val FocusOutlineWidth = 4.dp

private val ColorScheme = darkColorScheme(
    primary = VentureColors.Primary,
    onPrimary = VentureColors.OnPrimary,
    primaryContainer = VentureColors.PrimaryContainer,
    onPrimaryContainer = VentureColors.OnPrimaryContainer,
    secondary = VentureColors.Secondary,
    onSecondary = VentureColors.OnSecondary,
    secondaryContainer = VentureColors.SurfaceRaised,
    onSecondaryContainer = VentureColors.OnBackground,
    background = VentureColors.Background,
    onBackground = VentureColors.OnBackground,
    surface = VentureColors.Background,
    onSurface = VentureColors.OnBackground,
    surfaceVariant = VentureColors.SurfaceRaised,
    onSurfaceVariant = VentureColors.OnSurfaceVariant,
    surfaceContainerLowest = VentureColors.Background,
    surfaceContainerLow = VentureColors.Surface,
    surfaceContainer = VentureColors.Surface,
    surfaceContainerHigh = VentureColors.SurfaceRaised,
    surfaceContainerHighest = VentureColors.SurfaceRaised,
    outline = VentureColors.Outline,
    outlineVariant = VentureColors.Outline,
    error = VentureColors.Error,
    onError = VentureColors.OnError
)

/** The app is always dark; there is deliberately no light scheme. */
@Composable
fun VentureTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = ColorScheme, typography = VentureTypography, content = content)
}
