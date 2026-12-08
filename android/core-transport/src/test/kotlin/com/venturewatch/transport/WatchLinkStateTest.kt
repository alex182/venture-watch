package com.venturewatch.transport

import org.junit.Assert.assertEquals
import org.junit.Test

class WatchLinkStateTest {
    @Test
    fun connectedKeepsName() {
        assertEquals("VentureWatch-8CFC", WatchLinkState.Connected("VentureWatch-8CFC").name)
    }
}
