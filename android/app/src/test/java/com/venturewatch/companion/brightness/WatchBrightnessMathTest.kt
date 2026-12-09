package com.venturewatch.companion.brightness

import com.venturewatch.protocol.Brightness
import org.junit.Assert.assertEquals
import org.junit.Test

class WatchBrightnessMathTest {
    @Test
    fun darkIsDimAndDaylightIsFull() {
        assertEquals(10, WatchBrightnessMath.levelFor(0f))
        assertEquals(41, WatchBrightnessMath.levelFor(10f))
        assertEquals(70, WatchBrightnessMath.levelFor(100f))
        assertEquals(100, WatchBrightnessMath.levelFor(1_000f))
        assertEquals(100, WatchBrightnessMath.levelFor(80_000f))
        assertEquals(10, WatchBrightnessMath.levelFor(-1f))
    }

    @Test
    fun smallChangesDontFlicker() {
        assertEquals(50, WatchBrightnessMath.follow(null, 50))
        assertEquals(50, WatchBrightnessMath.follow(50, 53))
        assertEquals(55, WatchBrightnessMath.follow(50, 55))
        // The ends are always reached.
        assertEquals(100, WatchBrightnessMath.follow(97, 100))
        assertEquals(10, WatchBrightnessMath.follow(12, 10))
    }

    @Test
    fun theWatchIsSentTheHandLevelOrTheLight() {
        assertEquals(Brightness(0, 40, false), WatchBrightnessMath.message(BrightnessSetting(false, 40), 90))
        assertEquals(Brightness(0, 90, true), WatchBrightnessMath.message(BrightnessSetting(true, 40), 90))
        // Automatic before the first reading (or without a sensor): the hand level.
        assertEquals(Brightness(0, 40, true), WatchBrightnessMath.message(BrightnessSetting(true, 40), null))
    }
}
