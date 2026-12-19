package com.santa.feature.settings

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.santa.domain.AppSettings
import com.santa.domain.BackendUrlResult
import com.santa.domain.Language
import com.santa.domain.PairingResult
import com.santa.domain.SettingsRepository
import com.santa.domain.VoiceSettings
import com.santa.domain.parseBackendUrl
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Named

data class SettingsUiState(
    val saved: AppSettings,
    val url: String,
    val code: String,
    val busy: Boolean,
    @param:StringRes val error: Int?,
) {
    val canPair: Boolean get() = !busy && url.isNotBlank() && code.isNotBlank()
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val repository: SettingsRepository,
    @param:Named("allowCleartext") private val allowCleartext: Boolean,
) : ViewModel() {
    // Not in SavedStateHandle: the pairing code must not be written to disk.
    private data class Form(
        val url: String? = null,
        val code: String = "",
        val busy: Boolean = false,
        val error: Int? = null,
    )

    private val form = MutableStateFlow(Form())

    /** Null until the saved settings have loaded. */
    val state: StateFlow<SettingsUiState?> = combine(repository.settings, form) { saved, form ->
        SettingsUiState(saved, form.url ?: saved.backendUrl, form.code, form.busy, form.error)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    fun onUrlChange(url: String) = form.update { it.copy(url = url, error = null) }

    fun onCodeChange(code: String) = form.update { it.copy(code = code, error = null) }

    fun onLanguageChange(language: Language) {
        viewModelScope.launch { repository.setLanguage(language) }
    }

    fun onVoiceChange(change: (VoiceSettings) -> VoiceSettings) {
        viewModelScope.launch { repository.updateVoice(change) }
    }

    fun onUnpair() {
        viewModelScope.launch { repository.unpair() }
    }

    fun onPair() {
        val current = state.value?.takeIf { it.canPair } ?: return
        val url = when (val parsed = parseBackendUrl(current.url, allowCleartext)) {
            is BackendUrlResult.Valid -> parsed.url
            BackendUrlResult.Malformed -> return fail(R.string.pair_malformed)
            BackendUrlResult.CleartextNotAllowed -> return fail(R.string.pair_cleartext)
        }
        form.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            when (repository.pair(url, current.code.trim())) {
                PairingResult.SUCCESS -> form.value = Form()
                PairingResult.WRONG_CODE -> fail(R.string.pair_wrong_code)
                PairingResult.TOO_MANY_ATTEMPTS -> fail(R.string.pair_throttled)
                PairingResult.UNREACHABLE -> fail(R.string.pair_unreachable)
                PairingResult.UNEXPECTED_RESPONSE -> fail(R.string.pair_unexpected)
            }
        }
    }

    private fun fail(@StringRes error: Int) = form.update { it.copy(busy = false, error = error) }
}
