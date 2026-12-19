package com.santa.core.data

import com.santa.core.network.AccessToken
import com.santa.core.network.AccessTokenSource
import com.santa.core.network.AuthApi
import com.santa.core.network.AuthResult
import com.santa.core.network.DeviceTokens
import com.santa.domain.AppSettings
import com.santa.domain.Language
import com.santa.domain.PairingResult
import com.santa.domain.SettingsRepository
import com.santa.domain.VoiceSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Pairing and tokens. Access tokens live only in memory. */
@Singleton
class DeviceSession(
    private val store: SettingsStore,
    private val api: AuthApi,
    private val time: TimeSource,
) : SettingsRepository, AccessTokenSource {
    @Inject
    constructor(store: SettingsStore, api: AuthApi) : this(store, api, TimeSource.Monotonic)

    private class Cached(val token: String, val refreshAt: TimeMark)

    private val mutex = Mutex()
    private var cached: Cached? = null

    override val settings: Flow<AppSettings> = store.settings

    override suspend fun setLanguage(language: Language) = store.setLanguage(language)

    override suspend fun updateVoice(change: (VoiceSettings) -> VoiceSettings) = store.updateVoice(change)

    override suspend fun pair(backendUrl: String, code: String): PairingResult = mutex.withLock {
        when (val result = api.register(backendUrl, store.deviceId(), code)) {
            is AuthResult.Success -> {
                accept(backendUrl, result.tokens)
                PairingResult.SUCCESS
            }
            AuthResult.Rejected -> PairingResult.WRONG_CODE
            AuthResult.Throttled -> PairingResult.TOO_MANY_ATTEMPTS
            AuthResult.Unreachable -> PairingResult.UNREACHABLE
            AuthResult.Unexpected -> PairingResult.UNEXPECTED_RESPONSE
        }
    }

    override suspend fun unpair() = mutex.withLock {
        cached = null
        store.clearCredentials(rejectedByServer = false)
    }

    override suspend fun accessToken(): AccessToken = mutex.withLock {
        cached?.takeIf { it.refreshAt.hasNotPassedNow() }?.let { return AccessToken.Available(it.token) }
        val credentials = store.credentials() ?: return AccessToken.NotPaired
        when (val result = api.refresh(credentials.backendUrl, credentials.refreshToken)) {
            is AuthResult.Success -> {
                accept(credentials.backendUrl, result.tokens)
                AccessToken.Available(result.tokens.accessToken)
            }
            AuthResult.Rejected -> {
                cached = null
                store.clearCredentials(rejectedByServer = true)
                AccessToken.NotPaired
            }
            AuthResult.Throttled, AuthResult.Unreachable, AuthResult.Unexpected -> AccessToken.Unreachable
        }
    }

    override suspend fun invalidate() = mutex.withLock { cached = null }

    private suspend fun accept(backendUrl: String, tokens: DeviceTokens) {
        store.saveCredentials(Credentials(backendUrl, tokens.refreshToken))
        // Renew a little early, measured on the monotonic clock so a wrong phone clock is harmless.
        val lifetime = (tokens.expiresInSeconds * 0.9).seconds
        cached = Cached(tokens.accessToken, time.markNow() + lifetime)
    }
}
