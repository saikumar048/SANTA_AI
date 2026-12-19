package com.santa.domain

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

interface ConversationRepository {
    val items: StateFlow<List<ChatItem>>
    val connection: StateFlow<ConnectionStatus>

    /** Adds the message and sends it. Ignored while a reply is in progress. */
    suspend fun send(text: String)

    /** Sends the last message again after its reply failed. */
    suspend fun retryLast()

    /** Skips the current reconnect delay. */
    fun reconnectNow()

    /** Keeps the connection alive until cancelled. Run it only while the app is visible. */
    suspend fun maintainConnection()
}

interface SettingsRepository {
    val settings: Flow<AppSettings>

    suspend fun setLanguage(language: Language)

    suspend fun updateVoice(change: (VoiceSettings) -> VoiceSettings)

    /** Exchanges [code] for device tokens. The URL and tokens are saved only on success. */
    suspend fun pair(backendUrl: String, code: String): PairingResult

    suspend fun unpair()
}
