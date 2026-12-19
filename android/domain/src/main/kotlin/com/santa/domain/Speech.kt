package com.santa.domain

import kotlinx.coroutines.flow.Flow

/** Turns speech into text. Audio never reaches SANTA's own server. */
interface SpeechRecognizerGateway {
    /** What this phone can recognize. Cached after the first call unless [refresh]. */
    suspend fun support(refresh: Boolean = false): RecognitionSupport

    /**
     * Opens the microphone for one utterance. It is closed when the flow ends or its collector is
     * cancelled, whichever is first. The flow ends after [RecognitionEvent.Final] or
     * [RecognitionEvent.Failed], and never throws for a recognition problem.
     */
    fun listen(language: Language): Flow<RecognitionEvent>

    /** Closes the microphone early but keeps what was heard, which still arrives as a result. */
    fun finish()

    /** Asks Android to download the on-device model. Android may ask the user first. */
    suspend fun downloadModel(language: Language)
}

enum class AudioRoute {
    /** Recognized by Android's on-device recognizer. */
    ON_DEVICE,

    /** Recognized by the phone's speech service, which may send the audio to its maker's servers. */
    SPEECH_SERVICE,
}

data class RecognitionSupport(
    /** The name of the phone's speech service, or null if it has none. */
    val serviceName: String?,
    val languages: Map<Language, LanguageRecognition>,
) {
    /** How [language] would be recognized, or null if it cannot be. On-device is preferred. */
    fun route(language: Language): AudioRoute? {
        val found = languages[language]
        return when {
            found?.onDevice == OnDevice.INSTALLED -> AudioRoute.ON_DEVICE
            serviceName != null && found?.service != ServiceSupport.NO -> AudioRoute.SPEECH_SERVICE
            else -> null
        }
    }
}

data class LanguageRecognition(val onDevice: OnDevice, val service: ServiceSupport)

enum class OnDevice { INSTALLED, DOWNLOADING, DOWNLOADABLE, UNAVAILABLE }

/** [UNKNOWN] when the service does not say. Trying is then the only way to find out. */
enum class ServiceSupport { YES, NO, UNKNOWN }

sealed interface RecognitionEvent {
    /** The microphone is about to open, and this is where the audio goes. */
    data class Opening(val route: AudioRoute) : RecognitionEvent

    data class Partial(val text: String) : RecognitionEvent

    /** The speaker stopped, so the microphone is closed. The result is on its way. */
    data object SpeechEnded : RecognitionEvent

    data class Final(val text: String) : RecognitionEvent

    data class Failed(val error: RecognitionError) : RecognitionEvent
}

enum class RecognitionError {
    NO_MATCH,
    NO_SPEECH,
    BUSY,
    NETWORK,
    PERMISSION,
    LANGUAGE_NOT_SUPPORTED,
    LANGUAGE_NOT_INSTALLED,
    NO_SERVICE,
    TOO_MANY_REQUESTS,
    MICROPHONE,
    SERVICE_FAILED,
}

/** Reads text aloud. */
interface SpeechSynthesizerGateway {
    /** Which voices are installed. [refresh] notices voices installed since the last call. */
    suspend fun support(refresh: Boolean = false): SynthesisSupport

    /** Returns when the speech ends. Cancelling stops it at once. */
    suspend fun speak(text: String, language: Language, rate: Float): SpeechResult
}

data class SynthesisSupport(
    /** The name of the text-to-speech engine, or null if none works. */
    val engineName: String?,
    val enginePackage: String?,
    val voices: Map<Language, VoiceAvailability>,
)

enum class VoiceAvailability {
    INSTALLED,

    /** The only voices need the internet, so the text goes to the engine's servers. */
    ONLINE_ONLY,
    DATA_MISSING,
    NOT_SUPPORTED,
}

enum class SpeechResult {
    FINISHED,

    /** Another app took over the sound. */
    INTERRUPTED,
    VOICE_MISSING,
    LANGUAGE_NOT_SUPPORTED,
    NO_ENGINE,

    /** Android did not let SANTA play sound, for example during a call. */
    SOUND_UNAVAILABLE,
    FAILED,
}

/** The languages set on the phone, most preferred first, as BCP 47 tags. */
fun interface PhoneLanguages {
    fun tags(): List<String>
}

/**
 * The language to listen for. Android's recognizer needs one in advance, so Auto is an informed
 * guess, not detection: the language of the conversation, else the phone's, else English.
 */
fun recognitionLanguage(chosen: Language, chat: List<ChatItem>, phone: List<String>): Language {
    if (chosen != Language.AUTO) return chosen
    val conversation = chat.asReversed().firstNotNullOfOrNull { item ->
        (item as? ChatItem.User)?.detected?.takeIf { it.confidence >= 0.6 }?.language
    }
    return conversation ?: phone.firstNotNullOfOrNull(Language::ofLocale) ?: Language.ENGLISH
}
