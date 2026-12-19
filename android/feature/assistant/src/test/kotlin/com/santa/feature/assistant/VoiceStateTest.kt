package com.santa.feature.assistant

import androidx.lifecycle.SavedStateHandle
import com.santa.domain.AudioRoute
import com.santa.domain.ChatItem
import com.santa.domain.ConnectionStatus
import com.santa.domain.ConversationRepository
import com.santa.domain.DetectedLanguage
import com.santa.domain.Language
import com.santa.domain.RecognitionError
import com.santa.domain.RecognitionEvent
import com.santa.domain.ReplyStatus
import com.santa.domain.SpeechResult
import com.santa.domain.VoiceSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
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

/** The voice state machine, with a fake recognizer and synthesizer. */
@OptIn(ExperimentalCoroutinesApi::class)
class VoiceStateTest {
    private class FakeConversation : ConversationRepository {
        override val items = MutableStateFlow<List<ChatItem>>(emptyList())
        override val connection = MutableStateFlow(ConnectionStatus.CONNECTED)
        val sent = mutableListOf<String>()

        override suspend fun send(text: String) {
            sent += text
            items.value += listOf(
                ChatItem.User("u${sent.size}", text),
                ChatItem.Assistant("r${sent.size}", "", ReplyStatus.Waiting),
            )
        }

        fun reply(status: ReplyStatus, text: String = "సరే", language: Language? = Language.TELUGU) {
            items.value = items.value.dropLast(1) + ChatItem.Assistant("r${sent.size}", text, status, language)
        }

        override suspend fun retryLast() = Unit

        override fun reconnectNow() = Unit

        override suspend fun maintainConnection() = Unit
    }

    private val dispatcher = UnconfinedTestDispatcher()
    private val chat = FakeConversation()
    private val settings = FakeSettings(VoiceSettings(recognition = Language.TELUGU, speechRate = 1.5f))
    private val recognizer = FakeRecognizer()
    private val synthesizer = FakeSynthesizer()

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.model(draft: String = ""): AssistantViewModel {
        val saved = SavedStateHandle(mapOf("draft" to draft))
        return AssistantViewModel(chat, settings, recognizer, synthesizer, { listOf("kn-IN") }, saved).also {
            backgroundScope.launch(dispatcher) { it.state.collect {} }
            it.onShown()
        }
    }

    private val AssistantViewModel.ui get() = state.value

    /** The promise behind the indicator: the microphone is never open without it. */
    private fun AssistantViewModel.assertIndicatorIsTruthful() {
        if (recognizer.micOpen) assertTrue(ui.voice is VoiceState.Listening, "open microphone in ${ui.voice}")
    }

    @Test
    fun `idle, listening, recognizing, thinking, speaking, idle`() = runTest(dispatcher) {
        val model = model()
        assertEquals(VoiceState.Idle, model.ui.voice)
        assertFalse(recognizer.micOpen, "nothing listens before a tap")

        model.onMicTapped(permissionGranted = true)
        assertEquals(VoiceState.Listening(Language.TELUGU, AudioRoute.SPEECH_SERVICE), model.ui.voice)
        assertTrue(recognizer.micOpen)

        recognizer.send(RecognitionEvent.Partial("నాకు"))
        assertEquals("నాకు", model.ui.input)
        assertFalse(model.ui.canSend)
        model.assertIndicatorIsTruthful()

        recognizer.send(RecognitionEvent.SpeechEnded)
        assertEquals(VoiceState.Recognizing("నాకు"), model.ui.voice)
        assertFalse(recognizer.micOpen)

        recognizer.send(RecognitionEvent.Final("నాకు జోక్ చెప్పు"))
        assertEquals(listOf("నాకు జోక్ చెప్పు"), chat.sent)
        assertEquals(VoiceState.Thinking, model.ui.voice)
        assertFalse(model.ui.canListen)

        chat.reply(ReplyStatus.Streaming)
        assertEquals(VoiceState.Thinking, model.ui.voice)
        assertTrue(synthesizer.spoken.isEmpty(), "speaks only once the reply is complete")

        chat.reply(ReplyStatus.Complete)
        assertEquals(VoiceState.Speaking(Language.TELUGU), model.ui.voice)
        assertEquals(FakeSynthesizer.Spoken("సరే", Language.TELUGU, 1.5f), synthesizer.spoken.single())

        synthesizer.end(SpeechResult.FINISHED)
        assertEquals(VoiceState.Idle, model.ui.voice)
        assertTrue(model.ui.canListen)
    }

