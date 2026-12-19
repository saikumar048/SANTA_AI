package com.santa.core.data.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.core.content.getSystemService
import com.santa.domain.Language
import com.santa.domain.SpeechResult
import com.santa.domain.SpeechSynthesizerGateway
import com.santa.domain.SynthesisSupport
import com.santa.domain.VoiceAvailability
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Android's TextToSpeech, with the engine the user chose in the phone's settings. */
@Singleton
class AndroidSpeechSynthesizer @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : SpeechSynthesizerGateway {
    private val connecting = Mutex()
    private val speaking = Mutex()
    private var connected: TextToSpeech? = null

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    /** An engine reads its voice list when it starts, so [refresh] starts it again. */
    private suspend fun engine(refresh: Boolean = false): TextToSpeech? = connecting.withLock {
        if (refresh) {
            connected?.shutdown()
            connected = null
        }
        connected ?: connect().also { connected = it }
    }

    private suspend fun connect(): TextToSpeech? {
        val status = CompletableDeferred<Int>()
        val engine = withContext(Dispatchers.Main.immediate) { TextToSpeech(context) { status.complete(it) } }
        if (withTimeoutOrNull(CONNECT_TIMEOUT) { status.await() } == TextToSpeech.SUCCESS) return engine
        engine.shutdown()
        return null
    }

    override suspend fun support(refresh: Boolean): SynthesisSupport = withContext(Dispatchers.Default) {
        val engine = engine(refresh)
        if (engine == null) {
            val none = Language.spoken.associateWith { VoiceAvailability.NOT_SUPPORTED }
            return@withContext SynthesisSupport(null, null, none)
        }
        val info = engine.engines.firstOrNull { it.name == engine.defaultEngine }
        SynthesisSupport(
            engineName = info?.label ?: engine.defaultEngine,
            enginePackage = engine.defaultEngine,
            voices = Language.spoken.associateWith { engine.availability(it) },
        )
    }

    override suspend fun speak(text: String, language: Language, rate: Float): SpeechResult =
        speaking.withLock {
            withContext(Dispatchers.Default) {
                val engine = engine() ?: return@withContext SpeechResult.NO_ENGINE
                when (engine.availability(language)) {
                    VoiceAvailability.DATA_MISSING -> return@withContext SpeechResult.VOICE_MISSING
                    VoiceAvailability.NOT_SUPPORTED -> return@withContext SpeechResult.LANGUAGE_NOT_SUPPORTED
                    VoiceAvailability.INSTALLED, VoiceAvailability.ONLINE_ONLY -> Unit
                }
                val voice = engine.voicesFor(language).filter { it.installed }.minWithOrNull(
                    compareBy<Voice> { it.isNetworkConnectionRequired }
                        .thenBy { it.locale.country != "IN" }
                        .thenByDescending { it.quality },
                )
                if (voice != null) engine.voice = voice else engine.language = language.toLocale()
                engine.setSpeechRate(rate)
                engine.setAudioAttributes(attributes)
                val longest = minOf(MAX_PART, TextToSpeech.getMaxSpeechInputLength())
                engine.say(splitForSpeech(speakable(text), longest))
            }
        }

    private suspend fun TextToSpeech.say(parts: List<String>): SpeechResult {
        if (parts.isEmpty()) return SpeechResult.FINISHED
        val result = CompletableDeferred<SpeechResult>()
        val audio = checkNotNull(context.getSystemService<AudioManager>())
        // Others pause rather than play quietly underneath, and so does SANTA. From Android 15
        // this is granted only while SANTA is on screen, which is the only time it speaks.
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(
                { change -> if (change < 0) result.complete(SpeechResult.INTERRUPTED) },
                Handler(Looper.getMainLooper()),
            )
            .build()
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            return SpeechResult.SOUND_UNAVAILABLE
        }
        try {
            val batch = UUID.randomUUID().toString()
            setOnUtteranceProgressListener(Progress(batch, parts.lastIndex, result))
            parts.forEachIndexed { index, part ->
                val mode = if (index == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                if (speak(part, mode, null, "$batch:$index") != TextToSpeech.SUCCESS) {
                    return SpeechResult.FAILED
                }
            }
            // Far longer than any real reading, for an engine that dies without reporting it.
            val limit = 60.seconds + 500.milliseconds * parts.sumOf { it.length }
            return withTimeoutOrNull(limit) { result.await() } ?: SpeechResult.FAILED
        } finally {
            stop()
            audio.abandonAudioFocusRequest(focus)
        }
    }

    private class Progress(
        private val batch: String,
        private val last: Int,
        private val result: CompletableDeferred<SpeechResult>,
    ) : UtteranceProgressListener() {
        override fun onStart(utteranceId: String) = Unit

        override fun onDone(utteranceId: String) {
            if (utteranceId == "$batch:$last") result.complete(SpeechResult.FINISHED)
        }

        override fun onStop(utteranceId: String, interrupted: Boolean) {
            if (utteranceId.startsWith(batch)) result.complete(SpeechResult.INTERRUPTED)
        }

        override fun onError(utteranceId: String, errorCode: Int) {
            if (!utteranceId.startsWith(batch)) return
            val missing = errorCode == TextToSpeech.ERROR_NOT_INSTALLED_YET
            result.complete(if (missing) SpeechResult.VOICE_MISSING else SpeechResult.FAILED)
        }

        @Deprecated("Replaced by the version with an error code, but still abstract")
        override fun onError(utteranceId: String) = onError(utteranceId, TextToSpeech.ERROR)
    }

    private fun TextToSpeech.availability(language: Language) = classifyVoices(
        voicesFor(language).map { VoiceFacts(it.installed, it.isNetworkConnectionRequired) },
        when (isLanguageAvailable(language.toLocale())) {
            TextToSpeech.LANG_MISSING_DATA -> null
            TextToSpeech.LANG_NOT_SUPPORTED -> false
            else -> true
        },
    )

    /** Null from the platform when the engine is not ready or has no voice list. */
    private fun TextToSpeech.voicesFor(language: Language): List<Voice> =
        voices.orEmpty().filter { Locale(it.locale.language).language == language.toLocale().language }

    private val Voice.installed get() = TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in features.orEmpty()

    private fun Language.toLocale(): Locale = Locale.forLanguageTag(checkNotNull(locale))

    private companion object {
        val CONNECT_TIMEOUT = 10.seconds
        const val MAX_PART = 600
    }
}
