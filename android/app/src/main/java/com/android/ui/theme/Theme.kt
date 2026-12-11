package com.android.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val GeckoDarkColorScheme = darkColorScheme(
    primary = GeckoGreen,
    onPrimary = GeckoOnGreen,
    primaryContainer = GeckoGreen,
    onPrimaryContainer = GeckoOnGreen,
    secondary = GeckoMint,
    onSecondary = GeckoOnGreen,
    secondaryContainer = GeckoGreenContainer,
    onSecondaryContainer = GeckoMint,
    tertiary = InfoBlue,
    onTertiary = BgPrimary,
    background = BgPrimary,
    onBackground = TextPrimary,
    surface = SurfaceCard,
    onSurface = TextPrimary,
    surfaceVariant = SurfaceElevated,
    onSurfaceVariant = TextSecondary,
    outline = BorderSubtle,
    outlineVariant = BorderSubtle,
    error = ErrorRed,
    onError = BgPrimary,
    errorContainer = ErrorContainer,
    onErrorContainer = ErrorRed,
)

private val GeckoShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

/** Approved Stitch design is dark-first with fixed brand tokens across all devices. */
@Composable
fun AndroidTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = GeckoDarkColorScheme,
        typography = Typography,
        shapes = GeckoShapes,
        content = content,
    )
}
