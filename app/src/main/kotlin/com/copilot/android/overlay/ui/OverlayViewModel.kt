package com.copilot.android.overlay.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.copilot.android.core.AgentEvent
import com.copilot.android.core.InferenceSource
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.davoice.DavoiceVoiceManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * Thin adapter between [OverlayRoot] and [DavoiceVoiceManager]: the DaVoice
 * pipeline owns the chat history, voice capture, TTS and agent turns; this
 * ViewModel only forwards state and user actions.
 */
class OverlayViewModel(
    private val voice: DavoiceVoiceManager,
    private val preferences: CopilotPreferences,
) : ViewModel() {

    val messages: StateFlow<List<com.copilot.android.core.ChatMessage>> = voice.messages
    val pendingActions: StateFlow<List<com.copilot.android.core.PendingAction>> = voice.pendingActions
    val pendingChoices: StateFlow<List<com.copilot.android.core.PendingChoice>> = voice.pendingChoices
    val idleTimeoutSec: Flow<Int> = preferences.overlayIdleTimeoutSec

    data class PlanProgress(val goal: String, val currentStep: Int, val totalSteps: Int)
    val planProgress: StateFlow<PlanProgress?> = voice.planProgress
        .map { p -> p?.let { PlanProgress(it.goal, it.currentStep, it.totalSteps) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _isExpanded = MutableStateFlow(false)
    val isExpanded: StateFlow<Boolean> = _isExpanded.asStateFlow()

    val isVoiceCaptureListening: StateFlow<Boolean> = voice.isVoiceCaptureListening
    val isWakeWordListening: StateFlow<Boolean> = voice.isWakeWordListening
    val isListening: StateFlow<Boolean> = voice.isListening
    val isSpeaking: StateFlow<Boolean> = voice.isSpeaking
    val isSending: StateFlow<Boolean> = voice.isSending
    val isVoiceSessionActive: StateFlow<Boolean> = voice.isVoiceSessionActive
    val partialTranscript: StateFlow<String> = voice.partialTranscript
    val errorMessage: StateFlow<String?> = voice.errorMessage
    val errorRetryText: StateFlow<String?> = voice.errorRetryText
    val inferenceSource: StateFlow<InferenceSource?> = voice.inferenceSource

    init {
        // Kick off voice-model downloads + engine setup as soon as the overlay exists.
        voice.ensureReady()
    }

    fun sendMessage(text: String) {
        viewModelScope.launch { voice.sendMessage(text).collect { } }
    }

    fun confirmAction(actionId: String) = voice.confirmAction(actionId)
    fun rejectAction(actionId: String) = voice.rejectAction(actionId)
    fun selectChoice(choiceId: String, optionId: String) = voice.selectChoice(choiceId, optionId)
    fun dismissChoice(choiceId: String) = voice.dismissChoice(choiceId)

    fun startNewSession() = voice.startNewSession()
    fun dismissError() = voice.dismissError()
    fun retryLastMessage() {
        val text = voice.errorRetryText.value ?: return
        sendMessage(text)
    }
    fun speakMessage(text: String) = voice.speakMessage(text)
    fun toggleMic() = voice.toggleMic()
    fun onBubbleTap() = voice.onBubbleTap()
    fun expand() { _isExpanded.value = true }
    fun collapse() { _isExpanded.value = false }
}
