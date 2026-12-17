package com.santa.core.network

import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Real OkHttp against a local mock server. */
class SantaConnectionTest {
    private val server = MockWebServer()
    private val client = OkHttpClient()
    private val fast = ConnectionTimings(
        pingInterval = 1.minutes,
        firstBackoff = 20.milliseconds,
        maxBackoff = 50.milliseconds,
    )

    private class Tokens(vararg values: AccessToken) : AccessTokenSource {
        private val queue = ArrayDeque(values.toList())
        var invalidated = 0

        override suspend fun accessToken(): AccessToken =
            if (queue.size > 1) queue.removeFirst() else queue.first()

        override suspend fun invalidate() {
            invalidated++
        }
    }

    private class Handler : ConnectionHandler {
        val connects = Channel<Unit>(Channel.UNLIMITED)
        val messages = Channel<ServerMessage>(Channel.UNLIMITED)

        override suspend fun onConnected() {
            connects.send(Unit)
        }

        override suspend fun onMessage(message: ServerMessage) {
            messages.send(message)
        }
    }

    private class ServerSide : WebSocketListener() {
        val sockets = Channel<WebSocket>(Channel.UNLIMITED)
        val received = Channel<String>(Channel.UNLIMITED)

        override fun onOpen(webSocket: WebSocket, response: Response) {
            sockets.trySend(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            received.trySend(text)
        }

        // Without this the closing handshake never finishes and the mock server cannot stop.
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }

    private val serverSide = ServerSide()
    private val handler = Handler()

    private fun upgrade() = MockResponse.Builder().webSocketUpgrade(serverSide).build()

    private fun status(code: Int) = MockResponse.Builder().code(code).build()

    private val baseUrl get() = "http://${server.hostName}:${server.port}"

    @BeforeEach
    fun start() = server.start()

    @AfterEach
    fun stop() {
        client.dispatcher.cancelAll()
        server.close()
    }

    private fun withConnection(
        tokens: AccessTokenSource = Tokens(AccessToken.Available("token-1")),
        timings: ConnectionTimings = fast,
        block: suspend (SantaConnection, Job) -> Unit,
    ) = runBlocking {
        withTimeout(10.seconds) {
            val connection = SantaConnection(client, tokens, timings)
            val job = launch { connection.run(baseUrl, "session", handler) }
            block(connection, job)
            job.cancelAndJoin()
            assertEquals(LinkState.IDLE, connection.state.value)
        }
    }

    private val delta =
        """{"protocol_version":"1","message_id":"m","session_id":"s","timestamp":"t",""" +
            """"type":"assistant_text_delta","payload":{"reply_to":"r","index":0,"text":"నమ"}}"""

    @Test
    fun `authenticates with a header and exchanges messages`() {
        server.enqueue(upgrade())
        withConnection { connection, _ ->
            handler.connects.receive()
            val request = server.takeRequest()
            assertEquals("Bearer token-1", request.headers["Authorization"])
            assertEquals("/v1/ws", request.target)

            assertTrue(connection.send(OutgoingText("id", "session", UserTextPayload("హాయ్", "te", 0))))
            assertTrue("హాయ్" in serverSide.received.receive())

            serverSide.sockets.receive().send(delta)
            val message = handler.messages.receive() as ServerMessage.TextDelta
            assertEquals("నమ", message.payload.text)
        }
    }

    @Test
    fun `reports unreachable and recovers by itself when the server returns`() {
        server.enqueue(status(503))
        server.enqueue(status(503))
        server.enqueue(upgrade())
        withConnection { connection, _ ->
            connection.state.first { it == LinkState.UNREACHABLE }
            assertFalse(connection.send(OutgoingText("id", "session", UserTextPayload("x", "auto", 0))))
            connection.state.first { it == LinkState.CONNECTED }
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `reconnects after the server drops an open connection`() {
        server.enqueue(upgrade())
        server.enqueue(upgrade())
        withConnection { _, _ ->
            handler.connects.receive()
            serverSide.sockets.receive().close(1001, "restarting")
            handler.connects.receive()
        }
    }

    @Test
    fun `refreshes an expired token without waiting or reporting trouble`() {
        server.enqueue(status(401))
        server.enqueue(upgrade())
        val tokens = Tokens(AccessToken.Available("old"), AccessToken.Available("new"))
        withConnection(tokens, fast.copy(firstBackoff = 1.minutes, maxBackoff = 1.minutes)) { _, _ ->
            handler.connects.receive()
        }
        assertEquals(1, tokens.invalidated)
        assertEquals("Bearer old", server.takeRequest().headers["Authorization"])
        assertEquals("Bearer new", server.takeRequest().headers["Authorization"])
    }

    @Test
    fun `stops when the device is not paired`() {
        withConnection(Tokens(AccessToken.NotPaired)) { _, job -> job.join() }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `retryNow skips the backoff`() {
        server.enqueue(status(503))
        server.enqueue(upgrade())
        withConnection(timings = fast.copy(firstBackoff = 1.minutes, maxBackoff = 1.minutes)) { c, _ ->
            c.state.first { it == LinkState.UNREACHABLE }
            c.retryNow()
            handler.connects.receive()
        }
    }

    @Test
    fun `a silent server is detected by the missing pong`() {
        server.enqueue(upgrade())
        server.enqueue(upgrade())
        val timings = fast.copy(pingInterval = 50.milliseconds, pongTimeout = 50.milliseconds)
        withConnection(timings = timings) { _, _ ->
            handler.connects.receive()
            assertTrue("\"ping\"" in serverSide.received.receive())
            handler.connects.receive()
        }
    }

    @Test
    fun `backoff grows and stays within its cap`() {
        val timings = ConnectionTimings()
        assertTrue(timings.backoff(1) in 800.milliseconds..1.seconds)
        assertTrue(timings.backoff(4) in 6.4.seconds..8.seconds)
        assertTrue(timings.backoff(1000) in 24.seconds..30.seconds)
    }
}
