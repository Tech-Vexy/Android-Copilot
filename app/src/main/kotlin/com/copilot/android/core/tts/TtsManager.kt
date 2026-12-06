package com.copilot.android.core.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.voice.BargeInDetector
import com.copilot.android.voice.VoiceInputManager
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages Android TTS for agent voice responses.
 *
 * All spoken text passes through [SpeechSanitizer] so markdown, emoji and
 * other symbols the model emits for readers are never read aloud.
 *
 * Usage:
 *  - [speak] — speak a text string; respects user TTS preference
 *  - [stop] — interrupt current speech
 *  - [isSpeaking] — query state
 */
@Singleton
class TtsManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferences: CopilotPreferences,
    private val voiceInputManager: VoiceInputManager,
    private val bargeInDetector: BargeInDetector,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var tts: TextToSpeech? = null
    private var isInitialised = false
    private val initialisation = CompletableDeferred<Boolean>()
    private val _isSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = _isSpeaking.asStateFlow()
    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()
    private var currentUtteranceId: String? = null
    private var currentOnFinished: (() -> Unit)? = null
    private var speechRequestGeneration = 0L

    /**
     * Cached TTS preferences so hot paths ([beginSpeechStream],
     * [speakIfAuto]) can gate synchronously — the flows are only collected
     * asynchronously and defaults match [CopilotPreferences].
     */
    @Volatile
    private var ttsEnabled = true

    @Volatile
    private var ttsAuto = true

    init {
        scope.launch {
            combine(preferences.isTtsEnabled, preferences.isTtsAuto) { enabled, auto ->
                enabled to auto
            }.collect { (enabled, auto) ->
                ttsEnabled = enabled
                ttsAuto = auto
            }
        }
        scope.launch {
            preferences.speechLanguage.collect { tag ->
                val locale = tag.takeIf { it.isNotBlank() }
                    ?.let { runCatching { Locale.forLanguageTag(it) }.getOrNull() }
                    ?.takeIf { it.language.isNotBlank() }
                    ?: Locale.getDefault()
                val result = tts?.setLanguage(locale)
                if (result == TextToSpeech.LANG_MISSING_DATA ||
                    result == TextToSpeech.LANG_NOT_SUPPORTED
                ) {
                    Timber.w("TTS language not supported: %s", locale.toLanguageTag())
                }
            }
        }
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val langResult = tts?.setLanguage(Locale.getDefault())
                isInitialised = langResult != TextToSpeech.LANG_MISSING_DATA &&
                    langResult != TextToSpeech.LANG_NOT_SUPPORTED
                if (isInitialised) {
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {
                            if (utteranceId == currentUtteranceId) {
                                _isSpeaking.value = true
                                _isBusy.value = true
                            }
                        }

                        override fun onDone(utteranceId: String?) {
                            finishUtterance(utteranceId)
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            finishUtterance(utteranceId)
                        }

                        override fun onError(utteranceId: String?, errorCode: Int) {
                            finishUtterance(utteranceId)
                        }
                    })
                    Timber.i("TTS initialised")
                } else {
                    Timber.w("TTS language not supported: %s", Locale.getDefault())
                }
                initialisation.complete(isInitialised)
            } else {
                Timber.e("TTS initialisation failed status=%d", status)
                initialisation.complete(false)
            }
        }
    }

    /**
     * Speaks [text] aloud (sanitized for speech). [onFinished] runs exactly
     * once when playback completes, is skipped, or fails to queue — callers
     * can use it to chain actions like starting the microphone.
     */
    fun speak(text: String, onFinished: (() -> Unit)? = null) {
        if (text.isBlank()) {
            onFinished?.invoke()
            return
        }
        val requestGeneration = beginSpeechRequest()
        queueSpeech(text, requestGeneration, onFinished)
    }

    private fun queueSpeech(text: String, requestGeneration: Long, onFinished: (() -> Unit)?) {
        scope.launch {
            try {
                if (requestGeneration != speechRequestGeneration) return@launch
                if (!preferences.isTtsEnabled.first()) {
                    // beginSpeechRequest already marked the manager busy —
                    // release it or isBusy stays true forever and the voice
                    // session / wake-word gates never reopen the mic.
                    _isSpeaking.value = false
                    _isBusy.value = false
                    onFinished?.invoke()
                    return@launch
                }
                speakWithPlatformTts(text, requestGeneration, onFinished)
            } catch (e: Exception) {
                Timber.w(e, "Could not queue TTS speech")
                if (requestGeneration == speechRequestGeneration) {
                    currentUtteranceId = null
                    currentOnFinished = null
                    _isSpeaking.value = false
                    _isBusy.value = false
                    onFinished?.invoke()
                }
            }
        }
    }

    private suspend fun speakWithPlatformTts(
        text: String,
        requestGeneration: Long,
        onFinished: (() -> Unit)? = null,
    ) {
        var queued = false
        var finishedNotified = false
        fun notifyFinished() {
            if (!finishedNotified) {
                finishedNotified = true
                onFinished?.invoke()
            }
        }
        try {
            // Some OEM TTS engines never invoke the init callback — don't
            // let isBusy wedge the voice pipeline waiting on it.
            val ready = withTimeoutOrNull(TTS_INIT_TIMEOUT_MS) {
                initialisation.await()
            } == true
            if (!ready || requestGeneration != speechRequestGeneration) {
                notifyFinished()
                return
            }
            val clean = SpeechSanitizer.sanitize(text)
            if (clean.isBlank()) {
                notifyFinished()
                return
            }
            val utteranceId = UUID.randomUUID().toString()
            val engine = tts ?: return
            currentUtteranceId = utteranceId
            currentOnFinished = onFinished
            queued = engine.speak(clean, TextToSpeech.QUEUE_FLUSH, null, utteranceId) != TextToSpeech.ERROR
            if (queued) startBargeIn(requestGeneration)
        } catch (e: Exception) {
            Timber.w(e, "Could not queue TTS speech")
        } finally {
            if (!queued) {
                notifyFinished()
                if (requestGeneration == speechRequestGeneration) {
                    currentUtteranceId = null
                    currentOnFinished = null
                    _isSpeaking.value = false
                    _isBusy.value = false
                }
            }
        }
    }

    /**
     * Begins a token-to-speech stream for an in-flight agent response. Deltas
     * are buffered and spoken in full when [endSpeechStream] is called.
     * No-ops when TTS is disabled — callers may invoke unconditionally.
     *
     * Stream state is set synchronously: [appendSpeechDelta] and
     * [endSpeechStream] run on the caller's thread and must observe
     * [streamActive] immediately, otherwise early deltas are dropped and a
     * fast [endSpeechStream] leaves an orphaned stream that pins isBusy and
     * keeps the barge-in AudioRecord hot forever.
     */
    fun beginSpeechStream() {
        if (streamActive) return
        val requestGeneration = beginSpeechRequest()
        if (!ttsEnabled || !ttsAuto) {
            _isSpeaking.value = false
            _isBusy.value = false
            return
        }
        streamBuffer.setLength(0)
        streamGeneration = requestGeneration
        streamActive = true
        _isSpeaking.value = true
        startBargeIn(requestGeneration)
    }

    /** Appends an LLM text delta to the active speech stream buffer. */
    fun appendSpeechDelta(delta: String) {
        if (!streamActive || delta.isEmpty()) return
        streamBuffer.append(delta)
    }

    /**
     * Ends the speech stream. [fullText] is the complete response — used as a
     * safety net if no deltas arrived.
     */
    fun endSpeechStream(fullText: String) {
        if (!streamActive) return
        streamActive = false
        val requestGeneration = streamGeneration
        val text = streamBuffer.toString().ifBlank { fullText }
        streamBuffer.setLength(0)
        if (text.isNotBlank() && requestGeneration == speechRequestGeneration) {
            scope.launch { speakWithPlatformTts(text, requestGeneration) }
        } else {
            finishUtterance(currentUtteranceId)
        }
    }

    fun speakIfAuto(text: String) {
        if (text.isBlank()) return
        val requestGeneration = beginSpeechRequest()
        if (!ttsAuto) {
            _isBusy.value = false
            return
        }
        queueSpeech(text, requestGeneration, null)
    }

    fun stop() {
        speechRequestGeneration++
        streamActive = false
        streamBuffer.setLength(0)
        currentUtteranceId = null
        currentOnFinished = null
        bargeInDetector.stop()
        runCatching { tts?.stop() }
        _isSpeaking.value = false
        _isBusy.value = false
    }

    fun destroy() {
        stop()
        tts?.shutdown()
        tts = null
    }

    private fun finishUtterance(utteranceId: String?) {
        if (utteranceId == currentUtteranceId) {
            val onFinished = currentOnFinished
            currentUtteranceId = null
            currentOnFinished = null
            bargeInDetector.stop()
            _isSpeaking.value = false
            _isBusy.value = false
            onFinished?.invoke()
        }
    }

    // Token-to-speech stream state: deltas are buffered until the full
    // response arrives, then spoken as a single utterance.
    private var streamActive = false
    private var streamGeneration = -1L
    private val streamBuffer = StringBuilder()

    /**
     * Arms the barge-in detector while [requestGeneration]'s speech plays.
     * On detected user speech, playback is aborted and the mic switches to
     * command capture.
     */
    private fun startBargeIn(requestGeneration: Long) {
        bargeInDetector.start {
            if (requestGeneration == speechRequestGeneration && _isSpeaking.value) {
                Timber.i("Barge-in: user interrupted TTS")
                stop()
                voiceInputManager.startListening()
            }
        }
    }

    private fun beginSpeechRequest(): Long {
        stop()
        _isBusy.value = true
        return speechRequestGeneration
    }

    private companion object {
        /** Upper bound on waiting for the platform TTS engine to initialise. */
        const val TTS_INIT_TIMEOUT_MS = 5_000L
    }
}
