package com.venturewatch.ha

import kotlin.math.roundToInt

/** Converts between HA brightness (0-255) and percent (0-100), as shown on the phone and the watch. */
object Brightness {
    /** A lit light never shows 0%: HA brightness 1 is 0.4%, which rounds to 1. */
    fun haToPercent(ha: Int): Int {
        val clamped = ha.coerceIn(0, 255)
        if (clamped == 0) return 0
        return (clamped * 100 / 255.0).roundToInt().coerceIn(1, 100)
    }

    /** Percent -> HA brightness, as HA itself converts `brightness_pct`. */
    fun percentToHa(percent: Int): Int = (percent.coerceIn(0, 100) * 255 / 100.0).roundToInt()
}
