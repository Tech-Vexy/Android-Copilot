@file:OptIn(com.google.firebase.ai.type.PublicPreviewAPI::class)

package com.copilot.android.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.copilot.android.agent.orchestrator.AgentRunner
import com.copilot.android.core.AgentEvent
import com.copilot.android.core.context.DeviceContextProvider
import com.copilot.android.data.prefs.CopilotPreferences
import com.google.firebase.Firebase
import com.google.firebase.ai.LiveGenerativeModel
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.AudioTranscriptionConfig
import com.google.firebase.ai.type.ContextWindowCompressionConfig
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.FunctionDeclaration
import com.google.firebase.ai.type.FunctionResponsePart
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.LiveSession
import com.google.firebase.ai.type.ResponseModality
import com.google.firebase.ai.type.Schema
import com.google.firebase.ai.type.SpeechConfig
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.Transcription
import com.google.firebase.ai.type.Voice
import com.google.firebase.ai.type.content
import com.google.firebase.ai.type.liveAudioConversationConfig
import com.google.firebase.ai.type.liveGenerationConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Realtime voice frontend backed by the Gemini Live API (Firebase AI Logic,
 * Agent Platform backend).
 *
 * The Live session owns the microphone and speaker: [LiveSession.startAudioConversation]
 * streams 16 kHz PCM input and plays 24 kHz PCM output itself, with server-side
 * VAD handling barge-in natively. Input/output audio transcription feeds the
 * overlay transcript.
 *
 * Device capability is delegated, not re-implemented: the session exposes a
 * single `runCopilotTask` function whose handler forwards the user's request
 * to [AgentRunner.sendMessage], so all existing safety gates (risk-tier
 * confirmations, disambiguation choices, workflow triggers, memory) keep
 * working unchanged. Agent events are re-emitted on [agentEvents] so the
 * overlay can render progress; voice confirmations ("yes"/"no") flow back
 * through the same delegation path.
 *
 * Lifecycle: created on wake-word detection or mic toggle, torn down on
 * [stopSession], server go-away, or when a typed message takes over.
 * Session resumption and Live-native tool calls are not wired yet — see
 * TODOs inline.
 */
