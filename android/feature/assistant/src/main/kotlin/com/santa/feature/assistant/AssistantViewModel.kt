package com.santa.feature.assistant

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.santa.domain.AudioRoute
import com.santa.domain.ChatItem
import com.santa.domain.ConnectionStatus
import com.santa.domain.ConversationRepository
import com.santa.domain.Language
import com.santa.domain.PhoneLanguages
import com.santa.domain.RecognitionError
import com.santa.domain.RecognitionEvent
import com.santa.domain.RecognitionSupport
import com.santa.domain.ReplyStatus
import com.santa.domain.SettingsRepository
import com.santa.domain.SpeechRecognizerGateway
import com.santa.domain.SpeechResult
import com.santa.domain.SpeechSynthesizerGateway
import com.santa.domain.VoiceSettings
import com.santa.domain.recognitionLanguage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

sealed interface VoiceState {
    data object Idle : VoiceState

    /** The microphone is open, or about to be. This is the only state in which it can be. */
    data class Listening(
        val language: Language,
        val route: AudioRoute? = null,
        val heard: String = "",
    ) : VoiceState

    /** The microphone is closed and the words are being worked out. */
    data class Recognizing(val heard: String) : VoiceState

    /** The words were sent and SANTA is answering. */
    data object Thinking : VoiceState

    data class Speaking(val language: Language) : VoiceState

    data class Failed(val problem: VoiceProblem) : VoiceState
}

sealed interface VoiceProblem {
    val language: Language

    data class Listening(val error: RecognitionError, override val language: Language) : VoiceProblem

    data class Speaking(val result: SpeechResult, override val language: Language) : VoiceProblem
}

/** Dialogs about the microphone permission. */
enum class MicPrompt {
    /** Explains why, before Android asks. */
    RATIONALE,

    /** Refused this time. */
    DENIED,

    /** Android no longer shows its question, so only the app's settings can change it. */
    BLOCKED,
}

data class AssistantUiState(
    val items: List<ChatItem> = emptyList(),
    val connection: ConnectionStatus = ConnectionStatus.CONNECTING,
    val draft: String = "",
    val voiceSettings: VoiceSettings = VoiceSettings(),
    val voice: VoiceState = VoiceState.Idle,
    val micPrompt: MicPrompt? = null,
    /** What a tap on the microphone would listen for, and where the audio would go. */
    val listenLanguage: Language = Language.ENGLISH,
    val listenRoute: AudioRoute? = null,
    val speechService: String? = null,
) {
    private val ready: Boolean
        get() = connection == ConnectionStatus.CONNECTED &&
            (items.lastOrNull() as? ChatItem.Assistant)?.status?.inProgress != true
    private val hearing: Boolean
        get() = voice is VoiceState.Listening || voice is VoiceState.Recognizing

    val canSend: Boolean get() = ready && !hearing && draft.isNotBlank()
    val canListen: Boolean get() = ready && !hearing

    /** The text box shows the words as they are recognized, without losing a typed draft. */
    val input: String
        get() = when (voice) {
            is VoiceState.Listening -> voice.heard
            is VoiceState.Recognizing -> voice.heard
            else -> draft
        }
    val inputEditable: Boolean get() = !hearing
}

