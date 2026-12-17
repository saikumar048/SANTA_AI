package com.santa.feature.assistant

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.santa.domain.ChatItem
import com.santa.domain.ConnectionStatus
import com.santa.domain.ConversationRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AssistantUiState(
    val items: List<ChatItem> = emptyList(),
    val connection: ConnectionStatus = ConnectionStatus.CONNECTING,
    val draft: String = "",
) {
    val canSend: Boolean
        get() = connection == ConnectionStatus.CONNECTED &&
            draft.isNotBlank() &&
            (items.lastOrNull() as? ChatItem.Assistant)?.status?.inProgress != true
}

@HiltViewModel
class AssistantViewModel @Inject constructor(
    private val conversation: ConversationRepository,
    private val saved: SavedStateHandle,
) : ViewModel() {
    private val draft = saved.getStateFlow(DRAFT, "")

    val state: StateFlow<AssistantUiState> =
        combine(conversation.items, conversation.connection, draft, ::AssistantUiState)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), AssistantUiState())

    fun onDraftChange(text: String) {
        saved[DRAFT] = text
    }

    fun onSend() {
        if (!state.value.canSend) return
        val text = draft.value.trim()
        saved[DRAFT] = ""
        viewModelScope.launch { conversation.send(text) }
    }

    fun onRetryReply() {
        viewModelScope.launch { conversation.retryLast() }
    }

    fun onReconnect() = conversation.reconnectNow()

    private companion object {
        const val DRAFT = "draft"
    }
}
