package com.santa.feature.assistant

import android.Manifest
import android.content.pm.PackageManager.PERMISSION_GRANTED
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.santa.core.ui.openAppSettings
import com.santa.core.ui.openVoiceInstaller
import com.santa.domain.ChatItem
import com.santa.domain.ConnectionStatus
import com.santa.domain.DetectedLanguage
import com.santa.domain.ReplyStatus
import com.santa.core.ui.R as UiR

@Composable
fun AssistantRoute(
    onOpenSettings: () -> Unit,
    onOpenVoiceStatus: () -> Unit,
    viewModel: AssistantViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activity = LocalActivity.current
    val microphone = Manifest.permission.RECORD_AUDIO
    val askPermission = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        val canAskAgain = activity?.shouldShowRequestPermissionRationale(microphone) == true
        viewModel.onPermissionResult(granted, canAskAgain)
    }
    LifecycleStartEffect(viewModel) {
        viewModel.onShown()
        // Rotation recreates the screen at once, so it does not end what is going on.
        onStopOrDispose { if (activity?.isChangingConfigurations != true) viewModel.onHidden() }
    }
    AssistantScreen(
        state = state,
        onDraftChange = viewModel::onDraftChange,
        onSend = viewModel::onSend,
        onRetryReply = viewModel::onRetryReply,
        onReconnect = viewModel::onReconnect,
        onOpenSettings = onOpenSettings,
        voice = VoiceActions(
            onMic = {
                val granted = ContextCompat.checkSelfPermission(context, microphone) == PERMISSION_GRANTED
                viewModel.onMicTapped(granted)
            },
            onCancelListening = viewModel::onCancelListening,
            onStopSpeaking = viewModel::onStopSpeaking,
            onDismissProblem = viewModel::onProblemDismissed,
            onSpeakRepliesChange = viewModel::onSpeakRepliesChange,
            onLanguageChange = viewModel::onListenLanguageChange,
            onAskPermission = {
                viewModel.onMicPromptDismissed()
                askPermission.launch(microphone)
            },
            onDismissPrompt = viewModel::onMicPromptDismissed,
            onOpenAppSettings = {
                viewModel.onMicPromptDismissed()
                context.openAppSettings()
            },
            onInstallVoice = { context.openVoiceInstaller(enginePackage = null) },
            onOpenVoiceStatus = onOpenVoiceStatus,
        ),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AssistantScreen(
    state: AssistantUiState,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    onRetryReply: () -> Unit,
    onReconnect: () -> Unit,
    onOpenSettings: () -> Unit,
    voice: VoiceActions = VoiceActions(),
) {
    state.micPrompt?.let { MicPromptDialog(it, voice) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.assistant_title)) },
                actions = {
                    val speak = state.voiceSettings.speakReplies
                    IconButton(onClick = { voice.onSpeakRepliesChange(!speak) }) {
                        Icon(
                            painterResource(if (speak) UiR.drawable.ic_volume else UiR.drawable.ic_volume_off),
                            stringResource(if (speak) R.string.voice_mute else R.string.voice_unmute),
                        )
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(
                            painterResource(UiR.drawable.ic_settings),
                            stringResource(R.string.assistant_open_settings),
                        )
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding(),
        ) {
            ConnectionBar(state.connection, onReconnect, onOpenSettings)
            Transcript(state, onRetryReply, Modifier.weight(1f))
            VoiceBar(state, voice)
            InputBar(state, onDraftChange, onSend, voice)
        }
    }
}

@Composable
private fun ConnectionBar(status: ConnectionStatus, onReconnect: () -> Unit, onPair: () -> Unit) {
    val (text, color) = when (status) {
        ConnectionStatus.CONNECTED -> R.string.connection_connected to MaterialTheme.colorScheme.secondary
        ConnectionStatus.CONNECTING -> R.string.connection_connecting to MaterialTheme.colorScheme.outline
        ConnectionStatus.OFFLINE -> R.string.connection_offline to MaterialTheme.colorScheme.error
        ConnectionStatus.SERVER_UNREACHABLE -> R.string.connection_unreachable to MaterialTheme.colorScheme.error
        ConnectionStatus.NOT_PAIRED -> R.string.connection_not_paired to MaterialTheme.colorScheme.outline
        ConnectionStatus.AUTH_FAILED -> R.string.connection_auth_failed to MaterialTheme.colorScheme.error
    }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            Modifier
                .size(10.dp)
                .background(color, CircleShape),
        )
        Text(
            stringResource(text),
            Modifier
                .weight(1f)
                .semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.labelLarge,
        )
        when (status) {
            ConnectionStatus.NOT_PAIRED, ConnectionStatus.AUTH_FAILED ->
                TextButton(onPair) { Text(stringResource(R.string.connection_pair)) }
            ConnectionStatus.OFFLINE, ConnectionStatus.SERVER_UNREACHABLE ->
                TextButton(onReconnect) { Text(stringResource(R.string.connection_retry)) }
            ConnectionStatus.CONNECTING, ConnectionStatus.CONNECTED -> Unit
        }
    }
}

