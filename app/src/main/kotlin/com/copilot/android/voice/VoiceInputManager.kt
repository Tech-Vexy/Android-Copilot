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
import com.copilot.android.service.CopilotVoiceService
import com.google.mlkit.common.FeatureStatus
import com.google.mlkit.genai.speechrecognition.AudioSource
import com.google.mlkit.genai.speechrecognition.DownloadStatus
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
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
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
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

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

    private var mlKitChecked = false
    private var mlKitUsable = false
    private var startRequested = false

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

    /**
     * Picks the STT engine. The ML Kit probe is synchronous and cached: when the
     * model still needs downloading we kick the download off in the background
     * and use the platform recognizer for this session — subsequent sessions
     * pick ML Kit up automatically once [DownloadStatus.DownloadCompleted].
     */
    private fun mlKitPreferred(): Boolean {
        if (mlKitChecked) return mlKitUsable
        mlKitChecked = true
        mlKitUsable = checkMlKitAvailable()
        if (!mlKitUsable) Timber.i("ML Kit speech recognition unavailable — using platform STT")
        return mlKitUsable
    }

    private fun checkMlKitAvailable(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            val client = mlKitClient()
            when (client.checkStatus()) {
                FeatureStatus.AVAILABLE -> true
                FeatureStatus.DOWNLOADABLE -> {
                    downloadMlKitModelInBackground(client)
                    false
                }
                else -> false
            }
        } catch (e: Exception) {
            Timber.w(e, "ML Kit speech recognition check failed")
            false
        }
    }

    private fun downloadMlKitModelInBackground(
        client: com.google.mlkit.genai.speechrecognition.SpeechRecognizer,
    ) {
        scope.launch(Dispatchers.IO) {
            try {
                var completed = false
                client.download().collect { status ->
                    when (status) {
                        is DownloadStatus.DownloadCompleted -> completed = true
                        is DownloadStatus.DownloadFailed ->
                            Timber.w("ML Kit STT model download failed")
                        is DownloadStatus.DownloadProgress -> {}
                    }
                }
                if (completed) {
                    mlKitUsable = true
                    Timber.i("ML Kit STT model ready — next session will use ML Kit")
                } else {
                    mlKitChecked = false // allow re-check on the next session
                }
            } catch (e: Exception) {
                Timber.w(e, "ML Kit STT model download error")
                mlKitChecked = false
            }
        }
    }

    private fun mlKitClient(): com.google.mlkit.genai.speechrecognition.SpeechRecognizer {
        return mlKitClient ?: SpeechRecognition.getClient(
            speechRecognizerOptions {
                locale = Locale.getDefault()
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
                        is SpeechRecognizerResponse.AudioLevelResponse -> {
                            onAudioLevel(session, response.audioLevel)
                        }
                        is SpeechRecognizerResponse.CompletedResponse -> {
                            finishMlKitSession(session, emitTranscript = true)
                        }
                        is SpeechRecognizerResponse.ErrorResponse -> {
                            Timber.w("ML Kit STT error: %s", response)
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
    }

    private fun noteVoiceActivity(session: MlKitSession) {
        session.heardSpeech = true
        session.lastVoiceActivityMs = SystemClock.elapsedRealtime()
    }

    /**
     * ML Kit mic streaming has no built-in end-of-speech detection, so we
     * endpoint on the reported audio level: once speech has been heard, a
     * sustained quiet period (or the max session length) stops recognition.
     */
    private fun onAudioLevel(session: MlKitSession, level: Int) {
        val now = SystemClock.elapsedRealtime()
        if (level >= SPEECH_LEVEL_THRESHOLD) {
            noteVoiceActivity(session)
            return
        }
        if (!session.heardSpeech) return
        val quietFor = now - session.lastVoiceActivityMs
        if (quietFor >= SILENCE_ENDPOINT_MS ||
            now - session.sessionStartMs >= MAX_SESSION_MS
        ) {
            mlKitClient?.stopRecognition()
        }
    }

    private fun finishMlKitSession(session: MlKitSession, emitTranscript: Boolean) {
        if (session.finished) return
        session.finished = true
        if (mlKitSession === session) mlKitSession = null
        recognitionJob = null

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

    internal fun startListeningFromService() {
        if (engineActive()) return
        if (mlKitPreferred()) {
            startMlKitRecognition()
        } else {
            startPlatformRecognition()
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
        mlKitSession?.finished = true
        mlKitSession = null
        runCatching { mlKitClient?.stopRecognition() }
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
        /** AudioLevelResponse is normalized 0–100; below this counts as silence. */
        const val SPEECH_LEVEL_THRESHOLD = 15
        /** Quiet time after speech that ends the ML Kit session. */
        const val SILENCE_ENDPOINT_MS = 1_500L
        /** Hard cap so a noisy room cannot hold the mic forever. */
        const val MAX_SESSION_MS = 30_000L
    }
}
