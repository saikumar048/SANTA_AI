package com.santa.core.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStoreFile
import com.santa.core.data.speech.AndroidSpeechRecognizer
import com.santa.core.data.speech.AndroidSpeechSynthesizer
import com.santa.core.network.SantaConnection
import com.santa.domain.ConversationRepository
import com.santa.domain.PhoneLanguages
import com.santa.domain.SettingsRepository
import com.santa.domain.SpeechRecognizerGateway
import com.santa.domain.SpeechSynthesizerGateway
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal abstract class DataModule {
    @Binds
    abstract fun settings(implementation: DeviceSession): SettingsRepository

    @Binds
    abstract fun conversation(implementation: DefaultConversationRepository): ConversationRepository

    @Binds
    abstract fun connectivity(implementation: AndroidConnectivityMonitor): ConnectivityMonitor

    @Binds
    abstract fun recognizer(implementation: AndroidSpeechRecognizer): SpeechRecognizerGateway

    @Binds
    abstract fun synthesizer(implementation: AndroidSpeechSynthesizer): SpeechSynthesizerGateway

    companion object {
        @Provides
        fun phoneLanguages(@ApplicationContext context: Context) = PhoneLanguages {
            context.resources.configuration.locales.let { list -> List(list.size()) { list[it].toLanguageTag() } }
        }

        @Provides
        @Singleton
        fun dataStore(@ApplicationContext context: Context): DataStore<Preferences> =
            PreferenceDataStoreFactory.create { context.preferencesDataStoreFile("settings") }

        @Provides
        @Singleton
        fun okHttp(): OkHttpClient = OkHttpClient()

        @Provides
        @Singleton
        fun link(client: OkHttpClient, session: DeviceSession) = SantaConnection(client, session)

        @Provides
        @Singleton
        fun applicationScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