    @Test
    fun `without permission the reason is explained and nothing listens`() = runTest(dispatcher) {
        val model = model()
        model.onMicTapped(permissionGranted = false)
        assertEquals(MicPrompt.RATIONALE, model.ui.micPrompt)
        model.onPermissionResult(granted = false, canAskAgain = true)
        assertEquals(MicPrompt.DENIED, model.ui.micPrompt)
        model.onMicPromptDismissed()
        assertEquals(null, model.ui.micPrompt)
        model.onPermissionResult(granted = false, canAskAgain = false)
        assertEquals(MicPrompt.BLOCKED, model.ui.micPrompt)
        assertTrue(recognizer.listened.isEmpty())
        assertEquals(VoiceState.Idle, model.ui.voice)

        model.onDraftChange("typing still works")
        assertTrue(model.ui.canSend)

        model.onPermissionResult(granted = true, canAskAgain = false)
        assertEquals(null, model.ui.micPrompt)
        assertTrue(model.ui.voice is VoiceState.Listening)
    }

    @Test
    fun `every recognition error is shown, keeps the draft and allows another try`() = runTest(dispatcher) {
        val model = model(draft = "typed")
        for (error in RecognitionError.entries) {
            model.onMicTapped(true)
            recognizer.send(RecognitionEvent.Partial("half"))
            assertEquals("half", model.ui.input)
            recognizer.send(RecognitionEvent.Failed(error))
            assertEquals(VoiceState.Failed(VoiceProblem.Listening(error, Language.TELUGU)), model.ui.voice)
            assertEquals("typed", model.ui.input)
            assertTrue(model.ui.canListen)
            assertFalse(recognizer.micOpen)
        }
        assertTrue(chat.sent.isEmpty())
        model.onProblemDismissed()
        assertEquals(VoiceState.Idle, model.ui.voice)
    }

    @Test
    fun `a recognizer that ends without a result is reported`() = runTest(dispatcher) {
        val model = model()
        model.onMicTapped(true)
        recognizer.breakPromise()
        val problem = VoiceProblem.Listening(RecognitionError.SERVICE_FAILED, Language.TELUGU)
        assertEquals(VoiceState.Failed(problem), model.ui.voice)
    }

    @Test
    fun `a second tap ends the sentence and still sends it`() = runTest(dispatcher) {
        val model = model()
        model.onMicTapped(true)
        recognizer.send(RecognitionEvent.Partial("hello"))
        model.onMicTapped(true)
        assertEquals(1, recognizer.finished)
        assertEquals(VoiceState.Recognizing("hello"), model.ui.voice)
        recognizer.send(RecognitionEvent.Final("hello there"))
        assertEquals(listOf("hello there"), chat.sent)
    }

    @Test
    fun `a tap before the microphone opens keeps it from opening`() = runTest(dispatcher) {
        recognizer.opensAtOnce = false
        val model = model()
        model.onMicTapped(true)
        model.onMicTapped(true)
        assertEquals(VoiceState.Idle, model.ui.voice)
        recognizer.open()
        assertFalse(recognizer.micOpen)
        model.assertIndicatorIsTruthful()
    }

    @Test
    fun `cancel closes the microphone and discards the words`() = runTest(dispatcher) {
        val model = model(draft = "typed")
        model.onMicTapped(true)
        recognizer.send(RecognitionEvent.Partial("never mind"))
        model.onCancelListening()
        assertFalse(recognizer.micOpen)
        assertEquals(VoiceState.Idle to "typed", model.ui.run { voice to input })
        assertTrue(chat.sent.isEmpty())
    }

    @Test
    fun `leaving the screen closes the microphone, stops speech and keeps the words`() = runTest(dispatcher) {
        val model = model(draft = "typed")
        model.onMicTapped(true)
        recognizer.send(RecognitionEvent.Partial("and said"))
        model.onHidden()
        assertFalse(recognizer.micOpen)
        assertEquals(VoiceState.Idle to "typed and said", model.ui.run { voice to input })

        model.onShown()
        model.onSend()
        chat.reply(ReplyStatus.Complete)
        assertTrue(synthesizer.speaking)
        model.onHidden()
        assertFalse(synthesizer.speaking)
        assertEquals(VoiceState.Idle, model.ui.voice)
    }

