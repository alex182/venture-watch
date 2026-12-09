package com.venturewatch.companion.findphone

import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneFinderTest {
    private val events = mutableListOf<String>()
    private var failStart = false
    private val ringer = object : Ringer {
        override fun start() {
            if (failStart) error("no audio")
            events += "ring"
        }

        override fun stop() {
            events += "quiet"
        }
    }
    private val notice = object : FindPhoneNotice {
        override fun show() {
            events += "notice"
        }

        override fun hide() {
            events += "no notice"
        }
    }

    @Test
    fun ringsUntilStoppedOnce() = runTest {
        val f = PhoneFinder(backgroundScope, ringer, notice)
        assertTrue(f.start("watch"))
        assertTrue(f.start("watch")) // already ringing: nothing again
        assertTrue(f.ringing.value)
        f.stop("app")
        f.stop("watch")
        assertFalse(f.ringing.value)
        assertEquals(listOf("ring", "notice", "quiet", "no notice"), events)
    }

    @Test
    fun stopsByItselfAfterTheTimeout() = runTest {
        val f = PhoneFinder(backgroundScope, ringer, notice, timeoutMs = 60_000)
        f.start("watch")
        advanceTimeBy(59_000)
        assertTrue(f.ringing.value)
        advanceTimeBy(2_000)
        assertFalse(f.ringing.value)
        assertEquals("quiet", events[2])
    }

    @Test
    fun aRingerThatFailsIsReportedAndCleanedUp() = runTest {
        failStart = true
        val f = PhoneFinder(backgroundScope, ringer, notice)
        assertFalse(f.start("watch"))
        assertFalse(f.ringing.value)
        assertEquals(listOf("quiet"), events) // volume put back, no notification
    }
}
