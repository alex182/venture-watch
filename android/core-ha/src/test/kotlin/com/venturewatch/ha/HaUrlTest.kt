package com.venturewatch.ha

import org.junit.Assert.assertEquals
import org.junit.Test

class HaUrlTest {
    private fun valid(input: String) = HaUrl.validate(input) as UrlValidation.Valid

    private fun problem(input: String) = (HaUrl.validate(input) as UrlValidation.Invalid).problem

    @Test
    fun acceptsHttpAndHttpsAndNormalizes() {
        assertEquals(
            UrlValidation.Valid("http://homeassistant:8123", false),
            HaUrl.validate("http://homeassistant:8123")
        )
        assertEquals("https://ha.example.com", valid("  HTTPS://HA.Example.com/  ").url)
        assertEquals(true, valid("https://ha.example.com").isHttps)
        assertEquals("http://192.168.1.5:8123", valid("http://192.168.1.5:8123/").url)
        assertEquals("https://example.com/ha", valid("https://example.com/ha/").url)
        assertEquals("http://[fe80::1]:8123", valid("http://[fe80::1]:8123").url)
    }

    @Test
    fun rejectsBadInputWithASpecificReason() {
        assertEquals(UrlProblem.Empty, problem("   "))
        assertEquals(UrlProblem.MissingScheme, problem("homeassistant.local:8123"))
        assertEquals(UrlProblem.UnsupportedScheme, problem("ftp://ha.local"))
        assertEquals(UrlProblem.UnsupportedScheme, problem("ws://ha.local:8123"))
        assertEquals(UrlProblem.MissingHost, problem("http://"))
        assertEquals(UrlProblem.HasQueryOrFragment, problem("http://ha.local:8123/?x=1"))
        assertEquals(UrlProblem.HasQueryOrFragment, problem("http://ha.local:8123/#lovelace"))
        assertEquals(UrlProblem.Malformed, problem("http://ha local:8123"))
    }
}
