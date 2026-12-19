package com.santa.feature.assistant

import com.santa.domain.AppSettings
import com.santa.domain.AudioRoute
import com.santa.domain.Language
import com.santa.domain.LanguageRecognition
import com.santa.domain.OnDevice
import com.santa.domain.Pairing
import com.santa.domain.PairingResult
import com.santa.domain.RecognitionEvent
import com.santa.domain.RecognitionSupport
import com.santa.domain.ServiceSupport
import com.santa.domain.SettingsRepository
import com.santa.domain.SpeechRecognizerGateway
import com.santa.domain.SpeechResult
import com.santa.domain.SpeechSynthesizerGateway
import com.santa.domain.SynthesisSupport
import com.santa.domain.VoiceSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update

/* Test doubles. No microphone, speech service or voice is involved in tests that use these. */

class FakeRecognizer : SpeechRecognizerGateway {
    /** Languages listened for, in order. */
    val listened = mutableListOf<Language>()
    var micOpen = false
        private set
    var finished = 0

    /** Set to false to imitate a phone that is slow to open the microphone. */
    var opensAtOnce = true
    private var events = Channel<RecognitionEvent>(Channel.UNLIMITED)

    override suspend fun support(refresh: Boolean) = RecognitionSupport(
        "Fake service",
        Language.spoken.associateWith { LanguageRecognition(OnDevice.UNAVAILABLE, ServiceSupport.YES) },
    )

    override fun listen(language: Language): Flow<RecognitionEvent> = flow {
        listened += language
        events = Channel(Channel.UNLIMITED)
        if (opensAtOnce) open()
        try {
            for (event in events) {
                if (event is RecognitionEvent.Opening) micOpen = true
                if (event == RecognitionEvent.SpeechEnded) micOpen = false
                emit(event)
                if (event is RecognitionEvent.Final || event is RecognitionEvent.Failed) return@flow
            }
        } finally {
            micOpen = false
        }
    }

    fun open() = send(RecognitionEvent.Opening(AudioRoute.SPEECH_SERVICE))

    fun send(event: RecognitionEvent) {
        events.trySend(event)
    }

    /** Ends without a result, which the interface forbids. */
    fun breakPromise() {
        events.close()
    }

    override fun finish() {
        finished++
        micOpen = false
    }

    override suspend fun downloadModel(language: Language) = Unit
}

class FakeSynthesizer : SpeechSynthesizerGateway {
    data class Spoken(val text: String, val language: Language, val rate: Float)

    val spoken = mutableListOf<Spoken>()
    var speaking = false
        private set
    private var result = CompletableDeferred<SpeechResult>()

    override suspend fun support(refresh: Boolean) = SynthesisSupport("Fake", "fake", emptyMap())

    override suspend fun speak(text: String, language: Language, rate: Float): SpeechResult {
        spoken += Spoken(text, language, rate)
        result = CompletableDeferred()
        speaking = true
        try {
            return result.await()
        } finally {
            speaking = false
        }
    }

    fun end(with: SpeechResult) {
        result.complete(with)
    }
}

class FakeSettings(voice: VoiceSettings = VoiceSettings()) : SettingsRepository {
    override val settings = MutableStateFlow(AppSettings("http://a", Language.AUTO, Pairing.PAIRED, voice))

    override suspend fun setLanguage(language: Language) = Unit

    override suspend fun updateVoice(change: (VoiceSettings) -> VoiceSettings) =
        settings.update { it.copy(voice = change(it.voice)) }

    override suspend fun pair(backendUrl: String, code: String) = PairingResult.SUCCESS

    override suspend fun unpair() = Unit
}
