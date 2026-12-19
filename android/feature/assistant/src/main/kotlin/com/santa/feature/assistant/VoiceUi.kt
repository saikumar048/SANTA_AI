package com.santa.feature.assistant

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.santa.domain.AudioRoute
import com.santa.domain.Language
import com.santa.domain.RecognitionError
import com.santa.domain.SpeechResult
import com.santa.core.ui.R as UiR

/** What the voice controls can ask for. Grouped because every layer passes them on. */
data class VoiceActions(
    val onMic: () -> Unit = {},
    val onCancelListening: () -> Unit = {},
    val onStopSpeaking: () -> Unit = {},
    val onDismissProblem: () -> Unit = {},
    val onSpeakRepliesChange: (Boolean) -> Unit = {},
    val onLanguageChange: (Language) -> Unit = {},
    val onAskPermission: () -> Unit = {},
    val onDismissPrompt: () -> Unit = {},
    val onOpenAppSettings: () -> Unit = {},
    val onInstallVoice: () -> Unit = {},
    val onOpenVoiceStatus: () -> Unit = {},
)

internal const val MIC_INDICATOR = "mic-indicator"

/** Shown above the text box whenever voice is doing something, or has failed. */
@Composable
internal fun VoiceBar(state: AssistantUiState, actions: VoiceActions) {
    when (val voice = state.voice) {
        VoiceState.Idle -> Unit
        is VoiceState.Listening -> Bar(
            MaterialTheme.colorScheme.errorContainer,
            stringResource(R.string.voice_listening, voice.language.nativeName),
            detail = voice.route?.let { routeText(it, state.speechService) },
            leading = { MicIndicator() },
        ) {
            TextButton(actions.onCancelListening) { Text(stringResource(R.string.voice_cancel)) }
            Button(actions.onMic) { Text(stringResource(R.string.voice_done)) }
        }
        is VoiceState.Recognizing -> Bar(
            MaterialTheme.colorScheme.surfaceContainerHigh,
            stringResource(R.string.voice_recognizing),
            leading = { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) },
        ) {
            TextButton(actions.onCancelListening) { Text(stringResource(R.string.voice_cancel)) }
        }
        VoiceState.Thinking -> Bar(
            MaterialTheme.colorScheme.surfaceContainerHigh,
            stringResource(R.string.voice_waiting),
            leading = { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) },
        )
        is VoiceState.Speaking -> Bar(
            MaterialTheme.colorScheme.secondaryContainer,
            stringResource(R.string.voice_speaking, voice.language.nativeName),
            leading = { Icon(painterResource(UiR.drawable.ic_volume), null) },
        ) {
            Button(actions.onStopSpeaking) { Text(stringResource(R.string.voice_stop)) }
        }
        is VoiceState.Failed -> ProblemBar(voice.problem, actions)
    }
}

@Composable
private fun ProblemBar(problem: VoiceProblem, actions: VoiceActions) = Bar(
    MaterialTheme.colorScheme.surfaceContainerHigh,
    problemText(problem),
) {
    TextButton(actions.onDismissProblem) { Text(stringResource(R.string.voice_dismiss)) }
    when {
        problem is VoiceProblem.Speaking && problem.result == SpeechResult.VOICE_MISSING ->
            Button(actions.onInstallVoice) { Text(stringResource(R.string.voice_install)) }
        needsVoiceStatus(problem) ->
            Button(actions.onOpenVoiceStatus) { Text(stringResource(R.string.voice_status)) }
        problem is VoiceProblem.Listening && problem.error == RecognitionError.PERMISSION ->
            Button(actions.onOpenAppSettings) { Text(stringResource(R.string.mic_open_settings)) }
        problem is VoiceProblem.Listening ->
            Button(actions.onMic) { Text(stringResource(R.string.voice_again)) }
    }
}

private fun needsVoiceStatus(problem: VoiceProblem): Boolean = when (problem) {
    is VoiceProblem.Listening -> problem.error in setOf(
        RecognitionError.NO_SERVICE,
        RecognitionError.LANGUAGE_NOT_SUPPORTED,
        RecognitionError.LANGUAGE_NOT_INSTALLED,
    )
    is VoiceProblem.Speaking ->
        problem.result == SpeechResult.NO_ENGINE || problem.result == SpeechResult.LANGUAGE_NOT_SUPPORTED
}

