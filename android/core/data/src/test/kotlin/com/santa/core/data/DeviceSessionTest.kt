package com.santa.core.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.santa.core.network.AccessToken
import com.santa.core.network.AuthApi
import com.santa.core.network.AuthResult
import com.santa.core.network.DeviceTokens
import com.santa.domain.Language
import com.santa.domain.Pairing
import com.santa.domain.PairingResult
import com.santa.domain.VoiceSettings
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

/** Uses a real DataStore file. */
class DeviceSessionTest {
    @TempDir
    lateinit var directory: File

    private val api = mockk<AuthApi>()
    private val time = TestTimeSource()
    private lateinit var store: SettingsStore

    private fun TestScope.session(): DeviceSession {
        val file = PreferenceDataStoreFactory.create(scope = backgroundScope) {
            directory.resolve("test.preferences_pb")
        }
        store = SettingsStore(file, BuildSettings("http://default"))
        return DeviceSession(store, api, time)
    }

    private fun success(n: Int) = AuthResult.Success(DeviceTokens("access-$n", "refresh-$n", 100))

    @Test
    fun `defaults before pairing`() = runTest {
        val session = session()
        val settings = session.settings.first()
        assertEquals("http://default", settings.backendUrl)
        assertEquals(Pairing.NONE, settings.pairing)
        assertEquals(Language.AUTO, settings.language)
        assertEquals(AccessToken.NotPaired, session.accessToken())
    }

    @Test
    fun `voice settings are saved and a stored rate outside the range is corrected`() = runTest {
        val session = session()
        assertEquals(VoiceSettings(), session.settings.first().voice)
        session.updateVoice { it.copy(recognition = Language.TELUGU, speakReplies = false, nativeScript = true) }
        session.updateVoice { it.copy(speechRate = 9f) }
        assertEquals(VoiceSettings(Language.TELUGU, false, 2f, true), session.settings.first().voice)
    }

    @Test
    fun `pairing saves the url, and the access token is reused until it nears expiry`() = runTest {
        coEvery { api.register("https://a", any(), "code") } returns success(1)
        coEvery { api.refresh("https://a", "refresh-1") } returns success(2)
        val session = session()
        assertEquals(PairingResult.SUCCESS, session.pair("https://a", "code"))
        assertEquals("https://a", session.settings.first().backendUrl)
        assertEquals(AccessToken.Available("access-1"), session.accessToken())
        time += 91.seconds
        assertEquals(AccessToken.Available("access-2"), session.accessToken())
        assertEquals("refresh-2", store.credentials()?.refreshToken)
    }

    @Test
    fun `failed pairing keeps the previous pairing`() = runTest {
        coEvery { api.register("https://a", any(), any()) } returns success(1)
        coEvery { api.register("https://b", any(), any()) } returns AuthResult.Rejected
        val session = session()
        session.pair("https://a", "code")
        assertEquals(PairingResult.WRONG_CODE, session.pair("https://b", "bad"))
        assertEquals(Credentials("https://a", "refresh-1"), store.credentials())
    }

    @Test
    fun `an outage keeps the pairing but a rejected refresh ends it`() = runTest {
        coEvery { api.register(any(), any(), any()) } returns success(1)
        coEvery { api.refresh(any(), any()) } returnsMany listOf(AuthResult.Unreachable, AuthResult.Rejected)
        val session = session()
        session.pair("https://a", "code")
        session.invalidate()
        assertEquals(AccessToken.Unreachable, session.accessToken())
        assertEquals(Pairing.PAIRED, session.settings.first().pairing)
        assertEquals(AccessToken.NotPaired, session.accessToken())
        assertEquals(Pairing.REJECTED, session.settings.first().pairing)
    }

    @Test
    fun `unpairing forgets the token but not the device id or language`() = runTest {
        coEvery { api.register(any(), any(), any()) } returns success(1)
        val session = session()
        session.setLanguage(Language.TAMIL)
        session.pair("https://a", "code")
        val device = store.deviceId()
        session.unpair()
        assertNull(store.credentials())
        assertEquals(AccessToken.NotPaired, session.accessToken())
        assertEquals(Pairing.NONE, session.settings.first().pairing)
        assertEquals(Language.TAMIL, session.settings.first().language)
        coVerify { api.register("https://a", device, "code") }
    }
}
