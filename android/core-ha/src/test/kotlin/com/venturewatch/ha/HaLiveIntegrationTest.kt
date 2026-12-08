package com.venturewatch.ha

import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Against the dev Home Assistant from T2. Runs only via `:core-ha:integrationTest`
 * and only when HA_URL is set and the token file exists.
 */
class HaLiveIntegrationTest {
    private val url = System.getenv("HA_URL")
    private val tokenFile = System.getenv("HA_TOKEN_FILE")?.let(::File)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var client: HaWebSocketClient

    @Before
    fun connect() {
        assumeTrue("HA_URL not set", !url.isNullOrBlank())
        assumeTrue("token file missing", tokenFile?.isFile == true)
        client = HaWebSocketClient(OkHttpClient(), scope)
        client.start(url!!, tokenFile!!.readText().trim())
        runBlocking { withTimeout(15_000) { client.state.first { it == HaConnectionState.Connected } } }
    }

    @After
    fun disconnect() {
        if (::client.isInitialized) client.stop()
        scope.cancel()
    }

    @Test
    fun listsLights() = runBlocking {
        val lights = client.getStates().filter { it.entityId.startsWith("light.") }
        assertTrue("expected >= 3 lights, got ${lights.map { it.entityId }}", lights.size >= 3)
        assertTrue("expected a dimmable light", lights.any { it.isDimmable })
    }

    @Test
    fun toggleProducesStateChanged() = runBlocking {
        val porch = client.getStates().first { it.entityId == "light.porch" }
        val expected = if (porch.isOn) "off" else "on"
        val change = async {
            withTimeout(5_000) {
                client.subscribeEvents("state_changed")
                    .mapNotNull { it.asStateChanged() }
                    .first { it.entityId == "light.porch" && it.newState?.state == expected }
            }
        }
        delay(300) // let the subscription reach HA
        client.callService("light", "toggle", target = ServiceTarget("light.porch"))
        assertEquals(expected, change.await().newState!!.state)
        client.callService("light", "toggle", target = ServiceTarget("light.porch")) // restore
    }

    @Test
    fun notifyScriptFiresVentureWatchNotify() = runBlocking {
        val event = async {
            withTimeout(5_000) {
                client.subscribeEvents("venture_watch_notify").first {
                    it.data["tag"]?.jsonPrimitive?.content ==
                        "it-test"
                }
            }
        }
        delay(300)
        client.callService(
            "script",
            "notify_watch",
            buildJsonObject {
                put("title", "Integration")
                put("message", "From HaLiveIntegrationTest")
                put("priority", "high")
                put("tag", "it-test")
            }
        )
        val data = event.await().data
        assertEquals("Integration", data["title"]!!.jsonPrimitive.content)
        assertEquals("high", data["priority"]!!.jsonPrimitive.content)
    }
}
