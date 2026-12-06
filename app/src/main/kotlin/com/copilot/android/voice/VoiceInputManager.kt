package com.copilot.android.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.service.CopilotVoiceService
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
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Wraps the platform [SpeechRecognizer] with a coroutine-friendly API.
 *
 * Usage:
 *  - [startListening] — activate STT; emits transcripts on [transcript]
 *  - [stopListening] — stop manually
 *  - [isListening] — observable state for UI
 *  - [partialTranscript] — live partial results so the UI can show "in-progress" text
 *
 * The platform [SpeechRecognizer] must run on the main thread and is driven
 * through [CopilotVoiceService] so the microphone foreground-service
 * requirement holds.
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
                speechLanguageTag = tag
            }
        }
    }

    private fun speechLocale(): Locale =
        speechLanguageTag.takeIf { it.isNotBlank() }
            ?.let { runCatching { Locale.forLanguageTag(it) }.getOrNull() }
            ?.takeIf { it.language.isNotBlank() }
            ?: Locale.getDefault()

    /** Outcome of a single STT capture window for BiDi turn coordination. */
    sealed interface CaptureEvent {
        /** Id of the capture window that produced this event (see [captureId]). */
        val captureId: Long
        data class Transcript(val text: String, override val captureId: Long) : CaptureEvent
        data class Error(
            val errorCode: Int,
            val isSilenceTimeout: Boolean,
            override val captureId: Long,
        ) : CaptureEvent
        data class Cancelled(override val captureId: Long) : CaptureEvent
    }

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _isSpeechDetected = MutableStateFlow(false)
    val isSpeechDetected: StateFlow<Boolean> = _isSpeechDetected.asStateFlow()

    private val _isAssistantActive = MutableStateFlow(false)
    val isAssistantActive: StateFlow<Boolean> = _isAssistantActive.asStateFlow()

    private val _isSessionActive = MutableStateFlow(false)
    val isSessionActive: StateFlow<Boolean> = _isSessionActive.asStateFlow()

    private val _transcript = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val transcript: SharedFlow<String> = _transcript.asSharedFlow()

    private val _captureEvents = MutableSharedFlow<CaptureEvent>(extraBufferCapacity = 8)
    val captureEvents: SharedFlow<CaptureEvent> = _captureEvents.asSharedFlow()

    private var captureSeq = 0L

    /**
     * Id of the most recently requested capture window. Terminal
     * [CaptureEvent]s carry it so consumers can ignore results left over
     * from captures that ran outside their session (wake word, manual mic,
     * system recognition) — the shared flow has no replay isolation.
     */
    @Volatile
    var captureId: Long = 0L
        private set

    /**
     * Emits in-progress partial recognition results.
     * The overlay UI can display these while the user is still speaking,
     * giving the feeling of instant feedback. Cleared when final result arrives.
     */
    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    @Volatile
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var startRequested = false

    private var decodeTimeoutJob: Job? = null

    fun startListening() {
        if (startRequested || engineActive()) return
        captureId = ++captureSeq
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Timber.w("Speech recognition cannot start without microphone permission")
            _captureEvents.tryEmit(
                CaptureEvent.Error(
                    errorCode = SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS,
                    isSilenceTimeout = false,
                    captureId = captureId,
                )
            )
            return
        }
        startRequested = true
        _isListening.value = true
        _isSpeechDetected.value = false
        _partialTranscript.value = ""
        if (!CopilotVoiceService.start(context)) {
            startRequested = false
            _isListening.value = false
            _captureEvents.tryEmit(
                CaptureEvent.Error(
                    errorCode = SpeechRecognizer.ERROR_CLIENT,
                    isSilenceTimeout = false,
                    captureId = captureId,
                )
            )
        }
    }

    private fun engineActive(): Boolean = recognizer != null

    internal fun startListeningFromService() {
        if (engineActive()) return
        startPlatformRecognition()
    }

    // -----------------------------------------------------------------------
    // Platform SpeechRecognizer
    // -----------------------------------------------------------------------

    private fun startPlatformRecognition() {
        if (recognizer != null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED || !SpeechRecognizer.isRecognitionAvailable(context)
        ) {
            val code = if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
            } else {
                SpeechRecognizer.ERROR_CLIENT
            }
            finishCapture()
            _captureEvents.tryEmit(
                CaptureEvent.Error(errorCode = code, isSilenceTimeout = false, captureId = captureId)
            )
            return
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    _isListening.value = true
                    _isSpeechDetected.value = false
                    _partialTranscript.value = ""
                    Timber.d("STT ready")
                }
                override fun onBeginningOfSpeech() {
                    _isSpeechDetected.value = true
                }
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    // Stop collecting audio immediately on VAD end-of-speech, but
                    // keep listening state active until final results arrive so
                    // wake-word capture cannot restart over the command recognizer.
                    _isSpeechDetected.value = false
                    recognizer?.stopListening()
                    armDecodeTimeout()
                }
                override fun onError(error: Int) {
                    _isSpeechDetected.value = false
                    Timber.w("STT error code: %d", error)
                    finishCapture()
                    val isSilence = error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    _captureEvents.tryEmit(
                        CaptureEvent.Error(errorCode = error, isSilenceTimeout = isSilence, captureId = captureId)
                    )
                }
                override fun onResults(results: Bundle?) {
                    _isSpeechDetected.value = false
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val best = matches?.firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
                    if (best != null) _isAssistantActive.value = true
                    finishCapture()
                    if (best != null) {
                        Timber.d("STT result: %s", "[TRANSCRIPT]")
                        _transcript.tryEmit(best)
                        _captureEvents.tryEmit(CaptureEvent.Transcript(best, captureId))
                    } else {
                        _captureEvents.tryEmit(
                            CaptureEvent.Error(
                                errorCode = SpeechRecognizer.ERROR_NO_MATCH,
                                isSilenceTimeout = true,
                                captureId = captureId,
                            )
                        )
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
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS,
                VAD_COMPLETE_SILENCE_MS,
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS,
                VAD_POSSIBLY_COMPLETE_SILENCE_MS,
            )
            putExtra(
                RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS,
                VAD_MINIMUM_SPEECH_MS,
            )
        }

        try {
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            Timber.w(e, "Speech recognition failed to start")
            finishCapture()
            _captureEvents.tryEmit(
                CaptureEvent.Error(
                    errorCode = SpeechRecognizer.ERROR_CLIENT,
                    isSilenceTimeout = false,
                    captureId = captureId,
                )
            )
        }
    }

    /**
     * Guards against OEM recognizers that fire [RecognitionListener.onEndOfSpeech]
     * but hang without delivering `onResults` or `onError`.
     */
    private fun armDecodeTimeout() {
        decodeTimeoutJob?.cancel()
        decodeTimeoutJob = scope.launch {
            delay(DECODE_TIMEOUT_MS)
            if (engineActive()) {
                Timber.w("STT decode timed out after end-of-speech — releasing recognizer")
                val partial = _partialTranscript.value.trim().takeIf { it.isNotEmpty() }
                if (partial != null) _isAssistantActive.value = true
                finishCapture()
                if (partial != null) {
                    _transcript.tryEmit(partial)
                    _captureEvents.tryEmit(CaptureEvent.Transcript(partial, captureId))
                } else {
                    _captureEvents.tryEmit(
                        CaptureEvent.Error(
                            errorCode = SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                            isSilenceTimeout = true,
                            captureId = captureId,
                        )
                    )
                }
            }
        }
    }

    fun stopListening() {
        if (startRequested || engineActive()) {
            stopListeningFromService()
            CopilotVoiceService.stop(context)
            _captureEvents.tryEmit(CaptureEvent.Cancelled(captureId))
        }
    }

    /**
     * Submits already-recognized text as a user transcript — used when the
     * wake-word listener hears "Hey Copilot <command>" in a single utterance
     * and the command tail can be sent without a second capture window.
     */
    fun submitRecognizedText(text: String) {
        if (text.isNotBlank()) {
            Timber.d("Submitting recognized text as transcript")
            // Mirror onResults: mark the assistant busy before the transcript
            // reaches sendMessage so the wake-word detector can't restart the
            // recognizer in the gap.
            _isAssistantActive.value = true
            _transcript.tryEmit(text)
            _captureEvents.tryEmit(CaptureEvent.Transcript(text, captureId))
        }
    }

    internal fun stopListeningFromService() {
        decodeTimeoutJob?.cancel()
        decodeTimeoutJob = null
        startRequested = false
        recognizer?.destroy()
        recognizer = null
        _isListening.value = false
        _isSpeechDetected.value = false
        _partialTranscript.value = ""
    }

    fun destroy() {
        stopListeningFromService()
        _isAssistantActive.value = false
        _isSessionActive.value = false
    }

    fun setAssistantActive(active: Boolean) {
        _isAssistantActive.value = active
    }

    fun setSessionActive(active: Boolean) {
        _isSessionActive.value = active
    }

    private fun finishCapture() {
        decodeTimeoutJob?.cancel()
        decodeTimeoutJob = null
        _isListening.value = false
        _isSpeechDetected.value = false
        _partialTranscript.value = ""
        recognizer?.destroy()
        recognizer = null
        startRequested = false
        // Keep the voice foreground service warm for the duration of a voice
        // session so each new VAD window doesn't pay a full FGS restart (and
        // can't be denied by background-start restrictions mid-session).
        // One-shot captures still release it.
        if (!_isSessionActive.value) {
            CopilotVoiceService.stop(context)
        }
    }

    private companion object {
        const val VAD_COMPLETE_SILENCE_MS = 1500L
        const val VAD_POSSIBLY_COMPLETE_SILENCE_MS = 1200L
        const val VAD_MINIMUM_SPEECH_MS = 400L
        const val DECODE_TIMEOUT_MS = 6000L
    }
}
