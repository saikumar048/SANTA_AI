package com.santa.core.data

import app.cash.turbine.test
import com.santa.core.network.AssistantDonePayload
import com.santa.core.network.AssistantTextDeltaPayload
import com.santa.core.network.ErrorPayload
import com.santa.core.network.LanguageInfoPayload
import com.santa.core.network.LinkState
import com.santa.core.network.OutgoingText
import com.santa.core.network.SantaConnection
import com.santa.core.network.ServerMessage
import com.santa.domain.AppSettings
import com.santa.domain.ChatItem
import com.santa.domain.ConnectionStatus
import com.santa.domain.DetectedLanguage
import com.santa.domain.Language
import com.santa.domain.Pairing
import com.santa.domain.ReplyStatus
import com.santa.domain.SettingsRepository
import com.santa.domain.VoiceSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DefaultConversationRepositoryTest {
    private val linkState = MutableStateFlow(LinkState.CONNECTED)
    private val sent = mutableListOf<OutgoingText>()
    private val link = mockk<SantaConnection>(relaxUnitFun = true) {
        every { state } returns linkState
        every { send(capture(sent)) } returns true
        coEvery { run(any(), any(), any()) } coAnswers { awaitCancellation() }
    }
    private val appSettings = MutableStateFlow(AppSettings("http://a", Language.TELUGU, Pairing.PAIRED))
    private val settingsRepository = mockk<SettingsRepository> { every { settings } returns appSettings }
    private val online = MutableStateFlow(true)
    private val connectivity = object : ConnectivityMonitor {
        override val online = this@DefaultConversationRepositoryTest.online
    }

    private fun TestScope.repository() =
        DefaultConversationRepository(link, settingsRepository, connectivity, backgroundScope)

    private fun delta(index: Int, text: String) =
        ServerMessage.TextDelta(AssistantTextDeltaPayload(sent.last().messageId, index, text))

    private fun done(text: String, stop: String = "complete", reset: Boolean = false) =
        ServerMessage.Done(AssistantDonePayload(sent.last().messageId, text, stop, reset))

    private fun error(retryable: Boolean) =
        ServerMessage.Error(ErrorPayload(sent.last().messageId, "code", "reason", retryable))

    private fun DefaultConversationRepository.reply() = items.value.last() as ChatItem.Assistant

    @Test
    fun `deltas accumulate and the final text wins`() = runTest {
        val repository = repository()
        repository.send("hi")
        assertEquals("te", sent.single().payload.languagePreference)
        assertEquals(ReplyStatus.Waiting, repository.reply().status)

        repository.onMessage(delta(0, "న"))
        repository.onMessage(delta(1, "మ"))
        assertEquals("నమ" to ReplyStatus.Streaming, repository.reply().run { text to status })

        repository.onMessage(delta(5, "gap"))
        assertEquals("నమ", repository.reply().text)

        repository.onMessage(done("నమస్కారం"))
        assertEquals("నమస్కారం" to ReplyStatus.Complete, repository.reply().run { text to status })
        assertEquals(listOf("hi"), repository.items.value.filterIsInstance<ChatItem.User>().map { it.text })
    }

    @Test
    fun `languages reach the chat and the script setting reaches the server`() = runTest {
        val repository = repository()
        repository.send("naaku oka joke cheppu please")
        assertEquals("match", sent.last().payload.replyScript)
        val info = LanguageInfoPayload(sent.last().messageId, "te", "Latn", 0.9, codeMixed = true)
        repository.onMessage(ServerMessage.LanguageInfo(info))
        repository.onMessage(delta(0, "Sare"))
        assertEquals(null, repository.reply().language)
        repository.onMessage(
            ServerMessage.Done(AssistantDonePayload(sent.last().messageId, "Sare", "complete", false, "te-Latn")),
        )
        assertEquals(
            DetectedLanguage(Language.TELUGU, romanized = true, codeMixed = true, confidence = 0.9),
            (repository.items.value.first() as ChatItem.User).detected,
        )
        assertEquals(Language.TELUGU, repository.reply().language)

        appSettings.value = appSettings.value.copy(voice = VoiceSettings(nativeScript = true))
        repository.send("??")
        assertEquals("native", sent.last().payload.replyScript)
        repository.onMessage(
            ServerMessage.LanguageInfo(LanguageInfoPayload(sent.last().messageId, "und", "Zyyy", 0.0, false)),
        )
        assertEquals(null, repository.items.value.filterIsInstance<ChatItem.User>().last().detected)
    }

    @Test
    fun `a second message is ignored until the reply ends, then counts prior turns`() = runTest {
        val repository = repository()
        repository.send("one")
        repository.send("ignored")
        assertEquals(1, sent.size)
        repository.onMessage(done("ok", stop = "truncated"))
        assertEquals(ReplyStatus.Truncated, repository.reply().status)
        repository.send("two")
        assertEquals(listOf(0, 1), sent.map { it.payload.priorTurns })
    }

    @Test
    fun `an unanswered message is resent with the same id and its partial text is dropped`() = runTest {
        val repository = repository()
        repository.send("hi")
        repository.onMessage(delta(0, "par"))
        repository.onConnected()
        assertEquals(2, sent.size)
        assertEquals(sent[0], sent[1])
        assertEquals("" to ReplyStatus.Waiting, repository.reply().run { text to status })
        repository.onMessage(delta(0, "full"))
        assertEquals("full", repository.reply().text)
        repository.onMessage(done("full"))
        repository.onConnected()
        assertEquals(2, sent.size)
    }

    @Test
    fun `retry works only for retryable failures`() = runTest {
        val repository = repository()
        repository.retryLast()
        repository.send("hi")
        repository.onMessage(error(retryable = true))
        assertEquals(ReplyStatus.Failed("reason", true), repository.reply().status)
        repository.retryLast()
        assertEquals(ReplyStatus.Waiting, repository.reply().status)
        assertEquals(sent[0].messageId, sent[1].messageId)
        repository.onMessage(error(retryable = false))
        repository.retryLast()
        assertEquals(2, sent.size)
    }

    @Test
    fun `lost context is shown before the message it affects`() = runTest {
        val repository = repository()
        repository.send("hi")
        repository.onMessage(done("ok", reset = true))
        assertTrue(repository.items.value[0] is ChatItem.ContextLost)
        assertEquals(3, repository.items.value.size)
    }

    @Test
    fun `messages about other turns are ignored`() = runTest {
        val repository = repository()
        repository.send("hi")
        repository.onMessage(ServerMessage.Done(AssistantDonePayload("other", "x", "complete", false)))
        repository.onMessage(ServerMessage.Error(ErrorPayload(null, "auth_expired", "x", true)))
        assertEquals(ReplyStatus.Waiting, repository.reply().status)
    }

    @Test
    fun `connection status explains the cause`() = runTest {
        repository().connection.test {
            assertEquals(ConnectionStatus.CONNECTING, awaitItem())
            assertEquals(ConnectionStatus.CONNECTED, awaitItem())
            linkState.value = LinkState.UNREACHABLE
            assertEquals(ConnectionStatus.SERVER_UNREACHABLE, awaitItem())
            online.value = false
            assertEquals(ConnectionStatus.OFFLINE, awaitItem())
            appSettings.value = appSettings.value.copy(pairing = Pairing.REJECTED)
            assertEquals(ConnectionStatus.AUTH_FAILED, awaitItem())
            appSettings.value = appSettings.value.copy(pairing = Pairing.NONE)
            assertEquals(ConnectionStatus.NOT_PAIRED, awaitItem())
        }
    }

    @Test
    fun `connects only while paired and retries when the network returns`() = runTest {
        appSettings.value = appSettings.value.copy(pairing = Pairing.NONE)
        online.value = false
        val repository = repository()
        val job = launch { repository.maintainConnection() }
        runCurrent()
        coVerify(exactly = 0) { link.run(any(), any(), any()) }
        verify(exactly = 0) { link.retryNow() }

        appSettings.value = appSettings.value.copy(pairing = Pairing.PAIRED)
        online.value = true
        runCurrent()
        coVerify(exactly = 1) { link.run("http://a", any(), repository) }
        verify(exactly = 1) { link.retryNow() }

        appSettings.value = appSettings.value.copy(language = Language.HINDI)
        runCurrent()
        coVerify(exactly = 1) { link.run(any(), any(), any()) }
        job.cancel()
    }
}
