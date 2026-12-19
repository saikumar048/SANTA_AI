package com.santa.core.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.santa.domain.AppSettings
import com.santa.domain.Language
import com.santa.domain.Pairing
import com.santa.domain.VoiceSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** Values supplied by the app module, which knows the build type. */
data class BuildSettings(val defaultBackendUrl: String)

data class Credentials(val backendUrl: String, val refreshToken: String) {
    override fun toString() = "Credentials($backendUrl, redacted)"
}

/**
 * Settings and the refresh token, in app-private storage that is excluded from backups.
 *
 * The URL and its token are always written together, so a token can never be sent to a server
 * that did not issue it.
 */
@Singleton
class SettingsStore @Inject constructor(
    private val store: DataStore<Preferences>,
    private val build: BuildSettings,
) {
    val settings: Flow<AppSettings> = store.data.map { prefs ->
        AppSettings(
            backendUrl = prefs[BACKEND_URL] ?: build.defaultBackendUrl,
            language = Language.fromTag(prefs[LANGUAGE]),
            pairing = when {
                prefs[REFRESH_TOKEN] != null -> Pairing.PAIRED
                prefs[PAIRING_REJECTED] == true -> Pairing.REJECTED
                else -> Pairing.NONE
            },
            voice = voice(prefs),
        )
    }.distinctUntilChanged()

    suspend fun credentials(): Credentials? = store.data.first().let { prefs ->
        val url = prefs[BACKEND_URL]
        val token = prefs[REFRESH_TOKEN]
        if (url == null || token == null) null else Credentials(url, token)
    }

    /** A random id created on first use. Not derived from any hardware identifier. */
    suspend fun deviceId(): String = store.edit { prefs ->
        if (prefs[DEVICE_ID] == null) prefs[DEVICE_ID] = UUID.randomUUID().toString()
    }.let { checkNotNull(it[DEVICE_ID]) }

    suspend fun setLanguage(language: Language) {
        store.edit { it[LANGUAGE] = language.tag }
    }

    suspend fun updateVoice(change: (VoiceSettings) -> VoiceSettings) {
        store.edit {
            val new = change(voice(it))
            it[RECOGNITION] = new.recognition.tag
            it[SPEAK_REPLIES] = new.speakReplies
            it[SPEECH_RATE] = new.speechRate
            it[NATIVE_SCRIPT] = new.nativeScript
        }
    }

    private fun voice(prefs: Preferences): VoiceSettings {
        val default = VoiceSettings()
        return VoiceSettings(
            recognition = Language.fromTag(prefs[RECOGNITION]),
            speakReplies = prefs[SPEAK_REPLIES] ?: default.speakReplies,
            speechRate = (prefs[SPEECH_RATE] ?: default.speechRate).coerceIn(VoiceSettings.RATES),
            nativeScript = prefs[NATIVE_SCRIPT] ?: default.nativeScript,
        )
    }

    suspend fun saveCredentials(credentials: Credentials) {
        store.edit {
            it[BACKEND_URL] = credentials.backendUrl
            it[REFRESH_TOKEN] = credentials.refreshToken
            it.remove(PAIRING_REJECTED)
        }
    }

    suspend fun clearCredentials(rejectedByServer: Boolean) {
        store.edit {
            it.remove(REFRESH_TOKEN)
            it[PAIRING_REJECTED] = rejectedByServer
        }
    }

    private companion object {
        val BACKEND_URL = stringPreferencesKey("backend_url")
        val REFRESH_TOKEN = stringPreferencesKey("refresh_token")
        val PAIRING_REJECTED = booleanPreferencesKey("pairing_rejected")
        val DEVICE_ID = stringPreferencesKey("device_id")
        val LANGUAGE = stringPreferencesKey("language")
        val RECOGNITION = stringPreferencesKey("recognition_language")
        val SPEAK_REPLIES = booleanPreferencesKey("speak_replies")
        val SPEECH_RATE = floatPreferencesKey("speech_rate")
        val NATIVE_SCRIPT = booleanPreferencesKey("native_script")
    }
}
