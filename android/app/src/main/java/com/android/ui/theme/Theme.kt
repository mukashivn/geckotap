package com.android.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable

private val GeckoDarkColorScheme = darkColorScheme(
    primary = GeckoGreen,
    onPrimary = GeckoOnGreen,
    primaryContainer = GeckoGreenContainer,
    onPrimaryContainer = GeckoOnGreenContainer,
    secondary = GeckoOnGreenContainer,
    background = Ink,
    onBackground = TextPrimary,
    surface = InkRaised,
    onSurface = TextPrimary,
    surfaceVariant = InkHigh,
    onSurfaceVariant = TextMuted,
    outline = InkOutline,
    error = ErrorRed,
)

/** Approved design is dark-first; no dynamic color so the brand palette is stable on every device. */
@Composable
fun AndroidTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = GeckoDarkColorScheme,
        typography = Typography,
        content = content,
    )
}
