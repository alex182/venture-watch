package com.venturewatch.companion.ha

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionWantedTest {
    private val ui = MutableStateFlow(false)
    private val bridge = MutableStateFlow(false)

    @Test
    fun onScreenConnectsAtOnceAndLeavingWaitsForTheGracePeriod() = runTest {
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { connectionWanted(ui, bridge, graceMs = 5_000).collect { seen += it } }
        runCurrent()
        assertEquals(emptyList<Boolean>(), seen) // not known until the grace period passes
        ui.value = true
        runCurrent()
        assertEquals(listOf(true), seen)

        ui.value = false // e.g. turning the phone: back within the grace period
        advanceTimeBy(2_000)
        ui.value = true
        advanceTimeBy(10_000)
        assertEquals(listOf(true), seen)

        ui.value = false
        advanceTimeBy(4_999)
        assertEquals(listOf(true), seen)
        advanceTimeBy(2)
        assertEquals(listOf(true, false), seen)
    }

    @Test
    fun bridgeKeepsItWantedAndStoppingInTheBackgroundIsImmediate() = runTest {
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { connectionWanted(ui, bridge, graceMs = 5_000).collect { seen += it } }
        bridge.value = true
        advanceTimeBy(6_000)
        assertEquals(listOf(true), seen) // app closed, bridge running

        bridge.value = false
        runCurrent()
        assertEquals(listOf(true, false), seen) // Stop from the notification
    }
}
