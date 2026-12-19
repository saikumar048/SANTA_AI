package com.santa.core.data.speech

import com.santa.domain.Language
import com.santa.domain.LanguageRecognition
import com.santa.domain.OnDevice
import com.santa.domain.ServiceSupport
import com.santa.domain.VoiceAvailability

/* Decisions that need no Android classes, so that they can be unit-tested. */

/** The language lists of one recognizer, as BCP 47 tags. */
internal data class RecognizerLanguages(
    val installed: List<String> = emptyList(),
    val pending: List<String> = emptyList(),
    val downloadable: List<String> = emptyList(),
    val online: List<String> = emptyList(),
) {
    val isEmpty get() = installed.isEmpty() && pending.isEmpty() && downloadable.isEmpty() && online.isEmpty()
}

/** True for the Indian variety ("te-IN", "te_IN") or no region ("te"), not for "en-US". */
internal fun Iterable<String>.covers(language: Language): Boolean = any { tag ->
    val region = tag.split('-', '_').drop(1).lastOrNull { it.length == 2 }
    Language.ofLocale(tag) == language && (region == null || region.equals("IN", ignoreCase = true))
}

/**
 * [onDevice] is null when Android has no on-device recognizer or cannot say what it supports.
 * [service] is null when the phone's speech service does not say.
 */
internal fun classifyRecognition(
    language: Language,
    onDevice: RecognizerLanguages?,
    service: RecognizerLanguages?,
) = LanguageRecognition(
    onDevice = when {
        onDevice == null -> OnDevice.UNAVAILABLE
        onDevice.installed.covers(language) -> OnDevice.INSTALLED
        onDevice.pending.covers(language) -> OnDevice.DOWNLOADING
        onDevice.downloadable.covers(language) -> OnDevice.DOWNLOADABLE
        else -> OnDevice.UNAVAILABLE
    },
    service = when {
        service == null || service.isEmpty -> ServiceSupport.UNKNOWN
        service.online.covers(language) || service.installed.covers(language) -> ServiceSupport.YES
        else -> ServiceSupport.NO
    },
)

internal data class VoiceFacts(val installed: Boolean, val online: Boolean)

/** [languageAvailable] is true, false, or null for "supported, but its data is missing". */
internal fun classifyVoices(voices: List<VoiceFacts>, languageAvailable: Boolean?): VoiceAvailability = when {
    voices.any { it.installed && !it.online } -> VoiceAvailability.INSTALLED
    voices.any { it.installed } -> VoiceAvailability.ONLINE_ONLY
    voices.isNotEmpty() || languageAvailable == null -> VoiceAvailability.DATA_MISSING
    languageAvailable -> VoiceAvailability.INSTALLED
    else -> VoiceAvailability.NOT_SUPPORTED
}

private val markup = Regex("[*`#]+|(?<!\\w)_+|_+(?!\\w)")

// Emoji are symbols that voices read out by name. Degree and trademark signs are worth reading.
private val emoji = Regex("[\\p{So}&&[^\u00B0\u00A9\u00AE]]|[\uFE0F\\x{1F3FB}-\\x{1F3FF}]")

/** [text] without emoji and Markdown. Joiners stay, because Indian scripts use them. */
internal fun speakable(text: String): String = text.replace(markup, "").replace(emoji, "").trim()

/** Splits at sentence ends, else at spaces, into parts of at most [max] characters. */
internal fun splitForSpeech(text: String, max: Int): List<String> {
    val parts = mutableListOf<String>()
    var rest = text.trim()
    while (rest.length > max) {
        val window = rest.substring(0, max)
        val sentence = window.indexOfLast { it in ".!?\n\u0964" } + 1
        val cut = when {
            sentence > 0 -> sentence
            window.lastIndexOf(' ') > 0 -> window.lastIndexOf(' ')
            // Never between the two halves of one character.
            window.last().isHighSurrogate() -> max - 1
            else -> max
        }
        parts += rest.substring(0, cut).trim()
        rest = rest.substring(cut).trim()
    }
    return (parts + rest).filter { it.isNotEmpty() }
}
