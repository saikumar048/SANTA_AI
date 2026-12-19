package com.santa.domain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SpeechTest {
    private fun said(language: Language, confidence: Double = 0.9) =
        ChatItem.User("u", "text", DetectedLanguage(language, romanized = false, codeMixed = false, confidence))

    @Test
    fun `a fixed choice always wins`() {
        assertEquals(
            Language.TAMIL,
            recognitionLanguage(Language.TAMIL, listOf(said(Language.HINDI)), listOf("te-IN")),
        )
    }

    @Test
    fun `auto follows the conversation, then the phone, then English`() {
        fun auto(chat: List<ChatItem>, vararg phone: String) =
            recognitionLanguage(Language.AUTO, chat, phone.toList())

        assertEquals(Language.HINDI, auto(listOf(said(Language.TELUGU), said(Language.HINDI)), "kn-IN"))
        assertEquals(Language.TELUGU, auto(listOf(said(Language.TELUGU), said(Language.HINDI, 0.3)), "kn-IN"))
        assertEquals(Language.KANNADA, auto(listOf(ChatItem.User("u", "hm")), "fr-FR", "kn-IN", "en-US"))
        assertEquals(Language.ENGLISH, auto(emptyList(), "fr-FR"))
        assertEquals(Language.ENGLISH, auto(emptyList()))
    }

    @Test
    fun `locale tags map to languages`() {
        assertEquals(Language.TELUGU, Language.ofLocale("te-Latn"))
        assertEquals(Language.MALAYALAM, Language.ofLocale("ML_in"))
        for (tag in listOf("auto", "fr-FR", "", null)) assertNull(Language.ofLocale(tag))
        assertEquals(6, Language.spoken.mapNotNull { it.locale }.toSet().size)
    }

    @Test
    fun `on-device recognition is preferred and an unsupported language has no route`() {
        fun route(onDevice: OnDevice, service: ServiceSupport, name: String? = "Google") =
            RecognitionSupport(name, mapOf(Language.TELUGU to LanguageRecognition(onDevice, service)))
                .route(Language.TELUGU)

        assertEquals(AudioRoute.ON_DEVICE, route(OnDevice.INSTALLED, ServiceSupport.YES))
        assertEquals(AudioRoute.ON_DEVICE, route(OnDevice.INSTALLED, ServiceSupport.NO, name = null))
        assertEquals(AudioRoute.SPEECH_SERVICE, route(OnDevice.DOWNLOADABLE, ServiceSupport.YES))
        assertEquals(AudioRoute.SPEECH_SERVICE, route(OnDevice.UNAVAILABLE, ServiceSupport.UNKNOWN))
        assertNull(route(OnDevice.DOWNLOADABLE, ServiceSupport.NO))
        assertNull(route(OnDevice.UNAVAILABLE, ServiceSupport.UNKNOWN, name = null))
    }
}
