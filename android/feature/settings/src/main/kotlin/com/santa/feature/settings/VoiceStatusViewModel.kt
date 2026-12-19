package com.santa.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.santa.domain.Language
import com.santa.domain.RecognitionSupport
import com.santa.domain.SpeechRecognizerGateway
import com.santa.domain.SpeechSynthesizerGateway
import com.santa.domain.SynthesisSupport
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class VoiceStatusUiState(
    val checking: Boolean = true,
    /** Null until the first check is done. */
    val recognition: RecognitionSupport? = null,
    val synthesis: SynthesisSupport? = null,
    /** Languages whose recognition download was asked for on this visit. */
    val requested: Set<Language> = emptySet(),
)

/** Asks the phone every time, because voices come and go outside SANTA. */
@HiltViewModel
class VoiceStatusViewModel @Inject constructor(
    private val recognizer: SpeechRecognizerGateway,
    private val synthesizer: SpeechSynthesizerGateway,
) : ViewModel() {
    private val _state = MutableStateFlow(VoiceStatusUiState())
    val state: StateFlow<VoiceStatusUiState> = _state.asStateFlow()
    private var check: Job? = null

    fun refresh() {
        if (check?.isActive == true) return
        check = viewModelScope.launch {
            _state.update { it.copy(checking = true) }
            coroutineScope {
                val recognition = async { recognizer.support(refresh = true) }
                val synthesis = async { synthesizer.support(refresh = true) }
                val found = recognition.await() to synthesis.await()
                _state.update { it.copy(checking = false, recognition = found.first, synthesis = found.second) }
            }
        }
    }

    fun onDownloadRecognition(language: Language) {
        _state.update { it.copy(requested = it.requested + language) }
        viewModelScope.launch { recognizer.downloadModel(language) }
    }
}
