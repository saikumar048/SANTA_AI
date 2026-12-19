package com.santa.feature.assistant

import androidx.lifecycle.SavedStateHandle
import app.cash.turbine.test
import com.santa.domain.ChatItem
import com.santa.domain.ConnectionStatus
import com.santa.domain.ConversationRepository
import com.santa.domain.ReplyStatus
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
class AssistantViewModelTest {
    private val chat = MutableStateFlow<List<ChatItem>>(emptyList())
    private val status = MutableStateFlow(ConnectionStatus.CONNECTED)
    private val repository = mockk<ConversationRepository>(relaxed = true) {
        every { items } returns chat
        every { connection } returns status
    }

    @BeforeEach
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun model(saved: SavedStateHandle = SavedStateHandle()) = AssistantViewModel(
        repository, FakeSettings(), FakeRecognizer(), FakeSynthesizer(), { listOf("en-IN") }, saved,
    )

    private fun reply(status: ReplyStatus) = ChatItem.Assistant("r", "text", status)

    @Test
    fun `sending trims the draft and clears it`() = runTest {
        val model = model()
        model.state.test {
            assertFalse(awaitItem().canSend)
            model.onDraftChange("  హాయ్  ")
            assertTrue(awaitItem().canSend)
            model.onSend()
            assertEquals("", awaitItem().draft)
        }
        coVerify(exactly = 1) { repository.send("హాయ్") }
    }

    @Test
    fun `cannot send while disconnected, blank or mid-reply, and the draft is kept`() = runTest {
        val model = model(SavedStateHandle(mapOf("draft" to "hello")))
        model.state.test {
            assertTrue(awaitItem().canSend)
            for (down in ConnectionStatus.entries - ConnectionStatus.CONNECTED) {
                status.value = down
                assertFalse(awaitItem().canSend, down.name)
                model.onSend()
            }
            status.value = ConnectionStatus.CONNECTED
            assertTrue(awaitItem().canSend)
            for (busy in listOf(ReplyStatus.Waiting, ReplyStatus.Streaming)) {
                chat.value = listOf(reply(busy))
                assertFalse(awaitItem().canSend)
                model.onSend()
            }
            chat.value = listOf(reply(ReplyStatus.Failed("no", retryable = true)))
            assertTrue(awaitItem().canSend)
            assertEquals("hello", model.state.value.draft)
        }
        coVerify(exactly = 0) { repository.send(any()) }
    }

    @Test
    fun `streamed text reaches the ui state`() = runTest {
        val model = model()
        model.state.test {
            awaitItem()
            for (text in listOf("న", "నమ", "నమస్కారం")) {
                chat.value = listOf(ChatItem.Assistant("r", text, ReplyStatus.Streaming))
                assertEquals(text, (awaitItem().items.single() as ChatItem.Assistant).text)
            }
        }
    }

    @Test
    fun `retry actions are forwarded`() = runTest {
        val model = model()
        model.onRetryReply()
        model.onReconnect()
        coVerify { repository.retryLast() }
        verify { repository.reconnectNow() }
    }
}
