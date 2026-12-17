package com.santa.feature.settings

import com.santa.domain.AppSettings
import com.santa.domain.Language
import com.santa.domain.Pairing
import com.santa.domain.PairingResult
import com.santa.domain.SettingsRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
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
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val repository = mockk<SettingsRepository>(relaxUnitFun = true) {
        every { settings } returns
            MutableStateFlow(AppSettings("http://10.0.2.2:8000", Language.AUTO, Pairing.NONE))
    }

    @BeforeEach
    fun setUp() = Dispatchers.setMain(dispatcher)

    @AfterEach
    fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.model(allowCleartext: Boolean = true) =
        SettingsViewModel(repository, allowCleartext).also { model ->
            backgroundScope.launch(dispatcher) { model.state.collect {} }
        }

    private val SettingsViewModel.ui get() = checkNotNull(state.value)

    @Test
    fun `successful pairing clears the code`() = runTest(dispatcher) {
        val answer = CompletableDeferred<PairingResult>()
        coEvery { repository.pair("http://10.0.2.2:8000", "secret") } coAnswers { answer.await() }
        val model = model()
        assertFalse(model.ui.canPair)
        model.onCodeChange(" secret ")
        assertTrue(model.ui.canPair)
        model.onPair()
        assertTrue(model.ui.busy)
        assertFalse(model.ui.canPair)
        answer.complete(PairingResult.SUCCESS)
        assertEquals("" to false, model.ui.run { code to busy })
    }

    @Test
    fun `each failure is explained and editing clears it`() = runTest(dispatcher) {
        val model = model()
        val expected = mapOf(
            PairingResult.WRONG_CODE to R.string.pair_wrong_code,
            PairingResult.TOO_MANY_ATTEMPTS to R.string.pair_throttled,
            PairingResult.UNREACHABLE to R.string.pair_unreachable,
            PairingResult.UNEXPECTED_RESPONSE to R.string.pair_unexpected,
        )
        for ((result, message) in expected) {
            coEvery { repository.pair(any(), any()) } returns result
            model.onCodeChange("code")
            assertNull(model.ui.error)
            model.onPair()
            assertEquals(message, model.ui.error)
            assertFalse(model.ui.busy)
        }
    }

    @Test
    fun `an unacceptable address is never contacted`() = runTest(dispatcher) {
        val model = model(allowCleartext = false)
        model.onCodeChange("code")
        model.onPair()
        assertEquals(R.string.pair_cleartext, model.ui.error)
        model.onUrlChange("nonsense")
        model.onPair()
        assertEquals(R.string.pair_malformed, model.ui.error)
        coVerify(exactly = 0) { repository.pair(any(), any()) }
    }
}
