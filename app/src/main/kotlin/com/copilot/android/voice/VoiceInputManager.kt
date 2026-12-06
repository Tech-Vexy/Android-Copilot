package com.copilot.android.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.service.CopilotVoiceService
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.audio.AudioSource
import com.google.mlkit.genai.speechrecognition.SpeechRecognition
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.SpeechRecognizerResponse
import com.google.mlkit.genai.speechrecognition.speechRecognizerOptions
import com.google.mlkit.genai.speechrecognition.speechRecognizerRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Wraps on-device speech recognition with a coroutine-friendly API.
 *
 * Primary engine: ML Kit GenAI Speech Recognition (Basic mode). When the
 * feature is unavailable or its model cannot be downloaded, falls back to the
 * platform [SpeechRecognizer].
 *
 * Usage:
 *  - [startListening] — activate STT; emits transcripts on [transcript]
 *  - [stopListening] — stop manually
 *  - [isListening] — observable state for UI
 *  - [partialTranscript] — live partial results so the UI can show "in-progress" text
 *
 * The platform [SpeechRecognizer] must run on the main thread; ML Kit sessions
 * run on [Dispatchers.Default]. Both paths are driven through
 * [CopilotVoiceService] so the microphone foreground-service requirement holds.
 */
@Singleton
class VoiceInputManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: CopilotPreferences,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** BCP-47 speech language override; "" means follow the system locale. */
    @Volatile
    private var speechLanguageTag = ""

    init {
        scope.launch {
            preferences.speechLanguage.collect { tag ->
                if (tag != speechLanguageTag) {
                    speechLanguageTag = tag
                    runCatching { mlKitClient?.close() }
                    mlKitClient = null
                }
            }
        }
    }

    private fun speechLocale(): Locale =
        speechLanguageTag.takeIf { it.isNotBlank() }
            ?.let { runCatching { Locale.forLanguageTag(it) }.getOrNull() }
            ?.takeIf { it.language.isNotBlank() }
            ?: Locale.getDefault()

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _isAssistantActive = MutableStateFlow(false)
    val isAssistantActive: StateFlow<Boolean> = _isAssistantActive.asStateFlow()

    private val _transcript = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val transcript: SharedFlow<String> = _transcript.asSharedFlow()

    /**
     * Emits in-progress partial recognition results.
     * The overlay UI can display these while the user is still speaking,
     * giving the feeling of instant feedback. Cleared when final result arrives.
     */
    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    // --- Platform SpeechRecognizer path -------------------------------------
    private var recognizer: SpeechRecognizer? = null

    // --- ML Kit path ---------------------------------------------------------
    private var mlKitClient: com.google.mlkit.genai.speechrecognition.SpeechRecognizer? = null
    private var recognitionJob: Job? = null
    private var endpointJob: Job? = null

    /** Session state touched by the ML Kit collector (single coroutine). */
    private class MlKitSession {
        var heardSpeech = false
        var lastVoiceActivityMs = 0L
        var sessionStartMs = 0L
        var latestPartial = ""
        var finalText = ""
        var finished = false
    }
    private var mlKitSession: MlKitSession? = null

    private var mlKitState = MlKitState.UNKNOWN
    private var startRequested = false

    private enum class MlKitState { UNKNOWN, PROBING, READY, UNAVAILABLE }

    fun startListening() {
        if (startRequested || startRequestedOrActive()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Timber.w("Speech recognition cannot start without microphone permission")
            return
        }
        startRequested = true
        _isListening.value = true
        _partialTranscript.value = ""
        if (!CopilotVoiceService.start(context)) {
            startRequested = false
            _isListening.value = false
        }
    }

    private fun startRequestedOrActive(): Boolean =
        recognizer != null || recognitionJob?.isActive == true || _isListening.value

    private fun engineActive(): Boolean =
        recognizer != null || recognitionJob?.isActive == true

    internal fun startListeningFromService() {
        if (engineActive()) return
        // Unit tests run with SDK_INT = 0 and must reach the platform path
        // synchronously; the ML Kit probe is suspend and runs on a coroutine.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || mlKitState == MlKitState.UNAVAILABLE) {
            startPlatformRecognition()
            return
        }
        scope.launch {
            if (probeMlKit()) {
                startMlKitRecognition()
            } else {
                startPlatformRecognition()
            }
        }
    }

    /**
     * Probes ML Kit availability (suspend — checkStatus is a suspend API).
     * When the model is [FeatureStatus.DOWNLOADABLE] the download runs in the
     * background and this session falls back to the platform recognizer;
     * once [DownloadStatus.DownloadCompleted] arrives, [mlKitState] flips to
     * READY and subsequent sessions use ML Kit automatically.
     */
    private suspend fun probeMlKit(): Boolean {
        when (mlKitState) {
            MlKitState.READY -> return true
            MlKitState.PROBING, MlKitState.UNAVAILABLE -> return false
            MlKitState.UNKNOWN -> {}
        }
        mlKitState = MlKitState.PROBING
        return try {
            when (mlKitClient().checkStatus()) {
                FeatureStatus.AVAILABLE -> {
                    mlKitState = MlKitState.READY
                    true
                }
                FeatureStatus.DOWNLOADABLE -> {
                    downloadMlKitModelInBackground()
                    mlKitState = MlKitState.UNAVAILABLE
                    false
                }
                else -> {
                    mlKitState = MlKitState.UNAVAILABLE
                    false
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "ML Kit speech recognition check failed")
            mlKitState = MlKitState.UNAVAILABLE
            false
        }
    }

    private fun downloadMlKitModelInBackground() {
        val client = mlKitClient ?: return
        scope.launch(Dispatchers.IO) {
            try {
                var completed = false
                client.download().collect { status ->
                    when (status) {
                        is DownloadStatus.DownloadCompleted -> completed = true
                        is DownloadStatus.DownloadStarted -> {}
                        is DownloadStatus.DownloadProgress -> {}
                        is DownloadStatus.DownloadFailed ->
                            Timber.w("ML Kit STT model download failed: %s", status.e)
                        else -> {}
                    }
                }
                mlKitState = if (completed) {
                    Timber.i("ML Kit STT model ready — next session will use ML Kit")
                    MlKitState.READY
                } else {
                    MlKitState.UNAVAILABLE
                }
            } catch (e: Exception) {
                Timber.w(e, "ML Kit STT model download error")
                mlKitState = MlKitState.UNAVAILABLE
            }
        }
    }

    private fun mlKitClient(): com.google.mlkit.genai.speechrecognition.SpeechRecognizer {
        return mlKitClient ?: SpeechRecognition.getClient(
            speechRecognizerOptions {
                locale = speechLocale()
                preferredMode = SpeechRecognizerOptions.Mode.MODE_BASIC
            },
        ).also { mlKitClient = it }
    }

    // -----------------------------------------------------------------------
    // ML Kit recognition session
    // -----------------------------------------------------------------------

    private fun startMlKitRecognition() {
        val client = mlKitClient ?: run {
            startPlatformRecognition()
            return
        }
        val session = MlKitSession()
        mlKitSession = session
        session.sessionStartMs = SystemClock.elapsedRealtime()
        _isListening.value = true
        _partialTranscript.value = ""

        val request = speechRecognizerRequest {
            audioSource = AudioSource.fromMic()
        }

        recognitionJob = scope.launch(Dispatchers.Default) {
            try {
                client.startRecognition(request).collect { response ->
                    if (mlKitSession !== session) return@collect
                    when (response) {
                        is SpeechRecognizerResponse.PartialTextResponse -> {
                            session.latestPartial = response.text
                            _partialTranscript.value = response.text
                            noteVoiceActivity(session)
                        }
                        is SpeechRecognizerResponse.FinalTextResponse -> {
                            if (response.text.isNotBlank()) {
                                // Finals may be cumulative or per-segment; handle both.
                                val prev = session.finalText
                                session.finalText = when {
                                    prev.isEmpty() -> response.text
                                    response.text.startsWith(prev) -> response.text
                                    else -> "$prev ${response.text}"
                                }
                                _isAssistantActive.value = true
                            }
                            noteVoiceActivity(session)
                        }
                        is SpeechRecognizerResponse.CompletedResponse -> {
                            finishMlKitSession(session, emitTranscript = true)
                        }
                        is SpeechRecognizerResponse.ErrorResponse -> {
                            Timber.w("ML Kit STT error: %s", response.e)
                            finishMlKitSession(session, emitTranscript = false)
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "ML Kit speech recognition failed")
            } finally {
                finishMlKitSession(session, emitTranscript = false)
            }
        }

        startEndpointWatchdog(client, session)
    }

    private fun noteVoiceActivity(session: MlKitSession) {
        session.heardSpeech = true
        session.lastVoiceActivityMs = SystemClock.elapsedRealtime()
    }

    /**
     * ML Kit mic streaming has no end-of-speech signal, so a watchdog ends the
     * session after [SILENCE_ENDPOINT_MS] without new partial/final text once
     * speech was heard, or at [MAX_SESSION_MS] regardless.
     */
    private fun startEndpointWatchdog(
        client: com.google.mlkit.genai.speechrecognition.SpeechRecognizer,
        session: MlKitSession,
    ) {
        endpointJob = scope.launch {
            while (isActive) {
                delay(ENDPOINT_TICK_MS)
                if (mlKitSession !== session) break
                val now = SystemClock.elapsedRealtime()
                val silentTooLong = session.heardSpeech &&
                    now - session.lastVoiceActivityMs >= SILENCE_ENDPOINT_MS
                val timedOut = now - session.sessionStartMs >= MAX_SESSION_MS
                if (silentTooLong || timedOut) {
                    Timber.d("ML Kit STT endpoint: silent=%s timeout=%s", silentTooLong, timedOut)
                    runCatching { client.stopRecognition() }
                    break
                }
            }
        }
    }

    private fun finishMlKitSession(session: MlKitSession, emitTranscript: Boolean) {
        if (session.finished) return
        session.finished = true
        if (mlKitSession === session) mlKitSession = null
        recognitionJob = null
        endpointJob?.cancel()
        endpointJob = null

        val text = session.finalText.ifBlank { session.latestPartial }
        if (emitTranscript && text.isNotBlank()) {
            _isAssistantActive.value = true
            _transcript.tryEmit(text)
        }
        _isListening.value = false
        _partialTranscript.value = ""
        startRequested = false
        CopilotVoiceService.stop(context)
    }

    // -----------------------------------------------------------------------
    // Platform SpeechRecognizer fallback
    // -----------------------------------------------------------------------

    private fun startPlatformRecognition() {
        if (recognizer != null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED || !SpeechRecognizer.isRecognitionAvailable(context)
        ) {
            finishCapture()
            return
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _isListening.value = true
                    _partialTranscript.value = ""
                    Timber.d("STT ready")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    // Stop collecting audio now, but keep the listening state
                    // active until final results arrive so wake-word capture
                    // cannot restart over the command recognizer.
                    recognizer?.stopListening()
                }
                override fun onError(error: Int) {
                    _isListening.value = false
                    _partialTranscript.value = ""
                    Timber.w("STT error code: %d", error)
                    finishCapture()
                }
                override fun onResults(results: Bundle?) {
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val best = matches?.firstOrNull()
                    if (best != null) _isAssistantActive.value = true
                    finishCapture()
                    if (best != null) {
                        Timber.d("STT result: %s", "[TRANSCRIPT]")
                        _transcript.tryEmit(best)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    // Surface partial results so the UI can show live "listening…" text.
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?: return
                    _partialTranscript.value = partial
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, speechLocale().toLanguageTag())
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            Timber.w(e, "Speech recognition failed to start")
            finishCapture()
        }
    }

    fun stopListening() {
        if (startRequested || startRequestedOrActive()) {
            stopListeningFromService()
            CopilotVoiceService.stop(context)
        }
    }

    internal fun stopListeningFromService() {
        startRequested = false
        recognitionJob?.cancel()
        recognitionJob = null
        endpointJob?.cancel()
        endpointJob = null
        mlKitSession?.finished = true
        mlKitSession = null
        val client = mlKitClient
        if (client != null) {
            scope.launch { runCatching { client.stopRecognition() } }
        }
        recognizer?.destroy()
        recognizer = null
        _isListening.value = false
        _partialTranscript.value = ""
    }

    fun destroy() {
        stopListeningFromService()
        mlKitClient?.close()
        mlKitClient = null
        _isAssistantActive.value = false
    }

    fun setAssistantActive(active: Boolean) {
        _isAssistantActive.value = active
    }

    private fun finishCapture() {
        _isListening.value = false
        _partialTranscript.value = ""
        recognizer?.destroy()
        recognizer = null
        startRequested = false
        CopilotVoiceService.stop(context)
    }

    private companion object {
        /** Quiet period after the last transcript update that ends an ML Kit session. */
        const val SILENCE_ENDPOINT_MS = 1_800L
        /** How often the endpoint watchdog evaluates session state. */
        const val ENDPOINT_TICK_MS = 250L
        /** Hard cap so a noisy room cannot hold the mic forever. */
        const val MAX_SESSION_MS = 30_000L
    }
}
