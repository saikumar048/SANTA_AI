package com.santa.domain

/**
 * A language the user can choose. [tag] is the value sent over the wire. [locale] is the
 * BCP 47 tag used for speech, and is null for [AUTO].
 */
enum class Language(val tag: String, val nativeName: String, val locale: String?) {
    AUTO("auto", "Auto", null),
    ENGLISH("en", "English", "en-IN"),
    TELUGU("te", "తెలుగు", "te-IN"),
    HINDI("hi", "हिन्दी", "hi-IN"),
    TAMIL("ta", "தமிழ்", "ta-IN"),
    KANNADA("kn", "ಕನ್ನಡ", "kn-IN"),
    MALAYALAM("ml", "മലയാളം", "ml-IN"),
    ;

    companion object {
        /** Every language that can be spoken, so all but [AUTO]. */
        val spoken: List<Language> = entries - AUTO

        fun fromTag(tag: String?): Language = entries.firstOrNull { it.tag == tag } ?: AUTO

        /** The spoken language of a tag such as "te", "te-IN" or "te-Latn", or null. */
        fun ofLocale(tag: String?): Language? {
            val primary = tag?.split('-', '_')?.first()?.lowercase()
            return spoken.firstOrNull { it.tag == primary }
        }
    }
}

sealed interface ChatItem {
    val id: String

    data class User(
        override val id: String,
        val text: String,
        val detected: DetectedLanguage? = null,
    ) : ChatItem

    data class Assistant(
        override val id: String,
        val text: String,
        val status: ReplyStatus,
        /** The language to read the reply in. Null until it is complete, or if unknown. */
        val language: Language? = null,
    ) : ChatItem

    /** The server restarted and no longer remembers what is above this line. */
    data class ContextLost(override val id: String) : ChatItem
}

/** What the server made of a message. [romanized] means an Indian language in Latin letters. */
data class DetectedLanguage(
    val language: Language,
    val romanized: Boolean,
    val codeMixed: Boolean,
    val confidence: Double,
)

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
    val voice: VoiceSettings = VoiceSettings(),
)

data class VoiceSettings(
    /** The language to listen for. [Language.AUTO] lets SANTA choose: see [recognitionLanguage]. */
    val recognition: Language = Language.AUTO,
    val speakReplies: Boolean = true,
    /** 1.0 is the voice's normal speed. */
    val speechRate: Float = 1f,
    /** Reply in an Indian language's own script even when the user types it in Latin letters. */
    val nativeScript: Boolean = false,
) {
    companion object {
        val RATES = 0.5f..2f
    }
}

enum class PairingResult { SUCCESS, WRONG_CODE, TOO_MANY_ATTEMPTS, UNREACHABLE, UNEXPECTED_RESPONSE }