@Composable
private fun problemText(problem: VoiceProblem): String {
    val text = when (problem) {
        is VoiceProblem.Listening -> when (problem.error) {
            RecognitionError.NO_MATCH -> R.string.listen_no_match
            RecognitionError.NO_SPEECH -> R.string.listen_no_speech
            RecognitionError.BUSY -> R.string.listen_busy
            RecognitionError.NETWORK -> R.string.listen_network
            RecognitionError.PERMISSION -> R.string.listen_permission
            RecognitionError.LANGUAGE_NOT_SUPPORTED -> R.string.listen_language_unsupported
            RecognitionError.LANGUAGE_NOT_INSTALLED -> R.string.listen_language_missing
            RecognitionError.NO_SERVICE -> R.string.listen_no_service
            RecognitionError.TOO_MANY_REQUESTS -> R.string.listen_too_many
            RecognitionError.MICROPHONE -> R.string.listen_microphone
            RecognitionError.SERVICE_FAILED -> R.string.listen_failed
        }
        is VoiceProblem.Speaking -> when (problem.result) {
            SpeechResult.VOICE_MISSING -> R.string.speak_missing
            SpeechResult.LANGUAGE_NOT_SUPPORTED -> R.string.speak_unsupported
            SpeechResult.NO_ENGINE -> R.string.speak_no_engine
            SpeechResult.SOUND_UNAVAILABLE -> R.string.speak_sound
            SpeechResult.FAILED, SpeechResult.FINISHED, SpeechResult.INTERRUPTED -> R.string.speak_failed
        }
    }
    return stringResource(text, problem.language.nativeName)
}

@Composable
private fun Bar(
    color: Color,
    text: String,
    detail: String? = null,
    leading: (@Composable () -> Unit)? = null,
    buttons: @Composable () -> Unit = {},
) {
    Surface(
        color = color,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                leading?.invoke()
                Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                    Text(text)
                    if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall)
                }
            }
            Row(
                Modifier.align(Alignment.End),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) { buttons() }
        }
    }
}

/** The red dot that means the microphone is open. */
@Composable
private fun MicIndicator() {
    val alpha by rememberInfiniteTransition(label = "mic").animateFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
        label = "mic",
    )
    Box(
        Modifier
            .testTag(MIC_INDICATOR)
            .size(16.dp)
            .alpha(alpha)
            .background(MaterialTheme.colorScheme.error, CircleShape),
    )
}

@Composable
private fun routeText(route: AudioRoute, service: String?): String = when (route) {
    AudioRoute.ON_DEVICE -> stringResource(R.string.route_on_device)
    AudioRoute.SPEECH_SERVICE -> stringResource(R.string.route_service, service.orEmpty())
}

/** Says before the microphone opens what it would listen for and where the audio would go. */
@Composable
internal fun ListenCaption(state: AssistantUiState, actions: VoiceActions) {
    var open by remember { mutableStateOf(false) }
    val language = state.listenLanguage.nativeName
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box {
            TextButton({ open = true }, enabled = state.inputEditable) {
                val automatic = state.voiceSettings.recognition == Language.AUTO
                Text(stringResource(if (automatic) R.string.listen_auto else R.string.listen_fixed, language))
            }
            DropdownMenu(open, { open = false }) {
                for (choice in Language.entries) {
                    DropdownMenuItem(
                        text = { Text(choice.nativeName) },
                        onClick = {
                            open = false
                            actions.onLanguageChange(choice)
                        },
                    )
                }
            }
        }
        // While listening, the bar above says it.
        state.listenRoute?.takeIf { state.inputEditable }?.let {
            Text(
                routeText(it, state.speechService),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun MicPromptDialog(prompt: MicPrompt, actions: VoiceActions) {
    val (title, body) = when (prompt) {
        MicPrompt.RATIONALE -> R.string.mic_rationale_title to R.string.mic_rationale_body
        MicPrompt.DENIED -> R.string.mic_denied_title to R.string.mic_denied_body
        MicPrompt.BLOCKED -> R.string.mic_denied_title to R.string.mic_blocked_body
    }
    AlertDialog(
        onDismissRequest = actions.onDismissPrompt,
        icon = { Icon(painterResource(UiR.drawable.ic_mic), null) },
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(body)) },
        confirmButton = {
            when (prompt) {
                MicPrompt.RATIONALE ->
                    TextButton(actions.onAskPermission) { Text(stringResource(R.string.mic_continue)) }
                MicPrompt.DENIED ->
                    TextButton(actions.onDismissPrompt) { Text(stringResource(R.string.mic_ok)) }
                MicPrompt.BLOCKED ->
                    TextButton(actions.onOpenAppSettings) { Text(stringResource(R.string.mic_open_settings)) }
            }
        },
        dismissButton = {
            if (prompt != MicPrompt.DENIED) {
                TextButton(actions.onDismissPrompt) { Text(stringResource(R.string.mic_not_now)) }
            }
        },
    )
}
