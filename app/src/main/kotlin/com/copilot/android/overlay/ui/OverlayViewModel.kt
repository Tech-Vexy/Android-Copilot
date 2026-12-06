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
import com.copilot.android.voice.VoiceInputManager
import com.copilot.android.voice.WakeWordDetector
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import timber.log.Timber
/**
 * ViewModel for the overlay chat panel.
 * Bridges user input (text + voice) → [AgentRunner] → chat message list,
 * pending confirmations, disambiguation choices and plan progress.
 */
class OverlayViewModel(
    private val agentRunner: AgentRunner,
    private val voiceInputManager: VoiceInputManager,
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
    val isWakeWordListening: StateFlow<Boolean> = wakeWordDetector.isListening
    val isListening: StateFlow<Boolean> = combine(
        voiceInputManager.isListening,
        wakeWordDetector.isListening,
    ) { voiceCapture, wakeWord -> voiceCapture || wakeWord }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    val isSpeaking: StateFlow<Boolean> = ttsManager.isSpeaking

    /**
     * Live partial transcription text to show in the input field while the user
     * is still speaking. Empty when not listening.
     */
    val partialTranscript: StateFlow<String> = voiceInputManager.partialTranscript
        .stateIn(viewModelScope, SharingStarted.Eagerly, "")

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _voiceSessionActive = MutableStateFlow(false)
    val isVoiceSessionActive: StateFlow<Boolean> = _voiceSessionActive.asStateFlow()
    private var voiceSessionJob: kotlinx.coroutines.Job? = null

    /** In-flight agent turn (send/confirm/choice) so the bubble can cancel it. */
    private var turnJob: kotlinx.coroutines.Job? = null

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    /** Text of the last failed turn, offered as a one-tap retry in the error banner. */
    private val _errorRetryText = MutableStateFlow<String?>(null)
    val errorRetryText: StateFlow<String?> = _errorRetryText.asStateFlow()

    /** Set when a voice session is deactivated mid-turn; suppresses the pending reply's TTS once. */
    private var suppressAutoSpeechOnce = false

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

        turnJob = viewModelScope.launch {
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
        turnJob = viewModelScope.launch {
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
        turnJob = viewModelScope.launch {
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
        suppressAutoSpeechOnce = false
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

    /** Mic button inside the expanded sheet — plain start/stop capture. */
    fun toggleMic() {
        if (_isSending.value) return
        viewModelScope.launch {
            if (voiceInputManager.isListening.value) {
                voiceInputManager.stopListening()
            } else {
                if (ttsManager.isBusy.value) ttsManager.stop()
                voiceInputManager.startListening()
            }
        }
    }

    /**
     * Collapsed-bubble tap toggles a continuous voice session: the mic opens
     * a VAD capture window, the transcript goes to the agent, the mic pauses
     * while the agent works and device TTS speaks the reply, then a fresh
     * capture window opens — repeating until the bubble is tapped again,
     * which tears the whole session down (mic, agent speech, wake-word gate).
     */
    fun onBubbleTap() {
        if (_voiceSessionActive.value) {
            _voiceSessionActive.value = false
            voiceInputManager.setSessionActive(false)
            voiceInputManager.stopListening()
            // If an agent turn is still in flight, don't let its response be
            // spoken after the user asked to deactivate the session.
            if (_isSending.value) suppressAutoSpeechOnce = true
            ttsManager.stop()
            voiceSessionJob?.cancel()
            voiceSessionJob = null
            return
        }
        // Assistant busy (agent turn in flight or reply still speaking):
        // tapping the bubble stops it — cancels the turn, aborts the
        // inference stream, and silences TTS.
        if (_isSending.value || ttsManager.isBusy.value || voiceInputManager.isAssistantActive.value) {
            Timber.i("Bubble tap: stopping active assistant turn")
            turnJob?.cancel()
            turnJob = null
            ttsManager.stop()
            voiceInputManager.stopListening()
            voiceInputManager.setAssistantActive(false)
            return
        }
        _voiceSessionActive.value = true
        voiceInputManager.setSessionActive(true)
        if (ttsManager.isBusy.value) ttsManager.stop()
        voiceSessionJob?.cancel()
        voiceSessionJob = viewModelScope.launch {
            voiceInputManager.startListening()
            while (_voiceSessionActive.value) {
                // Only accept the outcome of the capture window opened for
                // this iteration — the shared event flow can still hold
                // results from captures that ran outside the session (wake
                // word, manual mic, system recognition) which must not
                // kill or fake-trigger the loop.
                val captureId = voiceInputManager.captureId
                val event = voiceInputManager.captureEvents.first { it.captureId == captureId }
                when (event) {
                    // An explicit stop (assist UI hidden, system recognition
                    // cancelled, user stop) ends the session rather than
                    // reopening the mic behind the caller's back.
                    is VoiceInputManager.CaptureEvent.Cancelled -> {
                        _voiceSessionActive.value = false
                        voiceInputManager.setSessionActive(false)
                        break
                    }
                    is VoiceInputManager.CaptureEvent.Error -> {
                        if (!event.isSilenceTimeout) {
                            _voiceSessionActive.value = false
                            voiceInputManager.setSessionActive(false)
                            break
                        }
                    }
                    is VoiceInputManager.CaptureEvent.Transcript -> Unit
                }
                // Wait for the agent turn and spoken reply to finish before
                // opening a fresh VAD window. isAssistantActive flips as soon
                // as a transcript lands — before sendMessage marks the turn
                // busy — so the mic can't reopen in the gap and record the
                // assistant's own TTS output.
                while (_voiceSessionActive.value &&
                    (_isSending.value || voiceInputManager.isAssistantActive.value || ttsManager.isBusy.value)
                ) {
                    delay(100)
                }
                if (_voiceSessionActive.value) {
                    delay(200)
                    voiceInputManager.startListening()
                }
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
                    if (!speechStreamStarted) {
                        speechStreamStarted = true
                        ttsManager.beginSpeechStream()
                    }
                    ttsManager.appendSpeechDelta(event.text)
                    val current = _streamingAgentMessage.value
                    _streamingAgentMessage.value = (current ?: ChatMessage(text = "", fromUser = false))
                        .let { it.copy(text = it.text + event.text) }
                }
                is AgentEvent.ResponseComplete -> {
                    _inferenceSource.value = event.source
                    _inFlightUserMessage.value = null
                    _streamingAgentMessage.value = null
                    val suppressSpeech = suppressAutoSpeechOnce
                    suppressAutoSpeechOnce = false
                    if (event.fullText.isNotBlank() && !suppressSpeech) {
                        if (speechStreamStarted) {
                            ttsManager.endSpeechStream(event.fullText)
                        } else {
                            ttsManager.speakIfAuto(event.fullText)
                        }
                    } else if (speechStreamStarted) {
                        ttsManager.endSpeechStream("")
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
                    suppressAutoSpeechOnce = false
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
