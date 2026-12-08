package com.venturewatch.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class ProtocolVersionTest {
    @Test
    fun currentVersionIsOne() {
        assertEquals(1, ProtocolVersion.CURRENT)
    }
}
