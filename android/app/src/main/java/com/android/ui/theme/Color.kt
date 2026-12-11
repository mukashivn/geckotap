package com.android.ui.theme

import androidx.compose.ui.graphics.Color

// GeckoTap design tokens (specs/001-geckotap-mvp-app/design-map.md, Stitch project 13352852038642382840).
val BgPrimary = Color(0xFF0B0F0E)
val SurfaceCard = Color(0xFF141A18)
val SurfaceElevated = Color(0xFF1C2421)
val BorderSubtle = Color(0xFF26302C)

val GeckoGreen = Color(0xFF6AD227)
val GeckoOnGreen = Color(0xFF0B0F0E)
val GeckoMint = Color(0xFFA8F07A)
val GeckoGreenContainer = Color(0xFF1A330B)
val GeckoGreenTint = Color(0x266AD227)

val TextPrimary = Color(0xFFEAF2EE)
val TextSecondary = Color(0xFF9AA8A2)
val TextDisabled = Color(0xFF5A6661)

val WarnAmber = Color(0xFFF5B83D)
val WarnContainer = Color(0x26F5B83D)
val ErrorRed = Color(0xFFFF5C5C)
val ErrorContainer = Color(0x26FF5C5C)
val InfoBlue = Color(0xFF5CC8FF)
val InfoContainer = Color(0x265CC8FF)

// Compatibility aliases until all screens finish migrating to the design-map names.
val Ink = BgPrimary
val InkRaised = SurfaceCard
val InkHigh = SurfaceElevated
val InkOutline = BorderSubtle
val TextMuted = TextSecondary
val GeckoOnGreenContainer = GeckoMint
