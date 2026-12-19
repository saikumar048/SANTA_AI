package com.santa.feature.settings

import com.santa.domain.Language
import com.santa.domain.LanguageRecognition
import com.santa.domain.OnDevice
import com.santa.domain.RecognitionSupport
import com.santa.domain.ServiceSupport
import com.santa.domain.SpeechRecognizerGateway
import com.santa.domain.SpeechSynthesizerGateway
import com.santa.domain.SynthesisSupport
import com.santa.domain.VoiceAvailability
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceStatusViewModelTest {
    private val recognition = RecognitionSupport(
        "Fake",
        Language.spoken.associateWith { LanguageRecognition(OnDevice.DOWNLOADABLE, ServiceSupport.UNKNOWN) },
    )
    private val recognizer = mockk<SpeechRecognizerGateway>(relaxUnitFun = true) {
        coEvery { support(any()) } returns recognition
    }
    private val synthesizer = mockk<SpeechSynthesizerGateway>()

    private fun voices(of: VoiceAvailability) =
        SynthesisSupport("Fake", "fake.engine", Language.spoken.associateWith { of })

    @BeforeEach
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `asks the phone again on every refresh, so a new voice shows up`() = runTest {
        val answer = CompletableDeferred<SynthesisSupport>()
        coEvery { synthesizer.support(true) } coAnswers { answer.await() } andThen
            voices(VoiceAvailability.INSTALLED)
        val model = VoiceStatusViewModel(recognizer, synthesizer)
        model.refresh()
        model.refresh() // Ignored while the first is running.
        assertTrue(model.state.value.checking)
        assertEquals(null, model.state.value.synthesis)
        answer.complete(voices(VoiceAvailability.DATA_MISSING))
        assertFalse(model.state.value.checking)
        assertEquals(recognition, model.state.value.recognition)
        assertEquals(VoiceAvailability.DATA_MISSING, model.state.value.synthesis?.voices?.get(Language.TELUGU))

        model.refresh()
        assertEquals(VoiceAvailability.INSTALLED, model.state.value.synthesis?.voices?.get(Language.TELUGU))
        coVerify(exactly = 2) { recognizer.support(refresh = true) }
    }

    @Test
    fun `a download is requested once and remembered`() = runTest {
        val model = VoiceStatusViewModel(recognizer, synthesizer)
        model.onDownloadRecognition(Language.TELUGU)
        assertEquals(setOf(Language.TELUGU), model.state.value.requested)
        coVerify(exactly = 1) { recognizer.downloadModel(Language.TELUGU) }
    }
}
