package com.venturewatch.ha

import org.junit.Assert.assertEquals
import org.junit.Test

class BrightnessTest {
    @Test
    fun haToPercentEdgeCases() {
        assertEquals(0, Brightness.haToPercent(0))
        assertEquals(1, Brightness.haToPercent(1)) // lit light never reads 0%
        assertEquals(50, Brightness.haToPercent(128))
        assertEquals(100, Brightness.haToPercent(254))
        assertEquals(100, Brightness.haToPercent(255))
        assertEquals(0, Brightness.haToPercent(-5))
        assertEquals(100, Brightness.haToPercent(300))
    }

    @Test
    fun percentToHaEdgeCases() {
        assertEquals(0, Brightness.percentToHa(0))
        assertEquals(3, Brightness.percentToHa(1))
        assertEquals(128, Brightness.percentToHa(50))
        assertEquals(255, Brightness.percentToHa(100))
        assertEquals(255, Brightness.percentToHa(150))
    }

    @Test
    fun percentSurvivesRoundTrip() {
        for (p in 1..100) assertEquals(p, Brightness.haToPercent(Brightness.percentToHa(p)))
    }
}
