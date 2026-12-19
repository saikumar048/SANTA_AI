package com.santa.feature.assistant

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.santa.core.ui.SantaTheme
import com.santa.domain.ChatItem
import com.santa.domain.ConnectionStatus
import com.santa.domain.ReplyStatus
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
    fun micIsDisabledAndLabelled() {
        show()
        compose.onNodeWithContentDescription("Voice input. Not available yet.").assertIsNotEnabled()
        compose.onNodeWithText("Voice arrives in Phase 2").assertIsDisplayed().assertHasNoClickAction()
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
