package com.santa.core.data

import com.santa.core.network.ConnectionHandler
import com.santa.core.network.LinkState
import com.santa.core.network.OutgoingText
import com.santa.core.network.REPLY_SCRIPT_MATCH
import com.santa.core.network.REPLY_SCRIPT_NATIVE
import com.santa.core.network.SCRIPT_LATIN
import com.santa.core.network.STOP_REASON_TRUNCATED
import com.santa.core.network.SantaConnection
import com.santa.core.network.ServerMessage
import com.santa.core.network.UserTextPayload
import com.santa.domain.ChatItem
import com.santa.domain.ConnectionStatus
import com.santa.domain.ConversationRepository
import com.santa.domain.DetectedLanguage
import com.santa.domain.Language
import com.santa.domain.Pairing
import com.santa.domain.ReplyStatus
import com.santa.domain.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The conversation of this app process. It is held in memory only: nothing is
 * stored on the phone, so it ends when Android stops the app.
 */
@Singleton
class DefaultConversationRepository @Inject constructor(
    private val link: SantaConnection,
    private val settings: SettingsRepository,
    private val connectivity: ConnectivityMonitor,
    scope: CoroutineScope,
) : ConversationRepository, ConnectionHandler {
    private val sessionId = UUID.randomUUID().toString()
    private val mutex = Mutex()

    /** The unanswered message, resent with the same id after a reconnect. Guarded by [mutex]. */
    private var pending: OutgoingText? = null
    private var nextDelta = 0
    private var completedTurns = 0

    private val _items = MutableStateFlow<List<ChatItem>>(emptyList())
    override val items: StateFlow<List<ChatItem>> = _items.asStateFlow()

    override val connection: StateFlow<ConnectionStatus> =
        combine(link.state, settings.settings, connectivity.online) { state, current, online ->
            when {
                current.pairing == Pairing.NONE -> ConnectionStatus.NOT_PAIRED
                current.pairing == Pairing.REJECTED -> ConnectionStatus.AUTH_FAILED
                state == LinkState.CONNECTED -> ConnectionStatus.CONNECTED
                !online -> ConnectionStatus.OFFLINE
                state == LinkState.UNREACHABLE -> ConnectionStatus.SERVER_UNREACHABLE
                else -> ConnectionStatus.CONNECTING
            }
        }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), ConnectionStatus.CONNECTING)

    override suspend fun maintainConnection() = coroutineScope {
        launch { connectivity.online.collect { online -> if (online) link.retryNow() } }
        settings.settings
            .map { it.backendUrl.takeIf { _ -> it.pairing == Pairing.PAIRED } }
            .distinctUntilChanged()
            .collectLatest { url -> if (url != null) link.run(url, sessionId, this@DefaultConversationRepository) }
    }

    override fun reconnectNow() = link.retryNow()

    override suspend fun send(text: String) = mutex.withLock {
        if (pending != null) return@withLock
        val id = UUID.randomUUID().toString()
        _items.update {
            it + ChatItem.User(id, text) + ChatItem.Assistant(replyId(id), "", ReplyStatus.Waiting)
        }
        transmit(id, text)
    }

    override suspend fun retryLast() = mutex.withLock {
        val (user, reply) = _items.value.takeLast(2).takeIf { it.size == 2 } ?: return@withLock
        if (pending != null || user !is ChatItem.User || reply !is ChatItem.Assistant) return@withLock
        if ((reply.status as? ReplyStatus.Failed)?.retryable != true) return@withLock
        setReply(user.id, "", ReplyStatus.Waiting)
        transmit(user.id, user.text)
    }

    private suspend fun transmit(id: String, text: String) {
        val current = settings.settings.first()
        val script = if (current.voice.nativeScript) REPLY_SCRIPT_NATIVE else REPLY_SCRIPT_MATCH
        val payload = UserTextPayload(text, current.language.tag, completedTurns, script)
        val message = OutgoingText(id, sessionId, payload)
        pending = message
        nextDelta = 0
        link.send(message) // If this fails, onConnected sends it.
    }

    override suspend fun onConnected() = mutex.withLock {
        val message = pending ?: return@withLock
        nextDelta = 0
        setReply(message.messageId, "", ReplyStatus.Waiting)
        link.send(message)
        Unit
    }

    override suspend fun onMessage(message: ServerMessage) = mutex.withLock {
        val id = pending?.messageId ?: return@withLock
        when (message) {
            is ServerMessage.LanguageInfo -> if (message.payload.replyTo == id) {
                val info = message.payload
                val language = Language.ofLocale(info.language)
                val detected = language?.let {
                    val romanized = it != Language.ENGLISH && info.script == SCRIPT_LATIN
                    DetectedLanguage(it, romanized, info.codeMixed, info.confidence)
                }
                _items.update { list ->
                    list.map { if (it is ChatItem.User && it.id == id) it.copy(detected = detected) else it }
                }
            }
            is ServerMessage.TextDelta -> {
                val delta = message.payload
                // Index 0 restarts the text, because a resent message is answered from the start.
                // A gap is left alone: the final message carries the whole text.
                if (delta.replyTo == id && (delta.index == 0 || delta.index == nextDelta)) {
                    nextDelta = delta.index + 1
                    val before = if (delta.index == 0) "" else replyText(id)
                    setReply(id, before + delta.text, ReplyStatus.Streaming)
                }
            }
            is ServerMessage.Done -> if (message.payload.replyTo == id) {
                val done = message.payload
                val truncated = done.stopReason == STOP_REASON_TRUNCATED
                val status = if (truncated) ReplyStatus.Truncated else ReplyStatus.Complete
                setReply(id, done.text, status, Language.ofLocale(done.replyLanguage))
                if (done.contextReset) insertContextLostBefore(id)
                completedTurns++
                pending = null
            }
            is ServerMessage.Error -> if (message.payload.replyTo == id) {
                setReply(id, replyText(id), ReplyStatus.Failed(message.payload.message, message.payload.retryable))
                pending = null
            }
            is ServerMessage.Pong -> Unit
        }
    }

    private fun replyId(messageId: String) = "$messageId-reply"

    private fun replyText(messageId: String): String =
        _items.value.filterIsInstance<ChatItem.Assistant>().last { it.id == replyId(messageId) }.text

    private fun setReply(
        messageId: String,
        text: String,
        status: ReplyStatus,
        language: Language? = null,
    ) = _items.update { list ->
        val reply = ChatItem.Assistant(replyId(messageId), text, status, language)
        list.map { if (it.id == reply.id) reply else it }
    }

    private fun insertContextLostBefore(messageId: String) = _items.update { list ->
        val at = list.indexOfFirst { it.id == messageId }
        list.take(at) + ChatItem.ContextLost("$messageId-context-lost") + list.drop(at)
    }
}
