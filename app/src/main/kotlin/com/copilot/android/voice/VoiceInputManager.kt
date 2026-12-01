package com.copilot.android.voice

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Wraps Android's [SpeechRecognizer] with a coroutine-friendly API.
 *
 * Usage:
 *  - [startListening] — activate STT; emits transcripts on [transcript]
 *  - [stopListening] — stop manually
 *  - [isListening] — observable state for UI
 *  - [partialTranscript] — live partial results so the UI can show "in-progress" text
 *
 * The [SpeechRecognizer] must run on the main thread; this class is called from
 * [WakeWordDetector] which dispatches to Main before invoking [startListening].
 */
@Singleton
class VoiceInputManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    private val _transcript = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val transcript: SharedFlow<String> = _transcript.asSharedFlow()

    /**
     * Emits in-progress partial recognition results.
     * The overlay UI can display these while the user is still speaking,
     * giving the feeling of instant feedback. Cleared when final result arrives.
     */
    private val _partialTranscript = MutableStateFlow("")
    val partialTranscript: StateFlow<String> = _partialTranscript.asStateFlow()

    private var recognizer: SpeechRecognizer? = null

    fun startListening() {
        if (_isListening.value) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            Timber.w("SpeechRecognizer not available on this device")
            return
        }

        recognizer?.destroy()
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
                    _isListening.value = false
                }
                override fun onError(error: Int) {
                    _isListening.value = false
                    _partialTranscript.value = ""
                    Timber.w("STT error code: %d", error)
                }
                override fun onResults(results: Bundle?) {
                    _isListening.value = false
                    _partialTranscript.value = ""
                    val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    val best = matches?.firstOrNull() ?: return
                    Timber.d("STT result: %s", "[TRANSCRIPT]")
                    _transcript.tryEmit(best)
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    // Fix #6: surface partial results so the UI can show live "listening…" text.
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
            // Enable partial results for real-time transcription feedback.
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        }

        recognizer?.startListening(intent)
    }

    fun stopListening() {
        recognizer?.stopListening()
        _isListening.value = false
        _partialTranscript.value = ""
    }

    fun destroy() {
        recognizer?.destroy()
        recognizer = null
    }
}
