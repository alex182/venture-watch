package com.venturewatch.companion.ui.lights

import com.venturewatch.companion.ui.lights.LightsViewModel.Companion.nextStep
import org.junit.Assert.assertEquals
import org.junit.Test

class LightsStepTest {
    @Test
    fun stepsUpToNextTen() {
        assertEquals(10, nextStep(0, up = true))
        assertEquals(20, nextStep(10, up = true))
        assertEquals(50, nextStep(43, up = true))
        assertEquals(100, nextStep(95, up = true))
        assertEquals(100, nextStep(100, up = true))
    }

    @Test
    fun stepsDownToPreviousTenButNeverOff() {
        assertEquals(90, nextStep(100, up = false))
        assertEquals(40, nextStep(43, up = false))
        assertEquals(40, nextStep(50, up = false))
        assertEquals(10, nextStep(10, up = false))
        assertEquals(10, nextStep(1, up = false))
        assertEquals(10, nextStep(0, up = false))
    }
}
