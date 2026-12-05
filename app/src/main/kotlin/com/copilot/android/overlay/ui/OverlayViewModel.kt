package com.copilot.android.overlay.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.copilot.android.agent.orchestrator.AgentRunner
import com.copilot.android.core.AgentEvent
import com.copilot.android.core.ChatMessage
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.PendingAction
import com.copilot.android.core.PendingChoice
import com.copilot.android.core.tts.TtsManager
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.voice.LiveVoiceManager
import com.copilot.android.voice.VoiceInputManager
import com.copilot.android.voice.WakeWordDetector
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * ViewModel for the overlay chat panel.
 * Bridges user input (text + voice) → [AgentRunner] → chat message list,
 * pending confirmations, disambiguation choices and plan progress.
 */
class OverlayViewModel(
    private val agentRunner: AgentRunner,
    private val voiceInputManager: VoiceInputManager,
    private val liveVoiceManager: LiveVoiceManager,
    private val wakeWordDetector: WakeWordDetector,
    private val ttsManager: TtsManager,
    private val preferences: CopilotPreferences,
) : ViewModel() {

    private val _inFlightUserMessage = MutableStateFlow<ChatMessage?>(null)
    private val _streamingAgentMessage = MutableStateFlow<ChatMessage?>(null)

    val messages: StateFlow<List<ChatMessage>> = combine(
        agentRunner.conversationHistory,
        _inFlightUserMessage,
        _streamingAgentMessage,
    ) { history, inFlightUser, streamingAgent ->
        buildList {
            addAll(history)
            if (inFlightUser != null) add(inFlightUser)
            if (streamingAgent != null) add(streamingAgent)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val pendingActions: StateFlow<List<PendingAction>> = agentRunner.pendingActions
    val pendingChoices: StateFlow<List<PendingChoice>> = agentRunner.pendingChoices
    val idleTimeoutSec: Flow<Int> = preferences.overlayIdleTimeoutSec

    /** Latest model-reported plan progress ("step x/y — goal"), null when unknown. */
    data class PlanProgress(val goal: String, val currentStep: Int, val totalSteps: Int)

    private val _planProgress = MutableStateFlow<PlanProgress?>(null)
    val planProgress: StateFlow<PlanProgress?> = _planProgress.asStateFlow()

    private val _isExpanded = MutableStateFlow(false)
    val isExpanded: StateFlow<Boolean> = _isExpanded.asStateFlow()

    val isVoiceCaptureListening: StateFlow<Boolean> = voiceInputManager.isListening
    val isLiveSessionActive: StateFlow<Boolean> = liveVoiceManager.isActive
    val isWakeWordListening: StateFlow<Boolean> = wakeWordDetector.isListening
    val isListening: StateFlow<Boolean> = combine(
        voiceInputManager.isListening,
        wakeWordDetector.isListening,
        liveVoiceManager.isActive,
    ) { voiceCapture, wakeWord, liveActive -> voiceCapture || wakeWord || liveActive }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val isSpeaking: StateFlow<Boolean> = combine(
        ttsManager.isSpeaking,
        liveVoiceManager.isModelSpeaking,
    ) { ttsSpeaking, liveSpeaking -> ttsSpeaking || liveSpeaking }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Word currently being spoken by Phonon (word-timestamp driven). */
    private val _currentSpokenWord = MutableStateFlow<String?>(null)
    val currentSpokenWord: StateFlow<String?> = _currentSpokenWord.asStateFlow()

    /**
     * Live partial transcription text to show in the input field while the user
     * is still speaking. Empty when not listening. Prefers the Live session's
     * input transcription when a live voice session is active.
     */
    val partialTranscript: StateFlow<String> = combine(
        voiceInputManager.partialTranscript,
        liveVoiceManager.inputTranscript,
        liveVoiceManager.isActive,
    ) { voicePartial, liveInput, liveActive ->
        if (liveActive) liveInput else voicePartial
    }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** Text of the last failed turn, offered as a one-tap retry in the error banner. */
    private val _errorRetryText = MutableStateFlow<String?>(null)
    val errorRetryText: StateFlow<String?> = _errorRetryText.asStateFlow()

    private val _inferenceSource = MutableStateFlow<InferenceSource?>(null)
    val inferenceSource: StateFlow<InferenceSource?> = _inferenceSource.asStateFlow()

    init {
        // Voice transcript → agent
        viewModelScope.launch {
            voiceInputManager.transcript.collect { transcript ->
                if (transcript.isNotBlank()) {
                    sendMessage(transcript)
                }
            }
        }

        // Delegated Live-voice tool calls → same event pipeline as typed input.
        // TTS is suppressed inside collectAgentEvents while a live session is
        // active because the Live model speaks the response itself.
        viewModelScope.launch {
            liveVoiceManager.agentEvents.collect { event ->
                collectAgentEvents(flowOf(event))
            }
        }

        // Phonon word timestamps → karaoke-style current word for the overlay
        viewModelScope.launch {
            ttsManager.spokenWords.collect { timestamp ->
                _currentSpokenWord.value = timestamp.word
            }
        }
        viewModelScope.launch {
            ttsManager.isSpeaking.collect { speaking ->
                if (!speaking) _currentSpokenWord.value = null
            }
        }
    }

    // -----------------------------------------------------------------------
    // User actions
    // -----------------------------------------------------------------------

    fun sendMessage(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || _isSending.value) return

        _isSending.value = true
        voiceInputManager.setAssistantActive(true)
        if (ttsManager.isBusy.value) ttsManager.stop()
        _errorMessage.value = null
        _errorRetryText.value = null
        _planProgress.value = null
        _inFlightUserMessage.value = ChatMessage(text = trimmed, fromUser = true)
        _streamingAgentMessage.value = ChatMessage(text = "", fromUser = false)

        // A typed message takes over the microphone — end any live voice session
        // first so the two capture paths never contend for the mic.
        if (liveVoiceManager.isActive.value) liveVoiceManager.stopSession()

        viewModelScope.launch {
            try {
                collectAgentEvents(agentRunner.sendMessage(trimmed))
            } finally {
                _inFlightUserMessage.value = null
                _streamingAgentMessage.value = null
                _isSending.value = false
                voiceInputManager.setAssistantActive(false)
            }
        }
    }

    fun confirmAction(actionId: String) {
        if (_isSending.value) return
        _isSending.value = true
        voiceInputManager.setAssistantActive(true)
        viewModelScope.launch {
            try {
                collectAgentEvents(agentRunner.confirmAction(actionId))
            } finally {
                _inFlightUserMessage.value = null
                _streamingAgentMessage.value = null
                _isSending.value = false
                voiceInputManager.setAssistantActive(false)
            }
        }
    }

    fun selectChoice(choiceId: String, optionId: String) {
        if (_isSending.value) return
        _isSending.value = true
        voiceInputManager.setAssistantActive(true)
        viewModelScope.launch {
            try {
                collectAgentEvents(agentRunner.selectChoice(choiceId, optionId))
            } finally {
                _inFlightUserMessage.value = null
                _streamingAgentMessage.value = null
                _isSending.value = false
                voiceInputManager.setAssistantActive(false)
            }
        }
    }

    fun dismissChoice(choiceId: String) {
        agentRunner.dismissChoice(choiceId)
    }

    fun rejectAction(actionId: String) {
        agentRunner.rejectAction(actionId)
    }

    fun startNewSession() {
        _errorMessage.value = null
        _planProgress.value = null
        _inFlightUserMessage.value = null
        _streamingAgentMessage.value = null
        ttsManager.stop()
        agentRunner.startNewSession()
    }

    fun dismissError() {
        _errorMessage.value = null
        _errorRetryText.value = null
    }

    /** Resends the last failed user message. */
    fun retryLastMessage() {
        val text = _errorRetryText.value ?: return
        _errorRetryText.value = null
        _errorMessage.value = null
        sendMessage(text)
    }

    fun speakMessage(text: String) {
        if (text.isNotBlank()) ttsManager.speak(text)
    }

    fun toggleMic() {
        if (_isSending.value) return
        if (liveVoiceManager.isActive.value) {
            liveVoiceManager.stopSession()
            return
        }
        viewModelScope.launch {
            if (preferences.isLiveVoiceEnabled.first()) {
                liveVoiceManager.startSession()
            } else if (voiceInputManager.isListening.value) {
                voiceInputManager.stopListening()
            } else {
                if (ttsManager.isBusy.value) ttsManager.stop()
                voiceInputManager.startListening()
            }
        }
    }

    fun expand() {
        _isExpanded.value = true
    }

    fun collapse() {
        _isExpanded.value = false
    }

    // -----------------------------------------------------------------------
    // Event collection
    // -----------------------------------------------------------------------

    private suspend fun collectAgentEvents(events: Flow<AgentEvent>) {
        var speechStreamStarted = false
        events.collect { event ->
            when (event) {
                is AgentEvent.Token -> {
                    // While a Live voice session is active the Live model speaks
                    // the response itself — render tokens but skip local TTS.
                    val liveActive = liveVoiceManager.isActive.value
                    if (!speechStreamStarted && !liveActive) {
                        speechStreamStarted = true
                        ttsManager.beginSpeechStream()
                    }
                    if (!liveActive) ttsManager.appendSpeechDelta(event.text)
                    val current = _streamingAgentMessage.value
                    _streamingAgentMessage.value = (current ?: ChatMessage(text = "", fromUser = false))
                        .let { it.copy(text = it.text + event.text) }
                }
                is AgentEvent.ResponseComplete -> {
                    _inferenceSource.value = event.source
                    _inFlightUserMessage.value = null
                    _streamingAgentMessage.value = null
                    if (event.fullText.isNotBlank()) {
                        if (speechStreamStarted) {
                            ttsManager.endSpeechStream(event.fullText)
                        } else if (!liveVoiceManager.isActive.value) {
                            ttsManager.speakIfAuto(event.fullText)
                        }
                    }
                    speechStreamStarted = false
                }
                is AgentEvent.NeedsChoice -> {
                    // Options render from agentRunner.pendingChoices as tappable cards.
                    _inFlightUserMessage.value = null
                    _streamingAgentMessage.value = null
                    if (speechStreamStarted) {
                        speechStreamStarted = false
                        ttsManager.endSpeechStream("")
                    }
                }
                is AgentEvent.ProgressUpdate -> {
                    _planProgress.value = PlanProgress(
                        goal = event.goal,
                        currentStep = event.currentStep,
                        totalSteps = event.totalSteps,
                    )
                }
                is AgentEvent.NeedsConfirmation -> {
                    // Confirmation cards are rendered directly from agentRunner.pendingActions.
                    _inFlightUserMessage.value = null
                    _streamingAgentMessage.value = null
                    if (speechStreamStarted) {
                        speechStreamStarted = false
                        ttsManager.endSpeechStream("")
                    }
                }
                is AgentEvent.Error -> {
                    Timber.w("Agent error: %s", event.userMessage)
                    _errorRetryText.value = _inFlightUserMessage.value?.text
                    _inFlightUserMessage.value = null
                    _streamingAgentMessage.value = null
                    if (speechStreamStarted) {
                        speechStreamStarted = false
                        ttsManager.endSpeechStream("")
                    }
                    _errorMessage.value = event.userMessage
                }
                is AgentEvent.ToolCall -> { /* Silent — result appended to ResponseComplete */ }
            }
        }
    }
}
