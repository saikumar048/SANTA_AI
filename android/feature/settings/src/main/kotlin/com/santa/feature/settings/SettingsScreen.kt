package com.santa.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.santa.core.ui.SubScreen
import com.santa.domain.Language
import com.santa.domain.Pairing
import com.santa.domain.VoiceSettings

@Composable
fun SettingsRoute(
    onBack: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenVoiceStatus: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    SubScreen(stringResource(R.string.settings_title), onBack) {
        state?.let { loaded ->
            ServerSection(loaded, viewModel)
            HorizontalDivider()
            Heading(R.string.settings_language, R.string.settings_language_help)
            LanguageChoice(loaded.saved.language, viewModel::onLanguageChange)
            HorizontalDivider()
            VoiceSection(loaded.saved.voice, viewModel::onVoiceChange, onOpenVoiceStatus)
            HorizontalDivider()
            TextButton(onOpenAbout) { Text(stringResource(R.string.settings_about)) }
        }
    }
}

@Composable
private fun ServerSection(state: SettingsUiState, viewModel: SettingsViewModel) {
    Text(stringResource(R.string.settings_server), style = MaterialTheme.typography.titleMedium)
    Text(
        when (state.saved.pairing) {
            Pairing.PAIRED -> stringResource(R.string.settings_paired, state.saved.backendUrl)
            Pairing.NONE -> stringResource(R.string.settings_not_paired)
            Pairing.REJECTED -> stringResource(R.string.settings_rejected)
        },
    )
    OutlinedTextField(
        value = state.url,
        onValueChange = viewModel::onUrlChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.settings_url)) },
        singleLine = true,
        enabled = !state.busy,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
    )
    OutlinedTextField(
        value = state.code,
        onValueChange = viewModel::onCodeChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.settings_code)) },
        supportingText = { Text(stringResource(R.string.settings_code_help)) },
        singleLine = true,
        enabled = !state.busy,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
    )
    state.error?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.error) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(viewModel::onPair, enabled = state.canPair) {
            Text(stringResource(if (state.busy) R.string.settings_pairing else R.string.settings_pair))
        }
        if (state.saved.pairing == Pairing.PAIRED) {
            OutlinedButton(viewModel::onUnpair, enabled = !state.busy) {
                Text(stringResource(R.string.settings_unpair))
            }
        }
    }
}

@Composable
internal fun VoiceSection(
    voice: VoiceSettings,
    onChange: ((VoiceSettings) -> VoiceSettings) -> Unit,
    onOpenVoiceStatus: () -> Unit,
) {
    Heading(R.string.settings_voice, R.string.settings_voice_help)
    OutlinedButton(onOpenVoiceStatus) { Text(stringResource(R.string.settings_voice_status)) }
    Toggle(R.string.settings_speak, R.string.settings_speak_help, voice.speakReplies) { on ->
        onChange { it.copy(speakReplies = on) }
    }
    Toggle(R.string.settings_script, R.string.settings_script_help, voice.nativeScript) { on ->
        onChange { it.copy(nativeScript = on) }
    }
    var rate by remember(voice.speechRate) { mutableFloatStateOf(voice.speechRate) }
    Column {
        val label = stringResource(R.string.settings_rate, rate)
        Text(label)
        Slider(
            value = rate,
            onValueChange = { rate = it },
            modifier = Modifier.semantics { contentDescription = label },
            valueRange = VoiceSettings.RATES,
            steps = RATE_STEPS,
            onValueChangeFinished = { rate.let { new -> onChange { it.copy(speechRate = new) } } },
        )
    }
    Heading(R.string.settings_listen, R.string.settings_listen_help)
    LanguageChoice(voice.recognition) { language -> onChange { it.copy(recognition = language) } }
}

private const val RATE_STEPS = 14 // Stops at every 0.1 from 0.5 to 2.0.

@Composable
private fun Heading(title: Int, help: Int) {
    Column {
        Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
        Text(stringResource(help), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Toggle(title: Int, help: Int, on: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(on, role = Role.Switch, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(title))
            Text(stringResource(help), style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = on, onCheckedChange = null)
    }
}

@Composable
private fun LanguageChoice(selected: Language, onSelect: (Language) -> Unit) {
    Column(Modifier.selectableGroup()) {
        for (language in Language.entries) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .selectable(language == selected, role = Role.RadioButton) { onSelect(language) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                RadioButton(selected = language == selected, onClick = null)
                Text(language.nativeName)
            }
        }
    }
}