@HiltViewModel
class AssistantViewModel @Inject constructor(
    private val conversation: ConversationRepository,
    private val settings: SettingsRepository,
    private val recognizer: SpeechRecognizerGateway,
    private val synthesizer: SpeechSynthesizerGateway,
    private val phoneLanguages: PhoneLanguages,
    private val saved: SavedStateHandle,
) : ViewModel() {
    private data class Local(
        val voice: VoiceState = VoiceState.Idle,
        val micPrompt: MicPrompt? = null,
        val support: RecognitionSupport? = null,
    )

    private val draft = saved.getStateFlow(DRAFT, "")
    private val local = MutableStateFlow(Local())
    private val voiceSettings = settings.settings.map { it.voice }

    private var listening: Job? = null
    private var speaking: Job? = null
    private var visible = false

    /** Replies that finished before, so that none is read out twice or after the fact. */
    private val handled = conversation.items.value.filter(::isFinishedReply).mapTo(mutableSetOf()) { it.id }

    val state: StateFlow<AssistantUiState> = combine(
        conversation.items,
        conversation.connection,
        draft,
        voiceSettings,
        local,
    ) { items, connection, draft, voice, local ->
        val language = recognitionLanguage(voice.recognition, items, phoneLanguages.tags())
        AssistantUiState(
            items, connection, draft, voice, local.voice, local.micPrompt, language,
            local.support?.route(language), local.support?.serviceName,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AssistantUiState())

    init {
        viewModelScope.launch { conversation.items.collect(::onItems) }
    }

    fun onDraftChange(text: String) {
        if (state.value.inputEditable) saved[DRAFT] = text
    }

    fun onSend() {
        if (!state.value.canSend) return
        stopSpeaking()
        onProblemDismissed()
        val text = draft.value.trim()
        saved[DRAFT] = ""
        viewModelScope.launch { conversation.send(text) }
    }

    fun onRetryReply() {
        viewModelScope.launch { conversation.retryLast() }
    }

    fun onReconnect() = conversation.reconnectNow()

    /** The screen became visible. Nothing is heard or said while it is not. */
    fun onShown() {
        visible = true
        viewModelScope.launch {
            val support = recognizer.support()
            local.update { it.copy(support = support) }
        }
    }

    fun onHidden() {
        visible = false
        stopSpeaking()
        stopListening()
    }

    /** Starts listening, or ends the sentence if already listening. */
    fun onMicTapped(permissionGranted: Boolean) {
        val current = local.value.voice
        if (current is VoiceState.Listening) {
            if (current.route == null) {
                // Not open yet, so there is nothing to finish, and it must not open after this.
                onCancelListening()
            } else {
                recognizer.finish()
                setVoice(VoiceState.Recognizing(current.heard))
            }
            return
        }
        if (!state.value.canListen) return
        if (permissionGranted) startListening() else prompt(MicPrompt.RATIONALE)
    }

    fun onPermissionResult(granted: Boolean, canAskAgain: Boolean) {
        prompt(if (granted) null else if (canAskAgain) MicPrompt.DENIED else MicPrompt.BLOCKED)
        if (granted && state.value.canListen) startListening()
    }

    fun onMicPromptDismissed() = prompt(null)

    /** Closes the microphone and throws away what was heard. */
    fun onCancelListening() {
        listening?.cancel()
        setVoice(VoiceState.Idle)
    }

    fun onStopSpeaking() = stopSpeaking()

    fun onProblemDismissed() {
        local.update { if (it.voice is VoiceState.Failed) it.copy(voice = VoiceState.Idle) else it }
    }

    fun onSpeakRepliesChange(on: Boolean) {
        if (!on) stopSpeaking()
        viewModelScope.launch { settings.updateVoice { it.copy(speakReplies = on) } }
    }

    fun onListenLanguageChange(language: Language) {
        viewModelScope.launch { settings.updateVoice { it.copy(recognition = language) } }
    }

    private fun startListening() {
        stopSpeaking()
        listening?.cancel()
        val language = state.value.listenLanguage
        setVoice(VoiceState.Listening(language))
        listening = viewModelScope.launch {
            recognizer.listen(language).collect { event -> onRecognition(event, language) }
            // The gateway promises a result. If it breaks that, do not look as if still listening.
            if (hearing()) fail(VoiceProblem.Listening(RecognitionError.SERVICE_FAILED, language))
        }
    }

    private suspend fun onRecognition(event: RecognitionEvent, language: Language) {
        val voice = local.value.voice
        when (event) {
            is RecognitionEvent.Opening ->
                if (voice is VoiceState.Listening) setVoice(voice.copy(route = event.route))
            is RecognitionEvent.Partial -> when (voice) {
                is VoiceState.Listening -> setVoice(voice.copy(heard = event.text))
                is VoiceState.Recognizing -> setVoice(VoiceState.Recognizing(event.text))
                else -> Unit
            }
            RecognitionEvent.SpeechEnded ->
                if (voice is VoiceState.Listening) setVoice(VoiceState.Recognizing(voice.heard))
            is RecognitionEvent.Final -> deliver(event.text)
            is RecognitionEvent.Failed -> fail(VoiceProblem.Listening(event.error, language))
        }
    }

    private suspend fun deliver(text: String) {
        val busy = (conversation.items.value.lastOrNull() as? ChatItem.Assistant)?.status?.inProgress == true
        if (conversation.connection.value == ConnectionStatus.CONNECTED && !busy) {
            setVoice(VoiceState.Thinking)
            conversation.send(text)
        } else {
            keepInDraft(text)
            setVoice(VoiceState.Idle)
        }
    }

    private fun onItems(items: List<ChatItem>) {
        val reply = items.lastOrNull() as? ChatItem.Assistant ?: return
        if (reply.status.inProgress) return
        // The chat itself explains a failed reply.
        if (local.value.voice == VoiceState.Thinking) setVoice(VoiceState.Idle)
        if (isFinishedReply(reply) && handled.add(reply.id) && visible && !hearing()) speak(reply)
    }

    private fun speak(reply: ChatItem.Assistant) {
        speaking?.cancel()
        speaking = viewModelScope.launch {
            val voice = voiceSettings.first()
            if (!voice.speakReplies) return@launch
            val language = reply.language ?: state.value.listenLanguage
            setVoice(VoiceState.Speaking(language))
            val result = synthesizer.speak(reply.text, language, voice.speechRate)
            if (result == SpeechResult.FINISHED || result == SpeechResult.INTERRUPTED) {
                setVoice(VoiceState.Idle)
            } else {
                fail(VoiceProblem.Speaking(result, language))
            }
        }
    }

    private fun stopSpeaking() {
        speaking?.cancel()
        local.update { if (it.voice is VoiceState.Speaking) it.copy(voice = VoiceState.Idle) else it }
    }

    /** Unlike a cancel, keeps the words heard so far for the user to finish by hand. */
    private fun stopListening() {
        listening?.cancel()
        val heard = when (val voice = local.value.voice) {
            is VoiceState.Listening -> voice.heard
            is VoiceState.Recognizing -> voice.heard
            else -> return
        }
        keepInDraft(heard)
        setVoice(VoiceState.Idle)
    }

    private fun keepInDraft(text: String) {
        saved[DRAFT] = listOf(draft.value.trim(), text.trim()).filter { it.isNotEmpty() }.joinToString(" ")
    }

    private fun hearing() = local.value.voice.let { it is VoiceState.Listening || it is VoiceState.Recognizing }

    private fun setVoice(voice: VoiceState) = local.update { it.copy(voice = voice) }

    private fun fail(problem: VoiceProblem) = setVoice(VoiceState.Failed(problem))

    private fun prompt(prompt: MicPrompt?) = local.update { it.copy(micPrompt = prompt) }

    private companion object {
        const val DRAFT = "draft"

        fun isFinishedReply(item: ChatItem) = item is ChatItem.Assistant &&
            (item.status == ReplyStatus.Complete || item.status == ReplyStatus.Truncated)
    }
}
