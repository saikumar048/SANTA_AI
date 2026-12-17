package com.santa.feature.assistant

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.santa.core.ui.SantaTheme
import com.santa.domain.ChatItem
import com.santa.domain.ConnectionStatus
import com.santa.domain.ReplyStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AssistantScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private var state by mutableStateOf(AssistantUiState(connection = ConnectionStatus.CONNECTED))
    private val calls = mutableListOf<String>()

    private fun show() = compose.setContent {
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
