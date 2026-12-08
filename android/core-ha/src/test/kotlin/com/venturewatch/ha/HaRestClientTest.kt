package com.venturewatch.ha

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class HaRestClientTest {
    private lateinit var server: MockWebServer
    private val client = HaRestClient(OkHttpClient.Builder().readTimeout(1, TimeUnit.SECONDS).build())

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() {
        server.close()
    }

    private fun base() = server.url("/").toString().trimEnd('/')

    private fun respond(code: Int, body: String = "") {
        server.enqueue(MockResponse.Builder().code(code).body(body).build())
    }

    @Test
    fun okWhenApiRunningAndSendsBearerToken() = runTest {
        respond(200, """{"message": "API running."}""")
        assertEquals(ApiCheck.Ok, client.checkApi(base(), "secret-token"))
        val request = server.takeRequest()
        assertEquals("/api/", request.url.encodedPath)
        assertEquals("Bearer secret-token", request.headers["Authorization"])
    }

    @Test
    fun unauthorizedOn401() = runTest {
        respond(401, "401: Unauthorized")
        assertEquals(ApiCheck.Unauthorized, client.checkApi(base(), "bad"))
    }

    @Test
    fun notHomeAssistantOnWrongBodyOr404() = runTest {
        respond(200, "<html>router login</html>")
        assertEquals(ApiCheck.NotHomeAssistant(200), client.checkApi(base(), "t"))
        respond(404)
        assertEquals(ApiCheck.NotHomeAssistant(404), client.checkApi(base(), "t"))
    }

    @Test
    fun httpErrorOnServerError() = runTest {
        respond(502)
        assertEquals(ApiCheck.HttpError(502), client.checkApi(base(), "t"))
    }

    @Test
    fun unreachableWhenNothingListens() = runTest {
        val url = base()
        server.close()
        assertTrue(client.checkApi(url, "t") is ApiCheck.Unreachable)
    }
}
