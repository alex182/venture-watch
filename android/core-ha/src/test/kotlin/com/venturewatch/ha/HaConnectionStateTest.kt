package com.venturewatch.ha

import org.junit.Assert.assertEquals
import org.junit.Test

class HaConnectionStateTest {
    @Test
    fun authFailedKeepsReason() {
        assertEquals("bad token", HaConnectionState.AuthFailed("bad token").reason)
    }
}
