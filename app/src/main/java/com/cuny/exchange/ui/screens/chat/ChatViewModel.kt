package com.cuny.exchange.ui.screens.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.cuny.exchange.data.model.Message
import com.cuny.exchange.data.model.Thread
import com.cuny.exchange.data.repository.AuthRepository
import com.cuny.exchange.data.repository.ChatRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ChatUiState(
    val thread: Thread? = null,
    val currentUserId: String = "",
    val counterpartName: String = "",
    val counterpartCampus: String = "",
    val messages: List<Message> = emptyList(),
    val draftText: String = "",
    val otherDrafts: List<String> = emptyList(),
    val isSending: Boolean = false,
    val errorMessage: String? = null
)

class ChatViewModel(
    private val threadId: String,
    private val chatRepository: ChatRepository,
    private val authRepository: AuthRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChatUiState())
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private var isScreenVisible = false
    private var session = 0L
    private var sendJob: Job? = null
    private var readJob: Job? = null

    init {
        viewModelScope.launch {
            authRepository.currentUserFlow.map { it?.id }.distinctUntilChanged().collectLatest { userId ->
                val epoch = ++session
                sendJob?.cancel()
                readJob?.cancel()
                _uiState.value = ChatUiState(currentUserId = userId.orEmpty())
                if (userId == null) return@collectLatest
                try {
                    val messages = chatRepository.getMessagesFlow(threadId).retryWhen { error, attempt ->
                        if (error is CancellationException || attempt >= 3) false
                        else {
                            delay(1000L * (attempt + 1))
                            true
                        }
                    }
                    chatRepository.getThreadFlow(threadId).combine(messages) { thread, items ->
                        thread to items
                    }.collect { (thread, items) ->
                        if (!isCurrent(epoch, userId)) return@collect
                        if (thread == null || (userId != thread.buyerId && userId != thread.sellerId)) {
                            _uiState.value = ChatUiState(currentUserId = userId)
                        } else {
                            val buyer = userId == thread.buyerId
                            _uiState.update { it.copy(
                                thread = thread,
                                counterpartName = (if (buyer) thread.sellerName else thread.buyerName).ifBlank { "Student" },
                                counterpartCampus = if (buyer) thread.sellerCampus else thread.buyerCampus,
                                messages = items
                            ) }
                            markReadIfVisible()
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isCurrent(epoch, userId)) _uiState.update { it.copy(errorMessage = e.localizedMessage ?: "Failed to load chat") }
                }
            }
        }
    }

    private fun isCurrent(epoch: Long, userId: String) =
        epoch == session && authRepository.currentUserId == userId

    private fun markReadIfVisible() {
        val state = _uiState.value
        val id = state.currentUserId
        val epoch = session
        if (!isScreenVisible || readJob?.isActive == true || state.thread?.unreadUserIds?.contains(id) != true) return
        readJob = viewModelScope.launch {
            repeat(2) { attempt ->
                if (!isScreenVisible || !isCurrent(epoch, id)) return@launch
                if (chatRepository.markThreadRead(threadId, id).isSuccess) return@launch
                if (attempt == 0) delay(500L)
            }
        }
    }

    fun onScreenVisible() {
        isScreenVisible = true
        markReadIfVisible()
    }

    fun onScreenHidden() {
        isScreenVisible = false
    }

    fun onDraftChanged(text: String) {
        if (text.length <= 1000 && _uiState.value.thread != null) _uiState.update { it.copy(draftText = text) }
    }

    fun switchDraft() {
        _uiState.update { state ->
            if (state.otherDrafts.isEmpty() || state.isSending) state else state.copy(
                draftText = state.otherDrafts.first(),
                otherDrafts = state.otherDrafts.drop(1) + listOf(state.draftText).filter { it.isNotEmpty() }
            )
        }
    }

    fun sendMessage() {
        val state = _uiState.value
        val id = state.currentUserId
        val epoch = session
        val draft = state.draftText
        if (state.thread == null || !isCurrent(epoch, id) || draft.isBlank() || state.isSending) return
        _uiState.update { it.copy(isSending = true, draftText = "") }

        fun restore(error: Throwable) {
            if (!isCurrent(epoch, id) || _uiState.value.thread == null) return
            _uiState.update { current ->
                val empty = current.draftText.isEmpty()
                current.copy(
                    draftText = if (empty) draft else current.draftText,
                    otherDrafts = if (empty) current.otherDrafts else current.otherDrafts + draft,
                    errorMessage = "Failed to send message: ${error.localizedMessage ?: "Please retry"}"
                )
            }
        }

        sendJob = viewModelScope.launch {
            try {
                if (!isCurrent(epoch, id)) return@launch
                chatRepository.sendMessage(threadId, draft.trim()) { error ->
                    viewModelScope.launch { restore(error) }
                }.getOrThrow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                restore(e)
            } finally {
                if (isCurrent(epoch, id)) _uiState.update { it.copy(isSending = false) }
            }
        }
    }

    fun clearErrorMessage() {
        _uiState.update { it.copy(errorMessage = null) }
    }
}

class ChatViewModelFactory(
    private val threadId: String,
    private val chatRepository: ChatRepository,
    private val authRepository: AuthRepository
) : ViewModelProvider.Factory {
    @Suppress("UNCHECKED_CAST")
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        if (modelClass.isAssignableFrom(ChatViewModel::class.java)) {
            return ChatViewModel(threadId, chatRepository, authRepository) as T
        }
        throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
}
