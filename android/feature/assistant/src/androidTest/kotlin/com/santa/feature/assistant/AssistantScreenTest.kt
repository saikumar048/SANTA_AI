package com.santa.feature.assistant

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.santa.core.ui.SantaTheme
import com.santa.domain.AudioRoute
import com.santa.domain.ChatItem
import com.santa.domain.ConnectionStatus
import com.santa.domain.Language
import com.santa.domain.RecognitionError
import com.santa.domain.ReplyStatus
import com.santa.domain.SpeechResult
import com.santa.domain.VoiceSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AssistantScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private var state by mutableStateOf(AssistantUiState(connection = ConnectionStatus.CONNECTED))
    private val calls = mutableListOf<String>()

    private fun show() = compose.setContent { Screen() }

    @Composable
    private fun Screen() {
        SantaTheme {
            AssistantScreen(
                state = state,
                onDraftChange = { state = state.copy(draft = it) },
                onSend = { calls += "send:${state.draft}" },
                onRetryReply = { calls += "retry" },
                onReconnect = { calls += "reconnect" },
                onOpenSettings = { calls += "settings" },
                voice = VoiceActions(
                    onMic = { calls += "mic" },
                    onCancelListening = { calls += "cancel" },
                    onStopSpeaking = { calls += "stop" },
                    onSpeakRepliesChange = { calls += "speak:$it" },
                    onLanguageChange = { calls += "language:${it.tag}" },
                    onAskPermission = { calls += "ask" },
                    onDismissPrompt = { calls += "dismiss" },
                    onOpenAppSettings = { calls += "settings-app" },
                    onInstallVoice = { calls += "install" },
                    onOpenVoiceStatus = { calls += "status" },
                ),
            )
        }
    }

    private val portrait = DpSize(360.dp, 640.dp)
    private val landscape = DpSize(640.dp, 340.dp)
    private var size by mutableStateOf(portrait)

    private fun longChat() = (1..12).flatMap {
        listOf(
            ChatItem.User("u$it", "Question $it"),
            ChatItem.Assistant("r$it", "Answer $it. " + "More words to wrap. ".repeat(12) + "End $it", ReplyStatus.Complete),
        )
    }

    /** The end of the newest message must be above the input field, not merely partly on screen. */
    private fun assertNewestIsFullyVisible(text: String) {
        compose.waitForIdle()
        val message = compose.onNodeWithText(text, substring = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        val input = compose.onNodeWithText("Message SANTA").getUnclippedBoundsInRoot()
        assertTrue("message ends at ${message.bottom}, input starts at ${input.top}", message.bottom <= input.top)
    }

    @Test
    fun newestMessageStaysVisibleAfterRotation() {
        state = state.copy(items = longChat())
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Box(Modifier.requiredSize(size)) { Screen() } }
        assertNewestIsFullyVisible("End 12")
        size = landscape
        restoration.emulateSavedInstanceStateRestore()
        assertNewestIsFullyVisible("End 12")
        size = portrait
        restoration.emulateSavedInstanceStateRestore()
        assertNewestIsFullyVisible("End 12")
    }

    /** Insets and the keyboard can shrink the list after it was first laid out. */
    @Test
    fun newestMessageStaysVisibleWhenTheScreenShrinks() {
        state = state.copy(items = longChat())
        compose.setContent { Box(Modifier.requiredSize(size)) { Screen() } }
        assertNewestIsFullyVisible("End 12")
        size = landscape
        assertNewestIsFullyVisible("End 12")
    }

    @Test
    fun newestMessageStaysVisibleWhenSentAndWhileTheReplyGrows() {
        state = state.copy(items = longChat())
        compose.setContent { Box(Modifier.requiredSize(size)) { Screen() } }
        val sent = state.items + ChatItem.User("new", "Newest question")
        state = state.copy(items = sent)
        assertNewestIsFullyVisible("Newest question")
        for (words in listOf(1, 20, 60)) {
            val reply = ChatItem.Assistant("reply", "word ".repeat(words) + "tip$words", ReplyStatus.Streaming)
            state = state.copy(items = sent + reply)
            assertNewestIsFullyVisible("tip$words")
        }
    }

    @Test
    fun microphoneIndicatorShowsExactlyWhileListening() {
        val service = state.copy(listenRoute = AudioRoute.SPEECH_SERVICE, speechService = "Google")
        state = service
        show()
        compose.onNodeWithTag(MIC_INDICATOR).assertDoesNotExist()
        compose.onNodeWithText("which may send it to its servers", substring = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("Speak").assertIsEnabled().performClick()

        state = service.copy(voice = VoiceState.Listening(Language.TELUGU, AudioRoute.ON_DEVICE, "నాకు ఒక"))
        // An animation that never ends: the clock must not wait for it.
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(500)
        compose.onNodeWithTag(MIC_INDICATOR).assertIsDisplayed()
        compose.onNodeWithText("Listening: తెలుగు").assertIsDisplayed()
        compose.onNodeWithText("నాకు ఒక").assertIsDisplayed()
        compose.onNodeWithText("Recognized on this phone").assertIsDisplayed()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Stop listening").assertIsEnabled().performClick()
        compose.onNodeWithText("Stop and send").performClick()
        compose.onNodeWithText("Cancel").performClick()

        val others = listOf(
            VoiceState.Idle,
            VoiceState.Recognizing("నాకు"),
            VoiceState.Thinking,
            VoiceState.Speaking(Language.TELUGU),
            VoiceState.Failed(VoiceProblem.Listening(RecognitionError.NO_MATCH, Language.TELUGU)),
        )
        for (other in others) {
            state = service.copy(voice = other)
            compose.mainClock.advanceTimeBy(500)
            compose.onNodeWithTag(MIC_INDICATOR).assertDoesNotExist()
        }
        assertEquals(listOf("mic", "mic", "mic", "cancel"), calls)
    }

    @Test
    fun speakingCanBeStoppedAndRepliesMuted() {
        state = state.copy(voice = VoiceState.Speaking(Language.HINDI))
        show()
        compose.onNodeWithText("Speaking: हिन्दी").assertIsDisplayed()
        compose.onNodeWithText("Stop").performClick()
        compose.onNodeWithContentDescription("Mute replies").performClick()
        state = state.copy(voiceSettings = VoiceSettings(speakReplies = false))
        compose.onNodeWithContentDescription("Speak replies aloud").performClick()
        assertEquals(listOf("stop", "speak:false", "speak:true"), calls)
    }

    @Test
    fun everyVoiceProblemHasAMessageAndAWayOn() {
        show()
        val problems = RecognitionError.entries.map { VoiceProblem.Listening(it, Language.TAMIL) } +
            listOf(
                SpeechResult.VOICE_MISSING, SpeechResult.LANGUAGE_NOT_SUPPORTED, SpeechResult.NO_ENGINE,
                SpeechResult.SOUND_UNAVAILABLE, SpeechResult.FAILED,
            ).map { VoiceProblem.Speaking(it, Language.TAMIL) }
        for (problem in problems) {
            state = state.copy(voice = VoiceState.Failed(problem))
            compose.onNodeWithText("Dismiss").assertIsDisplayed()
        }
        state = state.copy(
            voice = VoiceState.Failed(VoiceProblem.Speaking(SpeechResult.VOICE_MISSING, Language.TAMIL)),
        )
        compose.onNodeWithText("The தமிழ் voice is not installed", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Install voice").performClick()
        state = state.copy(
            voice = VoiceState.Failed(VoiceProblem.Listening(RecognitionError.NO_SERVICE, Language.TAMIL)),
        )
        compose.onNodeWithText("Voice status").performClick()
        assertEquals(listOf("install", "status"), calls)
    }

    @Test
    fun permissionDialogsExplainAndOfferAWayOn() {
        state = state.copy(micPrompt = MicPrompt.RATIONALE)
        show()
        compose.onNodeWithText("It listens only after you tap", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Continue").performClick()
        state = state.copy(micPrompt = MicPrompt.DENIED)
        compose.onNodeWithText("OK").performClick()
        state = state.copy(micPrompt = MicPrompt.BLOCKED)
        compose.onNodeWithText("You can keep typing", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Open settings").performClick()
        assertEquals(listOf("ask", "dismiss", "settings-app"), calls)
    }

    @Test
    fun listeningLanguageCanBeChangedFromTheChat() {
        show()
        compose.onNodeWithText("Voice: Auto (English)").performClick()
        compose.onNodeWithText("മലയാളം").performClick()
        assertEquals(listOf("language:ml"), calls)
    }

    @Test
    fun sendIsEnabledOnlyWithTextAndConnection() {
        show()
        val send = compose.onNodeWithContentDescription("Send")
        send.assertIsNotEnabled()
        compose.onNodeWithText("Message SANTA").performTextInput("నమస్కారం")
        send.assertIsEnabled().performClick()
        assertEquals(listOf("send:నమస్కారం"), calls)
        state = state.copy(connection = ConnectionStatus.SERVER_UNREACHABLE)
        send.assertIsNotEnabled()
    }

    @Test
    fun replyGrowsThenFailsWithRetry() {
        val user = ChatItem.User("u", "hi")
        state = state.copy(items = listOf(user, ChatItem.Assistant("r", "", ReplyStatus.Waiting)))
        show()
        compose.onNodeWithText("SANTA is thinking…").assertIsDisplayed()
        state = state.copy(items = listOf(user, ChatItem.Assistant("r", "Hel", ReplyStatus.Streaming)))
        compose.onNodeWithText("Hel").assertIsDisplayed()
        val failed = ReplyStatus.Failed("Server is busy", retryable = true)
        state = state.copy(items = listOf(user, ChatItem.Assistant("r", "Hel", failed)))
        compose.onNodeWithText("Server is busy").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("retry"), calls)
    }

    @Test
    fun everyConnectionProblemIsExplained() {
        show()
        val expected = mapOf(
            ConnectionStatus.OFFLINE to ("Your phone is offline" to "Retry now"),
            ConnectionStatus.SERVER_UNREACHABLE to ("Can't reach the server. Retrying…" to "Retry now"),
            ConnectionStatus.NOT_PAIRED to ("Not paired with a server yet" to "Pair"),
            ConnectionStatus.AUTH_FAILED to ("The server no longer accepts this phone. Pair again." to "Pair"),
        )
        for ((status, texts) in expected) {
            state = state.copy(connection = status)
            compose.onNodeWithText(texts.first).assertIsDisplayed()
            compose.onNodeWithText(texts.second).performClick()
        }
        assertEquals(listOf("reconnect", "reconnect", "settings", "settings"), calls)
    }
}
