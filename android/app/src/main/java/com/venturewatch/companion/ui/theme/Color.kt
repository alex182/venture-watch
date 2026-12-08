package com.venturewatch.companion.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * Dark, high-contrast palette (see "UI requirements" in the tickets).
 * Every foreground/background pair used by the UI is listed in [ContrastPairs]
 * and checked by ContrastTest: 7:1 for text, 4.5:1 for icons and borders.
 */
object VentureColors {
    val Background = Color(0xFF101114)
    val Surface = Color(0xFF1A1C20)
    val SurfaceRaised = Color(0xFF262931)
    val OnBackground = Color(0xFFF3F4F6)
    val OnSurfaceVariant = Color(0xFFD3D6DC)
    val Outline = Color(0xFFA0A4AC)

    // Venture red, lightened so it passes contrast on dark backgrounds.
    val Primary = Color(0xFFFF9E99)
    val OnPrimary = Color(0xFF2B0000)
    val PrimaryContainer = Color(0xFF5C1612)
    val OnPrimaryContainer = Color(0xFFFFDAD6)

    val Secondary = Color(0xFF9CCAFF)
    val OnSecondary = Color(0xFF002641)

    val Error = Color(0xFFFFB4AB)
    val OnError = Color(0xFF690005)

    // Status colors are always paired with text and an icon shape, never used alone.
    val Good = Color(0xFF7EE787)
    val Warning = Color(0xFFFFD54F)

    // Keyboard / switch-access focus outline.
    val Focus = Color(0xFFFFD54F)
}

/** A foreground/background pair and the minimum contrast it must reach. */
data class ContrastPair(val name: String, val foreground: Color, val background: Color, val minRatio: Double)

const val TEXT_MIN_CONTRAST = 7.0
const val NON_TEXT_MIN_CONTRAST = 4.5

val ContrastPairs: List<ContrastPair> = buildList {
    val surfaces = listOf(
        "background" to VentureColors.Background,
        "surface" to VentureColors.Surface,
        "surfaceRaised" to VentureColors.SurfaceRaised
    )
    for ((bgName, bg) in surfaces) {
        add(ContrastPair("onBackground text on $bgName", VentureColors.OnBackground, bg, TEXT_MIN_CONTRAST))
        add(ContrastPair("onSurfaceVariant text on $bgName", VentureColors.OnSurfaceVariant, bg, TEXT_MIN_CONTRAST))
        add(ContrastPair("primary text on $bgName", VentureColors.Primary, bg, TEXT_MIN_CONTRAST))
        add(ContrastPair("error text on $bgName", VentureColors.Error, bg, TEXT_MIN_CONTRAST))
        add(ContrastPair("good status on $bgName", VentureColors.Good, bg, TEXT_MIN_CONTRAST))
        add(ContrastPair("warning status on $bgName", VentureColors.Warning, bg, TEXT_MIN_CONTRAST))
        add(ContrastPair("secondary on $bgName", VentureColors.Secondary, bg, TEXT_MIN_CONTRAST))
        add(ContrastPair("outline on $bgName", VentureColors.Outline, bg, NON_TEXT_MIN_CONTRAST))
        add(ContrastPair("focus outline on $bgName", VentureColors.Focus, bg, NON_TEXT_MIN_CONTRAST))
    }
    add(ContrastPair("onPrimary on primary", VentureColors.OnPrimary, VentureColors.Primary, TEXT_MIN_CONTRAST))
    add(
        ContrastPair(
            "onPrimaryContainer on primaryContainer",
            VentureColors.OnPrimaryContainer,
            VentureColors.PrimaryContainer,
            TEXT_MIN_CONTRAST
        )
    )
    add(ContrastPair("onSecondary on secondary", VentureColors.OnSecondary, VentureColors.Secondary, TEXT_MIN_CONTRAST))
    add(ContrastPair("onError on error", VentureColors.OnError, VentureColors.Error, TEXT_MIN_CONTRAST))
}
