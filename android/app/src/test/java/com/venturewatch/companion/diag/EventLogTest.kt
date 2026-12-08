package com.venturewatch.companion.diag

import com.venturewatch.ha.HaConnectionState
import com.venturewatch.protocol.Command
import com.venturewatch.protocol.CommandOp
import com.venturewatch.protocol.Notify
import com.venturewatch.transport.SendResult
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EventLogTest {
    // Shaped like a real HA long-lived token (a JWT), but made up for the test.
    private val token = "eyJhbGciOiJIUzI1NiJ9.eyJpc3MiOiJ0ZXN0LXRva2VuLTEyMyJ9.c2lnbmF0dXJlLXRlc3Qtb25seQ"
    private val otherJwt = "eyJ0eXAiOiJKV1QifQ.eyJzdWIiOiJzb21lb25lIn0.YW5vdGhlci1zaWduYXR1cmU"

    @Test
    fun noFormattedLineEverContainsTheToken() {
        val sunk = mutableListOf<LogEntry>()
        val log = EventLog(clockMs = { 1_000L }, sink = { sunk += it })
        log.addSecret(token)
        val attempts = listOf(
            "raw $token",
            "Authorization: Bearer $token",
            """sending {"type":"auth","access_token":"$token"}""",
            "url http://ha.local:8123/api?token=$token&x=1",
            "token=$token",
            "${token}$token",
            "prefix-$token-suffix",
            "unregistered jwt $otherJwt",
            "Bearer some-opaque-secret-value"
        )
        attempts.forEach { log.log(LogCategory.Error, it) }

        val lines = log.entries.value.map { LogFormat.line(it, ZoneOffset.UTC) } +
            sunk.map { it.text } +
            LogFormat.shareText(log.entries.value, "header", hideHost = null, zone = ZoneOffset.UTC).lines()
        for (line in lines) {
            assertFalse("token leaked: $line", token in line)
            assertFalse("token part leaked: $line", token.substringAfterLast('.') in line)
            assertFalse("jwt leaked: $line", otherJwt in line)
            assertFalse("bearer value leaked: $line", "some-opaque-secret-value" in line)
        }
        assertTrue(log.entries.value.all { Redact.TOKEN in it.text })
    }

    @Test
    fun summariesOfRealPipelineStepsAreTokenFree() {
        val log = EventLog()
        log.addSecret(token)
        log.log(LogCategory.Ha, Summaries.ha(HaConnectionState.AuthFailed("Invalid access token $token")))
        log.log(LogCategory.Notify, Summaries.message(Notify(1, "Door", "token is $token", 1, "door", 0)))
        log.log(LogCategory.Command, Summaries.message(Command(2, "light.kitchen", CommandOp.Set, bri = 40)))
        log.log(LogCategory.Watch, Summaries.result(SendResult.Rejected("busy")))
        assertTrue(log.entries.value.none { token in LogFormat.line(it) })
        assertEquals("cmd set light.kitchen bri=40", log.entries.value[2].text)
    }

    @Test
    fun keepsOnlyTheLast500() {
        var t = 0L
        val log = EventLog(clockMs = { t++ })
        repeat(EventLog.CAPACITY + 25) { log.log(LogCategory.Watch, "line $it") }
        val kept = log.entries.value
        assertEquals(EventLog.CAPACITY, kept.size)
        assertEquals("line 25", kept.first().text)
        assertEquals("line 524", kept.last().text)
        log.clear()
        assertTrue(log.entries.value.isEmpty())
    }

    @Test
    fun hostIsHiddenOnlyWhenSharingAndOnlyIfAsked() {
        val log = EventLog(clockMs = { 0L })
        log.log(LogCategory.Ha, "Home Assistant connecting to http://HomeAssistant.lan:8123")
        assertTrue("homeassistant.lan" in log.entries.value.single().text.lowercase())

        val hidden = LogFormat.shareText(log.entries.value, "h", hideHost = "homeassistant.lan", zone = ZoneOffset.UTC)
        assertFalse("homeassistant.lan" in hidden.lowercase())
        assertTrue("http://[ha-host]:8123" in hidden)

        val shown = LogFormat.shareText(log.entries.value, "h", hideHost = null, zone = ZoneOffset.UTC)
        assertTrue("HomeAssistant.lan" in shown)
    }

    @Test
    fun formatHasTimeCategoryAndText() {
        val e = LogEntry(0L, LogCategory.Command, "cmd toggle light.x")
        assertEquals("1970-01-01 00:00:00.000 CMD cmd toggle light.x", LogFormat.line(e, ZoneOffset.UTC))
    }

    @Test
    fun shortSecretsAreNotRegistered() {
        val log = EventLog()
        log.addSecret("on") // would wreck every line
        log.log(LogCategory.Watch, "light on")
        assertEquals("light on", log.entries.value.single().text)
    }
}
