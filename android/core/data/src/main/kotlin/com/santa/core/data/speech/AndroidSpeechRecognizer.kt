package com.santa.core.data.speech

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.annotation.RequiresApi
import com.santa.domain.AudioRoute
import com.santa.domain.Language
import com.santa.domain.OnDevice
import com.santa.domain.RecognitionError
import com.santa.domain.RecognitionEvent
import com.santa.domain.RecognitionSupport
import com.santa.domain.SpeechRecognizerGateway
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Android's SpeechRecognizer, which must be used from the main thread only.
 *
 * API levels: an on-device recognizer exists from 31, and asking what it supports from 33. On 31
 * and 32 SANTA cannot tell whether a language is installed, so it uses the speech service.
 */
@Singleton
class AndroidSpeechRecognizer @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : SpeechRecognizerGateway {
    private val main = Dispatchers.Main.immediate

    // Both are touched on the main thread only.
    private var cached: RecognitionSupport? = null
    private var finishActive: (() -> Unit)? = null

    override suspend fun support(refresh: Boolean): RecognitionSupport = withContext(main) {
        cached?.takeUnless { refresh } ?: query().also { cached = it }
    }

    private suspend fun query(): RecognitionSupport {
        val onDevice = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        ) {
            languagesOf(SpeechRecognizer.createOnDeviceSpeechRecognizer(context))
        } else {
            null
        }
        val serviceName = serviceName()
        val service = if (serviceName == null) {
            null
        } else {
            val asked = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                languagesOf(SpeechRecognizer.createSpeechRecognizer(context))
            } else {
                null
            }
            asked?.takeUnless { it.isEmpty } ?: languagesFromBroadcast()
        }
        return RecognitionSupport(
            serviceName,
            Language.spoken.associateWith { classifyRecognition(it, onDevice, service) },
        )
    }

    /** Null if the recognizer does not answer the question. Destroys [recognizer]. */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private suspend fun languagesOf(recognizer: SpeechRecognizer): RecognizerLanguages? = try {
        val answer = CompletableDeferred<RecognizerLanguages?>()
        val callback = object : RecognitionSupportCallback {
            override fun onSupportResult(support: android.speech.RecognitionSupport) {
                answer.complete(
                    RecognizerLanguages(
                        installed = support.installedOnDeviceLanguages,
                        pending = support.pendingOnDeviceLanguages,
                        downloadable = support.supportedOnDeviceLanguages,
                        online = support.onlineLanguages,
                    ),
                )
            }

            override fun onError(error: Int) {
                answer.complete(null)
            }
        }
        recognizer.checkRecognitionSupport(intent(language = null), context.mainExecutor, callback)
        withTimeoutOrNull(QUERY_TIMEOUT) { answer.await() }
    } finally {
        recognizer.destroy()
    }

    /** The older way to ask, which many speech services do not answer either. */
    private suspend fun languagesFromBroadcast(): RecognizerLanguages? {
        val details = RecognizerIntent.getVoiceDetailsIntent(context) ?: return null
        val answer = CompletableDeferred<RecognizerLanguages?>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val tags = getResultExtras(true).getStringArrayList(RecognizerIntent.EXTRA_SUPPORTED_LANGUAGES)
                answer.complete(tags?.let { RecognizerLanguages(online = it) })
            }
        }
        context.sendOrderedBroadcast(details, null, receiver, null, Activity.RESULT_OK, null, null)
        return withTimeoutOrNull(QUERY_TIMEOUT) { answer.await() }
    }

    /** The app behind the phone's speech service, so that the user can see who gets the audio. */
    private fun serviceName(): String? {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return null
        val packages = context.packageManager
        val chosen = try {
            Settings.Secure.getString(context.contentResolver, "voice_recognition_service")
                ?.let(ComponentName::unflattenFromString)?.packageName
        } catch (_: SecurityException) {
            null
        } ?: packages.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
            .firstOrNull()?.serviceInfo?.packageName
            ?: return UNKNOWN_SERVICE
        return try {
            packages.getApplicationLabel(packages.getApplicationInfo(chosen, 0)).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            chosen
        }
    }

    override fun listen(language: Language): Flow<RecognitionEvent> = callbackFlow {
        fun end(event: RecognitionEvent) {
            trySend(event)
            close()
        }

        val support = support()
        val route = support.route(language)
        if (route == null) {
            end(RecognitionEvent.Failed(whyUnavailable(support, language)))
            return@callbackFlow
        }
        val recognizer = if (route == AudioRoute.ON_DEVICE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }

        // Some services wait for speech forever, or stop answering. The user must not be left
        // with an open microphone, so every stage has a limit.
        var watchdog: Job? = null
        fun after(time: Duration, action: () -> Unit) {
            watchdog?.cancel()
            watchdog = launch {
                delay(time)
                action()
            }
        }
        var silent = true
        fun awaitResult() {
            silent = false // A late partial result must not restart the longer limit below.
            after(RESULT_TIMEOUT) { end(RecognitionEvent.Failed(RecognitionError.SERVICE_FAILED)) }
        }
        fun onSpeech() {
            if (!silent) return
            silent = false
            after(LISTEN_TIMEOUT) {
                recognizer.stopListening()
                trySend(RecognitionEvent.SpeechEnded)
                awaitResult()
            }
        }

        recognizer.setRecognitionListener(
            object : RecognitionListener {
                override fun onPartialResults(partialResults: Bundle?) {
                    val text = partialResults.text() ?: return
                    onSpeech()
                    trySend(RecognitionEvent.Partial(text))
                }

                override fun onEndOfSpeech() {
                    trySend(RecognitionEvent.SpeechEnded)
                    awaitResult()
                }

                override fun onResults(results: Bundle?) {
                    val text = results.text()
                    end(
                        if (text == null) {
                            RecognitionEvent.Failed(RecognitionError.NO_MATCH)
                        } else {
                            RecognitionEvent.Final(text)
                        },
                    )
                }

                override fun onError(error: Int) = end(RecognitionEvent.Failed(errorOf(error)))

                override fun onReadyForSpeech(params: Bundle?) = Unit

                override fun onBeginningOfSpeech() = onSpeech()

                override fun onRmsChanged(rmsdB: Float) = Unit

                override fun onBufferReceived(buffer: ByteArray?) = Unit

                override fun onEvent(eventType: Int, params: Bundle?) = Unit
            },
        )
        val finish = {
            recognizer.stopListening()
            awaitResult()
        }
        finishActive = finish
        trySend(RecognitionEvent.Opening(route))
        after(SILENCE_TIMEOUT) { end(RecognitionEvent.Failed(RecognitionError.NO_SPEECH)) }
        recognizer.startListening(intent(language))
        awaitClose {
            if (finishActive === finish) finishActive = null
            recognizer.cancel()
            recognizer.destroy()
        }
    }.flowOn(main)

    override fun finish() {
        finishActive?.invoke()
    }

    override suspend fun downloadModel(language: Language) = withContext(main) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
        ) {
            val recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            try {
                recognizer.triggerModelDownload(intent(language))
                // The request is passed on once the service has connected, with no callback on
                // Android 13, so destroying the recognizer at once could lose it.
                delay(QUERY_TIMEOUT)
            } finally {
                recognizer.destroy()
            }
        }
    }

    private fun intent(language: Language?) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        language?.let { putExtra(RecognizerIntent.EXTRA_LANGUAGE, it.locale) }
    }

    private companion object {
        val QUERY_TIMEOUT = 3.seconds
        val RESULT_TIMEOUT = 10.seconds
        val SILENCE_TIMEOUT = 15.seconds
        val LISTEN_TIMEOUT = 60.seconds
        const val UNKNOWN_SERVICE = "Android"

        fun Bundle?.text(): String? =
            this?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim()?.ifEmpty { null }

        fun whyUnavailable(support: RecognitionSupport, language: Language) = when {
            support.languages[language]?.onDevice in setOf(OnDevice.DOWNLOADABLE, OnDevice.DOWNLOADING) ->
                RecognitionError.LANGUAGE_NOT_INSTALLED
            support.serviceName == null -> RecognitionError.NO_SERVICE
            else -> RecognitionError.LANGUAGE_NOT_SUPPORTED
        }

        fun errorOf(code: Int): RecognitionError = when (code) {
            SpeechRecognizer.ERROR_NO_MATCH -> RecognitionError.NO_MATCH
            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> RecognitionError.NO_SPEECH
            SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> RecognitionError.BUSY
            SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> RecognitionError.NETWORK
            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> RecognitionError.PERMISSION
            SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> RecognitionError.LANGUAGE_NOT_SUPPORTED
            SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> RecognitionError.LANGUAGE_NOT_INSTALLED
            SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> RecognitionError.TOO_MANY_REQUESTS
            SpeechRecognizer.ERROR_AUDIO -> RecognitionError.MICROPHONE
            // ERROR_CLIENT, ERROR_SERVER, ERROR_SERVER_DISCONNECTED and any added later.
            else -> RecognitionError.SERVICE_FAILED
        }
    }
}
