package com.santa.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.santa.core.ui.SubScreen
import com.santa.core.ui.openTextToSpeechSettings
import com.santa.core.ui.openVoiceInstaller
import com.santa.domain.Language
import com.santa.domain.LanguageRecognition
import com.santa.domain.OnDevice
import com.santa.domain.RecognitionSupport
import com.santa.domain.ServiceSupport
import com.santa.domain.SynthesisSupport
import com.santa.domain.VoiceAvailability

@Composable
fun VoiceStatusRoute(onBack: () -> Unit, viewModel: VoiceStatusViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    // Checked again on every return, for instance from installing a voice.
    LifecycleResumeEffect(viewModel) {
        viewModel.refresh()
        onPauseOrDispose {}
    }
    VoiceStatusScreen(
        state = state,
        onBack = onBack,
        onRefresh = viewModel::refresh,
        onInstallVoices = { context.openVoiceInstaller(state.synthesis?.enginePackage) },
        onOpenSpeechSettings = { context.openTextToSpeechSettings() },
        onDownloadRecognition = viewModel::onDownloadRecognition,
    )
}

@Composable
internal fun VoiceStatusScreen(
    state: VoiceStatusUiState,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onInstallVoices: () -> Unit,
    onOpenSpeechSettings: () -> Unit,
    onDownloadRecognition: (Language) -> Unit,
) {
    SubScreen(stringResource(R.string.status_title), onBack) {
        if (state.checking) LinearProgressIndicator(Modifier.fillMaxWidth())
        val recognition = state.recognition ?: return@SubScreen
        val synthesis = state.synthesis ?: return@SubScreen
        Text(
            recognition.serviceName?.let { stringResource(R.string.status_service, it) }
                ?: stringResource(R.string.status_no_service),
        )
        Text(
            synthesis.engineName?.let { stringResource(R.string.status_engine, it) }
                ?: stringResource(R.string.status_no_engine),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onRefresh, enabled = !state.checking) { Text(stringResource(R.string.status_refresh)) }
            OutlinedButton(onOpenSpeechSettings) { Text(stringResource(R.string.status_speech_settings)) }
        }
        for (language in Language.spoken) {
            LanguageCard(
                language, recognition, synthesis, language in state.requested,
                onInstallVoices, onDownloadRecognition,
            )
        }
        Text(stringResource(R.string.status_note), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun LanguageCard(
    language: Language,
    recognition: RecognitionSupport,
    synthesis: SynthesisSupport,
    requested: Boolean,
    onInstallVoices: () -> Unit,
    onDownloadRecognition: (Language) -> Unit,
) {
    val listen = recognition.languages.getValue(language)
    val speak = synthesis.voices.getValue(language)
    Card(Modifier.fillMaxWidth().testTag("status-${language.tag}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                stringResource(R.string.status_language, language.nativeName, checkNotNull(language.locale)),
                style = MaterialTheme.typography.titleMedium,
            )
            Text(stringResource(listenText(listen, recognition.serviceName != null)))
            if (listen.onDevice == OnDevice.DOWNLOADABLE) {
                OutlinedButton({ onDownloadRecognition(language) }, enabled = !requested) {
                    Text(stringResource(if (requested) R.string.status_requested else R.string.status_download))
                }
            }
            Text(stringResource(speakText(speak, synthesis.engineName != null)))
            if (speak == VoiceAvailability.DATA_MISSING || speak == VoiceAvailability.ONLINE_ONLY) {
                OutlinedButton(onInstallVoices) { Text(stringResource(R.string.status_install)) }
            }
        }
    }
}

private fun listenText(listen: LanguageRecognition, hasService: Boolean): Int = when {
    listen.onDevice == OnDevice.INSTALLED -> R.string.status_listen_device
    !hasService -> R.string.status_listen_none
    listen.service == ServiceSupport.YES -> R.string.status_listen_service
    listen.service == ServiceSupport.UNKNOWN -> R.string.status_listen_unknown
    listen.onDevice == OnDevice.DOWNLOADING -> R.string.status_listen_downloading
    listen.onDevice == OnDevice.DOWNLOADABLE -> R.string.status_listen_downloadable
    else -> R.string.status_listen_none
}

private fun speakText(speak: VoiceAvailability, hasEngine: Boolean): Int = when (speak) {
    VoiceAvailability.INSTALLED -> R.string.status_speak_installed
    VoiceAvailability.ONLINE_ONLY -> R.string.status_speak_online
    VoiceAvailability.DATA_MISSING -> R.string.status_speak_missing
    VoiceAvailability.NOT_SUPPORTED ->
        if (hasEngine) R.string.status_speak_unsupported else R.string.status_speak_no_engine
}
