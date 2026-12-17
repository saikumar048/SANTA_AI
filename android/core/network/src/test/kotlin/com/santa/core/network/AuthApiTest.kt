package com.santa.core.network

import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class AuthApiTest {
    private val server = MockWebServer()
    private val api = AuthApi(OkHttpClient())
    private val baseUrl get() = "http://${server.hostName}:${server.port}"

    @BeforeEach
    fun start() = server.start()

    @AfterEach
    fun stop() = server.close()

    @Test
    fun `register sends the pairing code and parses tokens`() = runBlocking {
        server.enqueue(
            MockResponse(200, body = """{"access_token":"a","refresh_token":"r","expires_in":900}"""),
        )
        val tokens = DeviceTokens("a", "r", 900)
        assertEquals(AuthResult.Success(tokens), api.register(baseUrl, "device", "code"))
        assertEquals(
            """{"grant":"register","device_id":"device","pairing_code":"code"}""",
            server.takeRequest().body!!.utf8(),
        )
        assertFalse("a" == tokens.toString() || "r\"" in tokens.toString())
    }

    @Test
    fun `every failure has its own result`() = runBlocking {
        val expected = mapOf(
            401 to AuthResult.Rejected,
            429 to AuthResult.Throttled,
            500 to AuthResult.Unexpected,
            200 to AuthResult.Unexpected, // a web page, not a SANTA backend
        )
        for ((code, result) in expected) {
            server.enqueue(MockResponse(code, body = "<html>"))
            assertEquals(result, api.refresh(baseUrl, "r"))
        }
        val url = baseUrl
        server.close()
        assertEquals(AuthResult.Unreachable, api.refresh(url, "r"))
    }
}
