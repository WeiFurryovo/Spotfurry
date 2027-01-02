package com.weifurry.spotfurry.presentation.theme

import androidx.compose.ui.graphics.Color
import androidx.wear.compose.material3.ColorScheme

internal object SpotfurryColors {
    val OledBlack = Color(0xFF000000)
    val Emerald = Color(0xFF1ED760)
    val EmeraldSoft = Color(0xFF7CF7A3)
    val EmeraldContainer = Color(0xFF10331D)
    val EmeraldBorder = Color(0xFF1E5631)

    val SurfaceLow = Color(0xFF101010)
    val SurfaceCard = Color(0xFF181818)
    val SurfaceElevated = Color(0xFF212121)
    val SurfaceOutline = Color(0xFF303030)
    val VolumeDomeTop = Color(0xFF052410)
    val VolumeDomeBottom = Color(0xFF05180B)
    val VolumePill = Color(0xFF122317)
    val PillDark = Color(0xFF1A1A1A)
    val OutlinedPillBorder = Color(0xFF7A7A7A)

    val TextPrimary = Color(0xFFFFFFFF)
    val TextSecondary = Color(0xFFB3B3B3)

    val InfoBlue = Color(0xFF7CCBFF)
    val InfoContainer = Color(0xFF102838)

    val Amber = Color(0xFFFFD166)
    val AmberContainer = Color(0xFF33260D)

    val Danger = Color(0xFFFF7A70)
    val DangerContainer = Color(0xFF331515)
}

internal val spotfurryColorScheme: ColorScheme =
    ColorScheme(
        primary = SpotfurryColors.Emerald,
        onPrimary = Color(0xFF00210C),
        primaryContainer = SpotfurryColors.EmeraldContainer,
        onPrimaryContainer = Color(0xFFA8FFBF),
        secondary = Color(0xFFB5C7BC),
        onSecondary = Color(0xFF1E2D24),
        secondaryContainer = SpotfurryColors.SurfaceElevated,
        onSecondaryContainer = Color(0xFFDCECE1),
        tertiary = SpotfurryColors.InfoBlue,
        onTertiary = Color(0xFF003249),
        tertiaryContainer = SpotfurryColors.InfoContainer,
        onTertiaryContainer = Color(0xFFC8E9FF),
        error = SpotfurryColors.Danger,
        onError = Color(0xFF470808),
        errorContainer = SpotfurryColors.DangerContainer,
        onErrorContainer = Color(0xFFFFDAD6),
        background = SpotfurryColors.OledBlack,
        onBackground = SpotfurryColors.TextPrimary,
        onSurface = SpotfurryColors.TextPrimary,
        onSurfaceVariant = SpotfurryColors.TextSecondary,
        outline = SpotfurryColors.SurfaceOutline,
        outlineVariant = Color(0xFF232B26),
        surfaceContainerLow = SpotfurryColors.SurfaceLow,
        surfaceContainer = SpotfurryColors.SurfaceCard,
        surfaceContainerHigh = SpotfurryColors.SurfaceElevated,
        primaryDim = Color(0xFF149E46),
        secondaryDim = Color(0xFF334038),
        tertiaryDim = Color(0xFF0E4D6B)
    )
