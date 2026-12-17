package com.santa.domain

/** Reply language the user chose. [tag] is the value sent over the wire. */
enum class Language(val tag: String, val nativeName: String) {
    AUTO("auto", "Auto"),
    ENGLISH("en", "English"),
    TELUGU("te", "తెలుగు"),
    HINDI("hi", "हिन्दी"),
    TAMIL("ta", "தமிழ்"),
    KANNADA("kn", "ಕನ್ನಡ"),
    MALAYALAM("ml", "മലയാളം"),
    ;

    companion object {
        fun fromTag(tag: String?): Language = entries.firstOrNull { it.tag == tag } ?: AUTO
    }
}

sealed interface ChatItem {
    val id: String

    data class User(override val id: String, val text: String) : ChatItem

    data class Assistant(
        override val id: String,
        val text: String,
        val status: ReplyStatus,
    ) : ChatItem

    /** The server restarted and no longer remembers what is above this line. */
    data class ContextLost(override val id: String) : ChatItem
}

sealed interface ReplyStatus {
    /** Sent, or queued until the connection returns. Nothing has arrived yet. */
    data object Waiting : ReplyStatus

    data object Streaming : ReplyStatus

    data object Complete : ReplyStatus

    /** The reply hit the server's length limit. */
    data object Truncated : ReplyStatus

    data class Failed(val reason: String, val retryable: Boolean) : ReplyStatus

    val inProgress: Boolean get() = this is Waiting || this is Streaming
}

enum class ConnectionStatus {
    NOT_PAIRED,

    /** The server no longer accepts this device's pairing. */
    AUTH_FAILED,
    CONNECTING,
    CONNECTED,

    /** The phone itself has no network. */
    OFFLINE,
    SERVER_UNREACHABLE,
}

enum class Pairing { NONE, PAIRED, REJECTED }

data class AppSettings(
    val backendUrl: String,
    val language: Language,
    val pairing: Pairing,
)

enum class PairingResult { SUCCESS, WRONG_CODE, TOO_MANY_ATTEMPTS, UNREACHABLE, UNEXPECTED_RESPONSE }
