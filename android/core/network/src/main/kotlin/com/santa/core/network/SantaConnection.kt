package com.santa.core.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlin.math.min
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

enum class LinkState { IDLE, CONNECTING, CONNECTED, UNREACHABLE }

sealed interface AccessToken {
    data class Available(val value: String) : AccessToken {
        override fun toString() = "Available(redacted)"
    }

    data object Unreachable : AccessToken

    /** No usable pairing: the user has to pair again. */
    data object NotPaired : AccessToken
}

interface AccessTokenSource {
    suspend fun accessToken(): AccessToken

    /** The server refused the current token although it had not expired locally. */
    suspend fun invalidate()
}

interface ConnectionHandler {
    suspend fun onConnected()

    suspend fun onMessage(message: ServerMessage)
}

data class ConnectionTimings(
    val pingInterval: Duration = 20.seconds,
    val pongTimeout: Duration = 10.seconds,
    val firstBackoff: Duration = 1.seconds,
    val maxBackoff: Duration = 30.seconds,
) {
    /** Exponential, with up to 20% jitter so that devices do not all return at once. */
    fun backoff(failures: Int): Duration {
        val exponential = firstBackoff * (1 shl min(failures - 1, 10))
        return minOf(exponential, maxBackoff) * Random.nextDouble(0.8, 1.0)
    }
}

/** One WebSocket to /v1/ws that reconnects until [run] is cancelled. */
class SantaConnection(
    private val client: OkHttpClient,
    private val tokens: AccessTokenSource,
    private val timings: ConnectionTimings = ConnectionTimings(),
) {
    private val _state = MutableStateFlow(LinkState.IDLE)
    val state: StateFlow<LinkState> = _state.asStateFlow()

    private val wake = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var socket: WebSocket? = null

    /** Returns false when not connected. The caller resends from [ConnectionHandler.onConnected]. */
    fun send(message: OutgoingText): Boolean = socket?.send(encodeUserText(message)) ?: false

    fun retryNow() {
        wake.trySend(Unit)
    }

    /** Returns only if this device is not paired. */
    suspend fun run(baseUrl: String, sessionId: String, handler: ConnectionHandler) {
        var failures = 0
        _state.value = LinkState.CONNECTING
        try {
            while (true) {
                val end = when (val token = tokens.accessToken()) {
                    AccessToken.NotPaired -> return
                    AccessToken.Unreachable -> End(wasConnected = false, unauthorized = false)
                    is AccessToken.Available -> connectOnce(baseUrl, token.value, sessionId, handler)
                }
                if (end.wasConnected) failures = 0
                failures++
                if (end.unauthorized) {
                    tokens.invalidate()
                    // Usually just an expired token, so try a fresh one before reporting trouble.
                    if (failures == 1) continue
                }
                _state.value = LinkState.UNREACHABLE
                withTimeoutOrNull(timings.backoff(failures)) { wake.receive() }
            }
        } finally {
            _state.value = LinkState.IDLE
        }
    }

    private class End(val wasConnected: Boolean, val unauthorized: Boolean)

    private sealed interface Event {
        data object Open : Event

        data class Text(val raw: String) : Event

        data class Ended(val unauthorized: Boolean) : Event
    }

    private suspend fun connectOnce(
        baseUrl: String,
        token: String,
        sessionId: String,
        handler: ConnectionHandler,
    ): End = coroutineScope {
        // Unlimited: OkHttp's callbacks must neither block nor drop part of a reply.
        val events = Channel<Event>(Channel.UNLIMITED)
        val request = Request.Builder()
            .url("$baseUrl/v1/ws")
            .header("Authorization", "Bearer $token")
            .build()
        val webSocket = client.newWebSocket(request, EventListener(events))
        var pong = CompletableDeferred<Unit>()
        var connected = false
        val pinger = launch(start = CoroutineStart.LAZY) {
            while (true) {
                delay(timings.pingInterval)
                pong = CompletableDeferred()
                webSocket.send(encodePing(newId(), sessionId))
                if (withTimeoutOrNull(timings.pongTimeout) { pong.await() } == null) {
                    webSocket.cancel()
                    events.trySend(Event.Ended(unauthorized = false))
                }
            }
        }
        try {
            for (event in events) {
                when (event) {
                    Event.Open -> {
                        connected = true
                        while (wake.tryReceive().isSuccess) Unit
                        socket = webSocket
                        _state.value = LinkState.CONNECTED
                        pinger.start()
                        handler.onConnected()
                    }
                    is Event.Text -> when (val message = decodeServerMessage(event.raw)) {
                        is ServerMessage.Pong -> pong.complete(Unit)
                        null -> Unit
                        else -> handler.onMessage(message)
                    }
                    is Event.Ended -> return@coroutineScope End(connected, event.unauthorized)
                }
            }
            error("The event channel is never closed")
        } finally {
            socket = null
            pinger.cancel()
            if (!webSocket.close(NORMAL_CLOSURE, null)) webSocket.cancel()
        }
    }

    private class EventListener(private val events: Channel<Event>) : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            events.trySend(Event.Open)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            events.trySend(Event.Text(text))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(NORMAL_CLOSURE, null)
            events.trySend(Event.Ended(unauthorized = code == CLOSE_AUTH_EXPIRED))
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            events.trySend(Event.Ended(unauthorized = response?.code == 401))
        }
    }

    private companion object {
        const val NORMAL_CLOSURE = 1000
        const val CLOSE_AUTH_EXPIRED = 4401
    }
}