@Singleton
class LiveVoiceManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val agentRunner: AgentRunner,
    private val preferences: CopilotPreferences,
    private val deviceContextProvider: DeviceContextProvider,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Dedicated scope for delegated tool calls so they never tie up the main scope. */
    private val toolCallScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val firebaseAI by lazy {
        Firebase.ai(backend = GenerativeBackend.agentPlatform())
    }

    private var liveModel: LiveGenerativeModel? = null
    private var session: LiveSession? = null
    private var modelSpeakingJob: kotlinx.coroutines.Job? = null

    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    /** True while the Live model is producing audio output (approximate — driven by output transcription deltas). */
    private val _isModelSpeaking = MutableStateFlow(false)
    val isModelSpeaking: StateFlow<Boolean> = _isModelSpeaking.asStateFlow()

    /** Latest input (user speech) transcription for the overlay. */
    private val _inputTranscript = MutableStateFlow("")
    val inputTranscript: StateFlow<String> = _inputTranscript.asStateFlow()

    /** Accumulated output (model speech) transcription for the current turn. */
    private val _outputTranscript = MutableStateFlow("")
    val outputTranscript: StateFlow<String> = _outputTranscript.asStateFlow()

    /** AgentRunner events produced while a delegated task runs, for overlay rendering. */
    private val _agentEvents = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 64)
    val agentEvents: SharedFlow<AgentEvent> = _agentEvents.asSharedFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    // -----------------------------------------------------------------------
    // Public API
    // -----------------------------------------------------------------------

    suspend fun isEnabled(): Boolean = preferences.isLiveVoiceEnabled.first()

    /**
     * Connects a Live session and starts the audio conversation.
     * No-ops when a session is already active or mic permission is missing.
     */
    suspend fun startSession() {
        if (_isActive.value || session != null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Timber.w("Live voice cannot start without microphone permission")
            _lastError.value = "Microphone permission is required for live voice."
            return
        }
        _lastError.value = null
        try {
            val model = buildModel()
            liveModel = model
            val connected = model.connect()
            session = connected
            connected.startAudioConversation(buildConversationConfig())
            _isActive.value = true
            Timber.i("Live voice session started")
        } catch (e: Exception) {
            Timber.e(e, "Live voice session failed to start")
            cleanupSession()
            _lastError.value = "Live voice unavailable: ${e.message}"
        }
    }

    /** Tears down the audio conversation and websocket session. */
    fun stopSession() {
        val current = session
        session = null
        liveModel = null
        _isActive.value = false
        _isModelSpeaking.value = false
        _inputTranscript.value = ""
        _outputTranscript.value = ""
        modelSpeakingJob?.cancel()
        modelSpeakingJob = null
        if (current != null) {
            scope.launch {
                runCatching { current.stopAudioConversation() }
                runCatching { current.close() }
            }
        }
        Timber.i("Live voice session stopped")
    }

    // -----------------------------------------------------------------------
    // Session construction
    // -----------------------------------------------------------------------

    private fun buildModel(): LiveGenerativeModel {
        return firebaseAI.liveModel(
            modelName = MODEL_NAME,
            generationConfig = liveGenerationConfig {
                responseModality = ResponseModality.AUDIO
                speechConfig = SpeechConfig(voice = Voice(DEFAULT_VOICE))
                inputAudioTranscription = AudioTranscriptionConfig()
                outputAudioTranscription = AudioTranscriptionConfig()
                // Compress well before the 128k-token session window fills —
                // audio input alone burns ~25 tokens/sec.
                contextWindowCompression = ContextWindowCompressionConfig(triggerTokens = 90_000)
            },
            tools = listOf(Tool.functionDeclarations(listOf(COPILOT_TASK_DECLARATION))),
            systemInstruction = content {
                text(buildSystemInstruction())
            },
        )
    }

    private fun buildConversationConfig() = liveAudioConversationConfig {
        functionCallHandler = ::handleFunctionCall
        transcriptHandler = { input, output -> onTranscription(input, output) }
        goAwayHandler = { goAway ->
            Timber.w("Live session go-away, timeLeft=%s", goAway.timeLeft)
            // The server closes the connection shortly; end locally so the
            // wake-word detector can re-arm. Session resumption is a TODO.
            scope.launch {
                kotlinx.coroutines.delay(GO_AWAY_SHUTDOWN_GRACE_MS)
                if (session != null) stopSession()
            }
        }
        enableInterruptions = true
    }

    private fun buildSystemInstruction(): String {
        val app = deviceContextProvider.snapshot.value.foregroundApp
        val appLine = app?.let {
            "The app currently in the foreground is ${it.appLabel ?: it.packageName}."
        } ?: "No foreground app information is available."
        return """
            You are Copilot, a voice assistant running on the user's Android phone.
            Rules:
            - Keep spoken replies short, natural and conversational. This is a voice interface, not a chat window.
            - For anything involving the device or its current state — apps, settings, calls, messages, notifications, media, screen content, workflows, memory, or questions about the phone — call the runCopilotTask function with the user's request as the "command" argument, then briefly tell the user what happened based on the result.
            - If runCopilotTask reports that confirmation is needed, tell the user to say "yes" to confirm or "no" to cancel — their spoken reply will be routed back to Copilot. They can also tap Confirm/Cancel on the system notification or the overlay.
            - If runCopilotTask reports that a choice is needed, read the options aloud and ask the user to say which one they want.
            - For general conversation or questions that need no device access, answer directly without calling tools.
            $appLine
        """.trimIndent()
    }

    // -----------------------------------------------------------------------
    // Handlers wired into the Live session
    // -----------------------------------------------------------------------

    private fun onTranscription(input: Transcription?, output: Transcription?) {
        input?.text?.takeIf { it.isNotBlank() }?.let { text ->
            // A new user utterance starts: clear the previous model transcript.
            _outputTranscript.value = ""
            _inputTranscript.value = text
        }
        output?.text?.takeIf { it.isNotBlank() }?.let { text ->
            _outputTranscript.value = _outputTranscript.value + text
            _isModelSpeaking.value = true
            modelSpeakingJob?.cancel()
            modelSpeakingJob = scope.launch {
                kotlinx.coroutines.delay(MODEL_SPEAKING_QUIET_MS)
                _isModelSpeaking.value = false
            }
        }
    }

    /**
     * Synchronous bridge required by [LiveAudioConversationConfig.setFunctionCallHandler].
     * The actual agent turn runs on [toolCallScope]; this blocks the session's
     * message-processing coroutine until it completes (bounded by
     * [TOOL_CALL_TIMEOUT_MS]). Audio playback continues on the SDK's own
     * audio thread, and the model produces no audio while awaiting the
     * function response anyway.
     */
    private fun handleFunctionCall(call: FunctionCallPart): FunctionResponsePart {
        if (call.name != TOOL_RUN_COPILOT_TASK) {
            return functionError(call, "Unknown function: ${call.name}")
        }
        val command = call.args["command"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (command.isEmpty()) {
            return functionError(call, "Missing required 'command' argument.")
        }
        val result = CompletableDeferred<FunctionResponsePart>()
        toolCallScope.launch {
            result.complete(runCopilotTask(call, command))
        }
        val response = runBlocking {
            withTimeoutOrNull(TOOL_CALL_TIMEOUT_MS) { result.await() }
        }
        if (response != null) return response
        Timber.w("Copilot task timed out after %d ms: %s", TOOL_CALL_TIMEOUT_MS, command)
        return FunctionResponsePart(
            name = call.name,
            response = buildJsonObject {
                put(
                    "result",
                    JsonPrimitive(
                        "The task is taking longer than expected. It may still be running — " +
                            "check the Copilot overlay for progress."
                    ),
                )
            },
            id = call.id,
        )
    }

    /**
     * Delegates a voice command to [AgentRunner] and returns its final text as
     * the function response. Agent events are forwarded to [agentEvents] so
     * the overlay shows live progress, pending confirmations and errors.
     */
    private suspend fun runCopilotTask(call: FunctionCallPart, command: String): FunctionResponsePart {
        var finalText = ""
        var awaitingConfirmation = false
        var awaitingChoice = false
        return try {
            agentRunner.sendMessage(command).collect { event ->
                _agentEvents.tryEmit(event)
                when (event) {
                    is AgentEvent.ResponseComplete ->
                        if (event.fullText.isNotBlank()) finalText = event.fullText
                    is AgentEvent.Error ->
                        if (finalText.isBlank()) finalText = event.userMessage
                    is AgentEvent.NeedsConfirmation -> awaitingConfirmation = true
                    is AgentEvent.NeedsChoice -> awaitingChoice = true
                    else -> {}
                }
            }
            FunctionResponsePart(
                name = call.name,
                response = buildJsonObject {
                    put("result", JsonPrimitive(finalText.ifBlank { "Done." }))
                    if (awaitingConfirmation) {
                        put("awaitingConfirmation", JsonPrimitive(true))
                    }
                    if (awaitingChoice) {
                        put("awaitingChoice", JsonPrimitive(true))
                    }
                },
                id = call.id,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Delegated copilot task failed")
            FunctionResponsePart(
                name = call.name,
                response = buildJsonObject {
                    put("error", JsonPrimitive("Task failed: ${e.message}"))
                },
                id = call.id,
            )
        }
    }

    private fun functionError(call: FunctionCallPart, message: String): FunctionResponsePart =
        FunctionResponsePart(
            name = call.name,
            response = buildJsonObject { put("error", JsonPrimitive(message)) },
            id = call.id,
        )

    private fun cleanupSession() {
        session = null
        liveModel = null
        _isActive.value = false
        _isModelSpeaking.value = false
    }

    private companion object {
        /**
         * Live-capable model on the Agent Platform backend. `gemini-4-hydrogen`
         * is REST-only; Live requires a native-audio model.
         */
        const val MODEL_NAME = "gemini-live-2.5-flash-native-audio"
        const val DEFAULT_VOICE = "Puck"
        const val TOOL_RUN_COPILOT_TASK = "runCopilotTask"

        /** Upper bound for a delegated agent turn before the model gets a timeout response. */
        const val TOOL_CALL_TIMEOUT_MS = 170_000L
        /** Delay after a go-away before closing locally, letting in-flight audio drain. */
        const val GO_AWAY_SHUTDOWN_GRACE_MS = 55_000L
        /** Quiet period after the last output-transcription delta before "speaking" clears. */
        const val MODEL_SPEAKING_QUIET_MS = 1_200L

        val COPILOT_TASK_DECLARATION = FunctionDeclaration(
            name = TOOL_RUN_COPILOT_TASK,
            description = "Run a task or answer a question using Copilot's full device-agent " +
                "capabilities (apps, settings, calls, messages, screen interaction, media, " +
                "notifications, workflows, memory). Use this for anything that requires " +
                "accessing or changing the phone. The command should be the user's request " +
                "phrased as a clear instruction.",
            parameters = mapOf(
                "command" to Schema.string(
                    "The user's request or command to execute, e.g. 'turn on wifi' or 'what's on my screen'"
                ),
            ),
            optionalParameters = emptyList(),
        )
    }
}
