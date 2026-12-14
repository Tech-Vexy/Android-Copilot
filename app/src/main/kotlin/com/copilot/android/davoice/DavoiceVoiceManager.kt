package com.copilot.android.davoice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.copilot.android.agent.device.DeviceActionExecutor
import com.copilot.android.agent.device.DeviceCapabilityRegistry
import com.copilot.android.agent.memory.MemoryAgent
import com.copilot.android.agent.workflow.WorkflowAgent
import com.copilot.android.core.AgentEvent
import com.copilot.android.core.ChatMessage
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.PendingAction
import com.copilot.android.core.PendingChoice
import com.copilot.android.core.RiskTier
import com.copilot.android.core.inference.InferenceEngine
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.davoice.agent.CopilotLlm
import com.copilot.android.davoice.tts.LanguagePacks
import com.copilot.android.davoice.util.Obj
import com.copilot.android.davoice.util.str
import com.copilot.android.davoice.voice.AssetInstaller
import com.copilot.android.davoice.voice.SpeakerItem
import com.copilot.android.davoice.voice.SpeechController
import com.copilot.android.davoice.voice.SpeakerVerificationController
import com.copilot.android.davoice.voice.WakewordController
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Owns the DaVoice voice pipeline for Copilot: wake word, on-device STT/TTS,
 * the local agent model (with Copilot's device tools), remote hand-over to the
 * cloud inference provider, and confirmation-gated tool calls.
 *
 * Replaces the old SpeechRecognizer + Android-TTS + Koog-only path for the
 * overlay chat; [com.copilot.android.agent.orchestrator.AgentRunner] remains
 * for non-voice callers.
 */
@Singleton
class DavoiceVoiceManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val capabilityRegistry: DeviceCapabilityRegistry,
    private val actionExecutor: DeviceActionExecutor,
    private val memoryAgent: MemoryAgent,
    private val workflowAgent: WorkflowAgent,
    private val inferenceEngine: InferenceEngine,
    private val preferences: CopilotPreferences,
) {
    private val assets = AssetInstaller(context)
    private val packs = LanguagePacks(
        { asset -> context.assets.open(asset).bufferedReader().readText() },
        context.filesDir,
    )
    private val speech = SpeechController(context)
    private val wakeword = WakewordController(context)
    private val llm = CopilotLlm(
        context, DavoiceConfig.DAVOICE_LICENSE_KEY,
        capabilityRegistry, actionExecutor, memoryAgent, workflowAgent, inferenceEngine,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // ---- UI state -------------------------------------------------------------------------------

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()

    private val _isListening = MutableStateFlow(false)
    val isVoiceCaptureListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _isWakeWordListening = MutableStateFlow(false)
    val isWakeWordListening: StateFlow<Boolean> = _isWakeWordListening.asStateFlow()

    private val _isListeningCombined = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListeningCombined.asStateFlow()

    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private val _voiceSessionActive = MutableStateFlow(false)
    val isVoiceSessionActive: StateFlow<Boolean> = _voiceSessionActive.asStateFlow()
    private var voiceSessionJob: Job? = null

    data class PlanProgress(val goal: String, val currentStep: Int, val totalSteps: Int)
    private val _planProgress = MutableStateFlow<PlanProgress?>(null)
    val planProgress: StateFlow<PlanProgress?> = _planProgress.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()
    private val _errorRetryText = MutableStateFlow<String?>(null)
    val errorRetryText: StateFlow<String?> = _errorRetryText.asStateFlow()

    private val _inferenceSource = MutableStateFlow<InferenceSource?>(null)
    val inferenceSource: StateFlow<InferenceSource?> = _inferenceSource.asStateFlow()

    private val _downloadProgress = MutableStateFlow<Float?>(null)
    val downloadProgress: StateFlow<Float?> = _downloadProgress.asStateFlow()
    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _pendingConfirmations = MutableStateFlow<List<PendingAction>>(emptyList())
    val pendingActions: StateFlow<List<PendingAction>> = _pendingConfirmations.asStateFlow()
    private val _pendingChoices = MutableStateFlow<List<PendingChoice>>(emptyList())
    val pendingChoices: StateFlow<List<PendingChoice>> = _pendingChoices.asStateFlow()

    private val confirmationWaiters = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()

    // ---- turn plumbing ----------------------------------------------------------------------------

    private var turnJob: Job? = null
    @Volatile private var assistantActive = false

    /** Sentence queue feeding TTS; one consumer keeps playback order. Recreated to drop pending sentences. */
    private var speechQueue = Channel<String>(Channel.UNLIMITED)
    private var speakerJob: Job? = null
    private var speakingQueued = 0

    private var lastTranscript = ""
    private var silenceJob: Job? = null
    private var sttEpoch = 0

    init {
        llm.confirmToolHandler = { request -> onConfirmTool(request) }
        scope.launch {
            combine(_isListening, _isWakeWordListening) { a, b -> a || b }
                .collect { _isListeningCombined.value = it }
        }
        scope.launch { collectSpeechEvents() }
        startSpeaker()
        wakeword.onDetection = { _, _ -> onWakeWord() }
    }

    private fun startSpeaker() {
        speakerJob?.cancel()
        val queue = speechQueue
        speakerJob = scope.launch {
            for (sentence in queue) {
                if (sentence.isBlank()) continue
                speakingQueued++
                _isSpeaking.value = true
                try {
                    speech.speak(sentence)
                } catch (t: Throwable) {
                    Timber.w(t, "TTS speak failed")
                }
                speakingQueued--
                if (speakingQueued <= 0) _isSpeaking.value = false
            }
        }
    }

    /** Drops every queued sentence and stops current playback. */
    private fun flushSpeech() {
        speakingQueued = 0
        _isSpeaking.value = false
        speechQueue.close()
        speechQueue = Channel(Channel.UNLIMITED)
        startSpeaker()
    }

    // ---- readiness ---------------------------------------------------------------------------------

    @Volatile private var ready = false
    @Volatile private var preparing = false
    private var wakewordCreated = false

    fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** Downloads voice models and sets up wake word + STT/TTS. Idempotent. */
    fun ensureReady() {
        if (ready || preparing) return
        preparing = true
        scope.launch {
            try {
                val language = resolveLanguage()
                _statusMessage.value = "Preparing voice…"
                if (!packs.isReady(language)) {
                    packs.download(language, { done, total ->
                        _downloadProgress.value = if (total > 0) done.toFloat() / total else null
                    })
                }
                val license = DavoiceConfig.DAVOICE_LICENSE_KEY
                check(license.isNotBlank()) { "DaVoice license key is not configured" }
                if (!wakewordCreated) {
                    wakeword.setAudioRoutingConfig(DavoiceConfig.audioRoutingJson())
                    wakeword.create(DavoiceConfig.WAKE_WORDS)
                    check(wakeword.setLicense(license) && speech.setLicense(license)) {
                        "DaVoice license rejected — contact info@davoice.io"
                    }
                    wakewordCreated = true
                }
                speech.initAll(
                    sttLocale(language), packs.modelPath(language), null,
                    DavoiceConfig.SV_SPEAKER_ID, speakers = svSpeakers(),
                )
                speech.pauseSpeechRecognition()
                speech.getAllVoices().firstOrNull()?.let { speech.changeVoice(it) }

                if (preferences.isWakeWordEnabled.first()) {
                    wakeword.startKeywordDetection()
                    _isWakeWordListening.value = true
                }
                ready = true
                _statusMessage.value = null
                launch { warmAgent() }
            } catch (t: Throwable) {
                Timber.e(t, "DaVoice ensureReady failed")
                _statusMessage.value = "Voice setup failed: ${t.message}"
                _errorMessage.value = "Voice setup failed: ${t.message}"
            } finally {
                preparing = false
            }
        }
    }

    private fun svSpeakers(): List<SpeakerItem>? {
        val enrollment = SpeakerVerificationController(context, assets).loadSavedEnrollment() ?: return null
        return listOf(SpeakerItem(DavoiceConfig.SV_SPEAKER_ID, enrollment))
    }

    private suspend fun warmAgent() {
        try {
            _downloadProgress.value = 0f
            llm.warmUp { p -> _downloadProgress.value = p.toFloat() }
            _downloadProgress.value = null
        } catch (t: Throwable) {
            Timber.w(t, "Agent warm-up failed")
            _downloadProgress.value = null
            _statusMessage.value = "Assistant model not ready: ${t.message}"
        }
    }

    private suspend fun resolveLanguage(): String {
        val pref = preferences.speechLanguage.first()
        val candidate = when {
            pref.startsWith("pt-BR") || pref.startsWith("pt_BR") -> "pt-BR"
            pref.startsWith("pt") -> "pt-PT"
            pref.isBlank() -> "en"
            else -> {
                val base = pref.substringBefore('-').lowercase()
                packs.languages.firstOrNull { it.equals(base, true) || it.equals(pref, true) } ?: "en"
            }
        }
        return if (candidate in packs.languages) candidate else "en"
    }

    private fun sttLocale(language: String): String = when (language) {
        "pt-BR" -> "pt-BR"
        "en" -> "en-US"
        else -> language
    }

    // ---- voice session -------------------------------------------------------------------------------

    private fun onWakeWord() {
        if (_isSending.value || _voiceSessionActive.value) return
        scope.launch {
            ensureReady()
            if (!ready) return@launch
            openMic()
        }
    }

    /** Mic button: start/stop a plain capture window (transcript → turn). */
    fun toggleMic() {
        if (_isSending.value) return
        scope.launch {
            if (_isListening.value) {
                closeMic()
            } else {
                ensureReady()
                if (ready) openMic()
            }
        }
    }

    private suspend fun openMic(preFetchMs: Int = 0) {
        Timber.i("DaVoice: open mic")
        wakeword.pauseDetection(false)
        _isWakeWordListening.value = false
        _isListening.value = true
        speech.unPauseSpeechRecognition(-1, preFetchMs)
        lastTranscript = ""
        _partialTranscript.value = ""
    }

    private suspend fun closeMic() {
        silenceJob?.cancel()
        sttEpoch++
        _isListening.value = false
        _partialTranscript.value = ""
        speech.pauseSpeechRecognition()
        maybeRearmWakeWord()
    }

    /** Collapsed-bubble tap toggles a continuous voice session. */
    fun onBubbleTap() {
        if (_voiceSessionActive.value) {
            _voiceSessionActive.value = false
            voiceSessionJob?.cancel()
            scope.launch {
                flushSpeech()
                speech.stopSpeaking()
                speech.cancel()
                closeMic()
            }
            return
        }
        if (_isSending.value || _isSpeaking.value || assistantActive) {
            turnJob?.cancel()
            turnJob = null
            scope.launch {
                flushSpeech()
                speech.stopSpeaking()
                speech.cancel()
                llm.cancel()
                closeMic()
            }
            assistantActive = false
            _isSending.value = false
            return
        }
        _voiceSessionActive.value = true
        scope.launch {
            ensureReady()
            if (!ready) { _voiceSessionActive.value = false; return@launch }
            voiceSessionJob = launch {
                while (_voiceSessionActive.value) {
                    openMic()
                    // The silence timer submits the turn; wait for turn + spoken reply.
                    while (_voiceSessionActive.value && (_isSending.value || _isSpeaking.value || assistantActive)) delay(100)
                    if (_voiceSessionActive.value) delay(200)
                }
            }
        }
    }

    // ---- STT events ---------------------------------------------------------------------------------

    private suspend fun collectSpeechEvents() {
        speech.events.collect { e ->
            when (e) {
                is SpeechController.Event.Partial -> onSpeechText(e.text)
                is SpeechController.Event.Final -> onSpeechText(e.text)
                is SpeechController.Event.Start -> {
                    if (_isSpeaking.value || speakingQueued > 0) {
                        Timber.i("DaVoice: barge-in, stopping TTS")
                        flushSpeech()
                        scope.launch { speech.stopSpeaking() }
                    }
                }
                is SpeechController.Event.Error -> Timber.i("DaVoice STT error ${e.code}: ${e.message}")
                else -> {}
            }
        }
    }

    private fun onSpeechText(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        lastTranscript = t
        _partialTranscript.value = t
        armSilenceTimer()
    }

    private fun armSilenceTimer() {
        silenceJob?.cancel()
        val epoch = ++sttEpoch
        silenceJob = scope.launch {
            delay(DavoiceConfig.SILENCE_TIMEOUT_MS)
            if (epoch != sttEpoch) return@launch
            val text = lastTranscript.trim()
            if (text.isNotEmpty() && !_isSending.value) {
                scope.launch {
                    closeMic()
                    sendTurn(text, speakReply = true)
                }
            }
        }
    }

    // ---- turns ---------------------------------------------------------------------------------------

    /**
     * One user message → agent turn. Returns a flow of [AgentEvent]s the UI
     * collects for rendering; TTS of the reply is handled internally when
     * [speakReply] or the TTS-auto setting applies.
     */
    fun sendMessage(text: String): Flow<AgentEvent> {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || _isSending.value) return kotlinx.coroutines.flow.emptyFlow()
        val speak = runBlocking {
            preferences.isTtsEnabled.first() && preferences.isTtsAuto.first()
        }
        return sendTurnFlow(trimmed, speakReply = speak)
    }

    /** Voice-path turn: always speaks the reply. */
    private fun sendTurn(text: String, speakReply: Boolean) {
        turnJob = scope.launch { sendTurnFlow(text, speakReply).collect { } }
    }

    private fun sendTurnFlow(text: String, speakReply: Boolean): Flow<AgentEvent> {
        _isSending.value = true
        assistantActive = true
        _errorMessage.value = null
        _errorRetryText.value = null
        _planProgress.value = null
        _inferenceSource.value = null
        val userMsg = ChatMessage(text = text, fromUser = true)
        val assistantMsg = ChatMessage(text = "", fromUser = false)
        _messages.value = _messages.value + userMsg + assistantMsg
        val msgId = assistantMsg.id

        val sentenceBuf = StringBuilder()
        fun flushSentences(final: Boolean) {
            if (!speakReply) return
            while (true) {
                val idx = sentenceBuf.indexOfFirst { it == '.' || it == '!' || it == '?' || it == '…' }
                if (idx < 0) break
                val next = sentenceBuf.getOrNull(idx + 1)
                if (next != null && next != ' ' && next != '\n') {
                    sentenceBuf.delete(0, idx + 1)
                    continue
                }
                val sentence = sentenceBuf.substring(0, idx + 1).trim()
                sentenceBuf.delete(0, idx + 1)
                if (sentence.isNotEmpty()) speechQueue.trySend(sentence)
            }
            if (final && sentenceBuf.isNotBlank()) {
                val rest = sentenceBuf.toString().trim()
                sentenceBuf.clear()
                speechQueue.trySend(rest)
            }
        }

        val channel = Channel<AgentEvent>(Channel.UNLIMITED)
        turnJob = scope.launch {
            var fullText = ""
            try {
                val result = llm.turn(
                    text,
                    onDelta = { delta ->
                        fullText += delta
                        flushSentences(final = false)
                        _messages.value = _messages.value.map {
                            if (it.id == msgId) it.copy(text = fullText) else it
                        }
                        channel.trySend(AgentEvent.Token(delta))
                    },
                    onEvent = { e ->
                        when (e.type) {
                            "toolCall", "tool_call" -> channel.trySend(
                                AgentEvent.ToolCall(str(e.json["name"]), emptyMap()),
                            )
                            "progress", "status" -> channel.trySend(
                                AgentEvent.ProgressUpdate(
                                    goal = str(e.json["goal"]).ifBlank { "Working" },
                                    currentStep = (e.json["step"] as? Number)?.toInt() ?: 0,
                                    totalSteps = (e.json["total"] as? Number)?.toInt() ?: 0,
                                ),
                            )
                            else -> {}
                        }
                    },
                )
                flushSentences(final = true)
                _inferenceSource.value = InferenceSource.CLOUD
                channel.trySend(
                    AgentEvent.ResponseComplete(result.text.ifBlank { fullText }, InferenceSource.CLOUD),
                )
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                Timber.w(t, "DaVoice turn failed")
                _messages.value = _messages.value.filterNot { it.id == msgId }
                channel.trySend(AgentEvent.Error(t.message ?: "Something went wrong", t))
                _errorRetryText.value = text
                _errorMessage.value = t.message ?: "Something went wrong"
            } finally {
                channel.close()
                _isSending.value = false
                assistantActive = false
                maybeRearmWakeWord()
            }
        }
        return channel.receiveAsFlow()
    }

    fun confirmAction(actionId: String) {
        confirmationWaiters[actionId]?.complete(true)
        _pendingConfirmations.value = _pendingConfirmations.value.filterNot { it.id == actionId }
    }

    fun rejectAction(actionId: String) {
        confirmationWaiters[actionId]?.complete(false)
        _pendingConfirmations.value = _pendingConfirmations.value.filterNot { it.id == actionId }
    }

    fun selectChoice(choiceId: String, optionId: String) = Unit
    fun dismissChoice(choiceId: String) = Unit

    /** Runs on the agent core's event thread; blocks it until the user decides (the core waits for the answer). */
    private fun onConfirmTool(request: Obj): Any? {
        val name = str(request["name"])
        val rawArgs = request["arguments"]
        val args = (rawArgs as? Map<*, *>)?.entries?.associate {
            it.key.toString() to (it.value?.toString() ?: "")
        } ?: emptyMap()
        val id = UUID.randomUUID().toString()
        val title = str(request["message"]).ifBlank { "Run \"$name\"?" }
        val detail = args.entries.joinToString("\n") { "${it.key}: ${it.value}" }
        val deferred = CompletableDeferred<Boolean>()
        confirmationWaiters[id] = deferred
        _pendingConfirmations.value = _pendingConfirmations.value +
            PendingAction(id = id, toolName = name, title = title, detail = detail,
                risk = RiskTier.IRREVERSIBLE, args = args)
        return try {
            runBlocking { withTimeout(CONFIRM_TIMEOUT_MS) { deferred.await() } }
                .let { mapOf("confirmed" to it) }
        } catch (t: TimeoutCancellationException) {
            mapOf("confirmed" to false)
        } finally {
            confirmationWaiters.remove(id)
            _pendingConfirmations.value = _pendingConfirmations.value.filterNot { it.id == id }
        }
    }

    // ---- misc -----------------------------------------------------------------------------------------

    fun speakMessage(text: String) {
        if (text.isNotBlank()) speechQueue.trySend(text)
    }

    fun cancelTurn() {
        turnJob?.cancel()
        turnJob = null
        scope.launch {
            flushSpeech()
            speech.stopSpeaking()
            llm.cancel()
            speech.cancel()
            _isSending.value = false
            assistantActive = false
            closeMic()
        }
    }

    fun dismissError() {
        _errorMessage.value = null
        _errorRetryText.value = null
    }

    fun startNewSession() {
        _messages.value = emptyList()
        _errorMessage.value = null
        _errorRetryText.value = null
        _planProgress.value = null
        scope.launch { speech.stopSpeaking() }
    }

    fun stopAll() {
        _voiceSessionActive.value = false
        voiceSessionJob?.cancel()
        cancelTurn()
        scope.launch {
            speech.destroyAll()
            wakeword.stop()
            llm.shutdown()
            ready = false
            wakewordCreated = false
            _isWakeWordListening.value = false
        }
    }

    private fun maybeRearmWakeWord() {
        if (_voiceSessionActive.value || _isSending.value || speakingQueued > 0) return
        scope.launch {
            if (ready && wakewordCreated && preferences.isWakeWordEnabled.first()) {
                wakeword.unPauseDetection()
                _isWakeWordListening.value = true
            }
        }
    }

    companion object {
        private const val CONFIRM_TIMEOUT_MS = 120_000L
    }
}
