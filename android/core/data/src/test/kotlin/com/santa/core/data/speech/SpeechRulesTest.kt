package com.santa.core.data.speech

import com.santa.domain.Language
import com.santa.domain.OnDevice
import com.santa.domain.ServiceSupport
import com.santa.domain.VoiceAvailability
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SpeechRulesTest {
    @Test
    fun `only the Indian variety of a language counts`() {
        for (tag in listOf("te-IN", "te_IN", "te", "te-Telu-IN")) assertTrue(listOf(tag).covers(Language.TELUGU), tag)
        assertTrue(listOf("en-US", "en-IN").covers(Language.ENGLISH))
        assertFalse(listOf("en-US", "ta-LK", "hi-IN").covers(Language.ENGLISH))
        assertFalse(listOf("ta-LK").covers(Language.TAMIL))
    }

    @Test
    fun `recognition is classified from what each recognizer reports`() {
        val onDevice = RecognizerLanguages(
            installed = listOf("en-IN"),
            pending = listOf("hi-IN"),
            downloadable = listOf("en-IN", "hi-IN", "te-IN"),
        )
        val service = RecognizerLanguages(online = listOf("en-IN", "te-IN"))
        fun of(language: Language) = classifyRecognition(language, onDevice, service).run { this.onDevice to this.service }
        assertEquals(OnDevice.INSTALLED to ServiceSupport.YES, of(Language.ENGLISH))
        assertEquals(OnDevice.DOWNLOADING to ServiceSupport.NO, of(Language.HINDI))
        assertEquals(OnDevice.DOWNLOADABLE to ServiceSupport.YES, of(Language.TELUGU))
        assertEquals(OnDevice.UNAVAILABLE to ServiceSupport.NO, of(Language.TAMIL))
    }

    @Test
    fun `a service that does not answer is unknown, not unsupported`() {
        for (silent in listOf(null, RecognizerLanguages())) {
            val found = classifyRecognition(Language.TELUGU, null, silent)
            assertEquals(OnDevice.UNAVAILABLE to ServiceSupport.UNKNOWN, found.onDevice to found.service)
        }
    }

    @Test
    fun `voices are classified by what is installed`() {
        val local = VoiceFacts(installed = true, online = false)
        val online = VoiceFacts(installed = true, online = true)
        val absent = VoiceFacts(installed = false, online = false)
        assertEquals(VoiceAvailability.INSTALLED, classifyVoices(listOf(absent, online, local), true))
        assertEquals(VoiceAvailability.ONLINE_ONLY, classifyVoices(listOf(absent, online), true))
        assertEquals(VoiceAvailability.DATA_MISSING, classifyVoices(listOf(absent), true))
        assertEquals(VoiceAvailability.DATA_MISSING, classifyVoices(emptyList(), null))
        assertEquals(VoiceAvailability.NOT_SUPPORTED, classifyVoices(emptyList(), false))
        assertEquals(VoiceAvailability.INSTALLED, classifyVoices(emptyList(), true))
    }

    @Test
    fun `emoji and markdown are not read aloud but joiners and symbols survive`() {
        assertEquals("నమస్కారం", speakable("**నమస్కారం** \uD83D\uDE4F\uD83C\uDFFD"))
        assertEquals("30\u00B0C, snake_case", speakable("# 30\u00B0C, _snake_case_ \u2600\uFE0F"))
        val joined = "ക്\u200Dഷ"
        assertEquals(joined, speakable(joined))
        assertEquals("", speakable("\uD83D\uDC4D"))
    }

    @Test
    fun `long text is split at sentences, then words, and nothing is lost`() {
        assertEquals(listOf("One. Two!", "Three?"), splitForSpeech("One. Two! Three?", 10))
        assertEquals(listOf("एक वाक्य।", "दूसरा"), splitForSpeech("एक वाक्य। दूसरा", 11))
        assertEquals(listOf("aaa bbb", "ccc"), splitForSpeech("aaa bbb ccc", 8))
        assertEquals(listOf("abcde", "fgh"), splitForSpeech("abcdefgh", 5))
        assertEquals(listOf("abc", "\uD83D\uDE4Fd"), splitForSpeech("abc\uD83D\uDE4Fd", 4))
        assertEquals(emptyList<String>(), splitForSpeech("  ", 5))
    }
}