@Composable
private fun Transcript(state: AssistantUiState, onRetryReply: () -> Unit, modifier: Modifier) {
    if (state.items.isEmpty()) {
        Box(modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
            Text(
                stringResource(R.string.assistant_empty),
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    val listState = rememberLazyListState()
    LaunchedEffect(state.items.size) { listState.scrollToItem(0) }
    // Reversed, so item 0 is the newest and the list keeps its position from the bottom edge.
    // The newest message then stays visible while a reply grows and when rotation, insets or
    // the keyboard shrink the list after it was laid out.
    LazyColumn(
        modifier.fillMaxWidth().padding(horizontal = 12.dp),
        state = listState,
        reverseLayout = true,
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.Bottom),
    ) {
        items(state.items.asReversed(), key = { it.id }) { item ->
            when (item) {
                is ChatItem.User -> Bubble(Alignment.CenterEnd, MaterialTheme.colorScheme.primaryContainer) {
                    Column {
                        Text(item.text)
                        item.detected?.let { DetectedNote(it) }
                    }
                }
                is ChatItem.Assistant -> Bubble(
                    Alignment.CenterStart,
                    MaterialTheme.colorScheme.surfaceContainerHigh,
                ) {
                    val isLast = item == state.items.last()
                    Reply(item, state.connection, onRetryReply.takeIf { isLast })
                }
                is ChatItem.ContextLost -> Text(
                    stringResource(R.string.assistant_context_lost),
                    Modifier.fillMaxWidth().padding(8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/** Shown only when it says something the bubble does not: romanized or mixed text. */
@Composable
private fun DetectedNote(detected: DetectedLanguage) {
    if (detected.confidence < 0.6 || !(detected.romanized || detected.codeMixed)) return
    val text = when {
        detected.romanized && detected.codeMixed -> R.string.detected_romanized_mixed
        detected.romanized -> R.string.detected_romanized
        else -> R.string.detected_mixed
    }
    Text(stringResource(text, detected.language.nativeName), style = MaterialTheme.typography.labelSmall)
}

@Composable
private fun Bubble(alignment: Alignment, color: Color, content: @Composable () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = alignment) {
        Surface(color = color, shape = MaterialTheme.shapes.large, modifier = Modifier.widthIn(max = 320.dp)) {
            Box(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                SelectionContainer { content() }
            }
        }
    }
}

@Composable
private fun Reply(reply: ChatItem.Assistant, connection: ConnectionStatus, onRetry: (() -> Unit)?) {
    Column {
        if (reply.text.isNotEmpty()) Text(reply.text)
        val note = MaterialTheme.typography.bodySmall
        when (val status = reply.status) {
            ReplyStatus.Waiting -> {
                val connected = connection == ConnectionStatus.CONNECTED
                Text(
                    stringResource(if (connected) R.string.assistant_thinking else R.string.assistant_queued),
                    style = note,
                )
            }
            ReplyStatus.Streaming, ReplyStatus.Complete -> Unit
            ReplyStatus.Truncated -> Text(stringResource(R.string.assistant_truncated), style = note)
            is ReplyStatus.Failed -> {
                Text(status.reason, color = MaterialTheme.colorScheme.error, style = note)
                if (status.retryable && onRetry != null) {
                    TextButton(onRetry) { Text(stringResource(R.string.assistant_retry)) }
                }
            }
        }
    }
}

@Composable
private fun InputBar(
    state: AssistantUiState,
    onDraftChange: (String) -> Unit,
    onSend: () -> Unit,
    voice: VoiceActions,
) {
    val listening = state.voice is VoiceState.Listening
    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedTextField(
                value = state.input,
                readOnly = !state.inputEditable,
                onValueChange = onDraftChange,
                modifier = Modifier.weight(1f),
                placeholder = { Text(stringResource(R.string.assistant_input_hint)) },
                maxLines = 5,
                shape = MaterialTheme.shapes.extraLarge,
            )
            IconButton(
                onClick = voice.onMic,
                enabled = listening || state.canListen,
                modifier = Modifier.padding(bottom = 4.dp),
            ) {
                Icon(
                    painterResource(if (listening) UiR.drawable.ic_stop else UiR.drawable.ic_mic),
                    stringResource(if (listening) R.string.assistant_mic_stop else R.string.assistant_mic),
                )
            }
            FilledIconButton(
                onClick = onSend,
                enabled = state.canSend,
                modifier = Modifier.padding(bottom = 4.dp),
            ) {
                Icon(painterResource(UiR.drawable.ic_send), stringResource(R.string.assistant_send))
            }
        }
        ListenCaption(state, voice)
    }
}
