package com.santa.core.network

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.util.UUID

/*
 * Wire protocol v1, mirroring backend/santa/protocol.py. docs/PROTOCOL.md explains it, and
 * ContractTest checks both sides against the files in /contract.
 */

const val PROTOCOL_VERSION = "1"
const val STOP_REASON_TRUNCATED = "truncated"
const val SCRIPT_LATIN = "Latn"
const val REPLY_SCRIPT_MATCH = "match"
const val REPLY_SCRIPT_NATIVE = "native"

internal const val TYPE_USER_TEXT = "user_text"
internal const val TYPE_PING = "ping"
internal const val TYPE_PONG = "pong"
internal const val TYPE_LANGUAGE = "language_info"
internal const val TYPE_DELTA = "assistant_text_delta"
internal const val TYPE_DONE = "assistant_done"
internal const val TYPE_ERROR = "error"

/** Ignores unknown fields so that a newer server can add some without breaking this app. */
internal val protocolJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

@Serializable
internal data class Envelope(
    @SerialName("protocol_version") val protocolVersion: String,
    @SerialName("message_id") val messageId: String,
    @SerialName("session_id") val sessionId: String,
    val timestamp: String,
    val type: String,
    val payload: JsonObject,
)

@Serializable
data class UserTextPayload(
    val text: String,
    @SerialName("language_preference") val languagePreference: String,
    @SerialName("prior_turns") val priorTurns: Int,
    @SerialName("reply_script") val replyScript: String = REPLY_SCRIPT_MATCH,
)

@Serializable
internal class PingPayload

@Serializable
data class PongPayload(@SerialName("reply_to") val replyTo: String)

@Serializable
data class LanguageInfoPayload(
    @SerialName("reply_to") val replyTo: String,
    val language: String,
    val script: String,
    val confidence: Double,
    @SerialName("code_mixed") val codeMixed: Boolean,
)

@Serializable
data class AssistantTextDeltaPayload(
    @SerialName("reply_to") val replyTo: String,
    val index: Int,
    val text: String,
)

@Serializable
data class AssistantDonePayload(
    @SerialName("reply_to") val replyTo: String,
    val text: String,
    @SerialName("stop_reason") val stopReason: String,
    @SerialName("context_reset") val contextReset: Boolean,
    /** BCP 47, such as "te" or "te-Latn". Null if unknown, or from a Phase 1 server. */
    @SerialName("reply_language") val replyLanguage: String? = null,
)

@Serializable
data class ErrorPayload(
    @SerialName("reply_to") val replyTo: String?,
    val code: String,
    val message: String,
    val retryable: Boolean,
)

sealed interface ServerMessage {
    data class Pong(val payload: PongPayload) : ServerMessage

    data class LanguageInfo(val payload: LanguageInfoPayload) : ServerMessage

    data class TextDelta(val payload: AssistantTextDeltaPayload) : ServerMessage

    data class Done(val payload: AssistantDonePayload) : ServerMessage

    data class Error(val payload: ErrorPayload) : ServerMessage
}

/** A user message. Resending the same [messageId] is safe: the server answers it once. */
data class OutgoingText(val messageId: String, val sessionId: String, val payload: UserTextPayload)

internal fun encodeUserText(message: OutgoingText): String = encode(
    TYPE_USER_TEXT,
    message.messageId,
    message.sessionId,
    protocolJson.encodeToJsonElement(message.payload).jsonObject,
)

internal fun encodePing(messageId: String, sessionId: String): String =
    encode(TYPE_PING, messageId, sessionId, protocolJson.encodeToJsonElement(PingPayload()).jsonObject)

private fun encode(type: String, messageId: String, sessionId: String, payload: JsonObject): String =
    protocolJson.encodeToString(
        Envelope(PROTOCOL_VERSION, messageId, sessionId, Instant.now().toString(), type, payload),
    )

/** Returns null for anything this version does not understand. */
internal fun decodeServerMessage(raw: String): ServerMessage? = try {
    val envelope = protocolJson.decodeFromString<Envelope>(raw)
    val payload = envelope.payload
    when (envelope.type) {
        TYPE_PONG -> ServerMessage.Pong(protocolJson.decodeFromJsonElement(payload))
        TYPE_LANGUAGE -> ServerMessage.LanguageInfo(protocolJson.decodeFromJsonElement(payload))
        TYPE_DELTA -> ServerMessage.TextDelta(protocolJson.decodeFromJsonElement(payload))
        TYPE_DONE -> ServerMessage.Done(protocolJson.decodeFromJsonElement(payload))
        TYPE_ERROR -> ServerMessage.Error(protocolJson.decodeFromJsonElement(payload))
        else -> null
    }
} catch (_: SerializationException) {
    null
}

internal fun newId(): String = UUID.randomUUID().toString()