    @Test
    fun `a reply that finishes while away is never read out`() = runTest(dispatcher) {
        val model = model(draft = "hi")
        model.onSend()
        model.onHidden()
        chat.reply(ReplyStatus.Complete)
        model.onShown()
        assertTrue(synthesizer.spoken.isEmpty())
    }

    @Test
    fun `talking interrupts SANTA`() = runTest(dispatcher) {
        val model = model(draft = "hi")
        model.onSend()
        chat.reply(ReplyStatus.Complete)
        assertTrue(synthesizer.speaking)
        model.onMicTapped(true)
        assertFalse(synthesizer.speaking)
        assertTrue(model.ui.voice is VoiceState.Listening)
    }

    @Test
    fun `muting stops speech at once and later replies stay silent`() = runTest(dispatcher) {
        val model = model(draft = "hi")
        model.onSend()
        chat.reply(ReplyStatus.Complete)
        model.onSpeakRepliesChange(false)
        assertFalse(synthesizer.speaking)
        assertEquals(VoiceState.Idle, model.ui.voice)
        model.onMicTapped(true)
        recognizer.send(RecognitionEvent.Final("again"))
        chat.reply(ReplyStatus.Complete)
        assertEquals(1, synthesizer.spoken.size)
        assertEquals(VoiceState.Idle, model.ui.voice)
    }

    @Test
    fun `speech problems are shown and an interruption is not one`() = runTest(dispatcher) {
        val model = model()
        for (result in SpeechResult.entries) {
            model.onDraftChange("hi")
            model.onSend()
            chat.reply(ReplyStatus.Truncated)
            synthesizer.end(result)
            val quiet = result == SpeechResult.FINISHED || result == SpeechResult.INTERRUPTED
            val expected =
                if (quiet) VoiceState.Idle else VoiceState.Failed(VoiceProblem.Speaking(result, Language.TELUGU))
            assertEquals(expected, model.ui.voice)
        }
    }

    @Test
    fun `a failed reply ends the wait and is not read out`() = runTest(dispatcher) {
        val model = model()
        model.onMicTapped(true)
        recognizer.send(RecognitionEvent.Final("hi"))
        chat.reply(ReplyStatus.Failed("busy", retryable = true))
        assertEquals(VoiceState.Idle, model.ui.voice)
        assertTrue(synthesizer.spoken.isEmpty())
    }

    @Test
    fun `words that cannot be sent go to the text box`() = runTest(dispatcher) {
        val model = model()
        model.onMicTapped(true)
        chat.connection.value = ConnectionStatus.OFFLINE
        recognizer.send(RecognitionEvent.Final("keep me"))
        assertTrue(chat.sent.isEmpty())
        assertEquals(VoiceState.Idle to "keep me", model.ui.run { voice to input })
    }

    @Test
    fun `the microphone is refused while disconnected or mid-reply`() = runTest(dispatcher) {
        val model = model(draft = "hi")
        chat.connection.value = ConnectionStatus.OFFLINE
        model.onMicTapped(true)
        chat.connection.value = ConnectionStatus.CONNECTED
        model.onSend()
        model.onMicTapped(true)
        assertTrue(recognizer.listened.isEmpty())
    }

    @Test
    fun `auto listens for the phone's language, then the conversation's`() = runTest(dispatcher) {
        settings.updateVoice { it.copy(recognition = Language.AUTO) }
        val model = model()
        assertEquals(Language.KANNADA, model.ui.listenLanguage)
        assertEquals(AudioRoute.SPEECH_SERVICE, model.ui.listenRoute)
        val hindi = DetectedLanguage(Language.HINDI, romanized = false, codeMixed = false, confidence = 0.9)
        chat.items.value = listOf(ChatItem.User("u", "नमस्ते", hindi))
        model.onMicTapped(true)
        assertEquals(listOf(Language.HINDI), recognizer.listened)
        model.onCancelListening()
        model.onListenLanguageChange(Language.TAMIL)
        model.onMicTapped(true)
        assertEquals(Language.TAMIL, recognizer.listened.last())
    }

    @Test
    fun `a reply of unknown language is read in the language being listened for`() = runTest(dispatcher) {
        val model = model(draft = "hi")
        model.onSend()
        chat.reply(ReplyStatus.Complete, language = null)
        assertEquals(Language.TELUGU, synthesizer.spoken.single().language)
    }
}
