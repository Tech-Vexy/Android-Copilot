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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages Android TTS for agent voice responses.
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
    private val phononTts: PhononTtsEngine,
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
    private var speechRequestGeneration = 0L
    private var phononChecked = false
    private var phononUsable = false

    // Token-to-speech stream state: deltas are buffered so the platform-TTS
    // fallback can still speak the full text if Phonon isn't available.
    private var streamActive = false
    private var streamUsesPhonon = false
    private var streamGeneration = -1L
    private val streamBuffer = StringBuilder()

    /** Word-level timestamps from the Phonon engine (empty on platform TTS). */
    val spokenWords = phononTts.spokenWords

    init {
        scope.launch {
            preferences.ttsVoiceId.collect { id ->
                if (id.isNotBlank()) phononTts.voiceId = id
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

    fun speak(text: String) {
        if (text.isBlank()) return
        val requestGeneration = beginSpeechRequest()
        queueSpeech(text, requestGeneration)
    }

    private fun queueSpeech(text: String, requestGeneration: Long) {
        scope.launch {
            try {
                if (!preferences.isTtsEnabled.first() || requestGeneration != speechRequestGeneration) {
                    return@launch
                }
                if (ensurePhonon()) {
                    speakWithPhonon(text, requestGeneration)
                } else {
                    speakWithPlatformTts(text, requestGeneration)
                }
            } catch (e: Exception) {
                Timber.w(e, "Could not queue TTS speech")
                if (requestGeneration == speechRequestGeneration) {
                    currentUtteranceId = null
                    _isSpeaking.value = false
                    _isBusy.value = false
                }
            }
        }
    }

    /** Lazily probes the Phonon engine once; falls back permanently on failure. */
    private suspend fun ensurePhonon(): Boolean {
        if (phononChecked) return phononUsable
        phononUsable = phononTts.ensureReady()
        phononChecked = true
        if (!phononUsable) Timber.i("Phonon TTS unavailable — using platform TTS")
        return phononUsable
    }

    private fun speakWithPhonon(text: String, requestGeneration: Long) {
        if (requestGeneration != speechRequestGeneration) return
        currentUtteranceId = PHONON_UTTERANCE_ID
        _isSpeaking.value = true
        startBargeIn(requestGeneration)
        phononTts.speak(text) {
            scope.launch {
                if (requestGeneration == speechRequestGeneration) {
                    finishUtterance(PHONON_UTTERANCE_ID)
                }
            }
        }
    }

    private suspend fun speakWithPlatformTts(text: String, requestGeneration: Long) {
        var queued = false
        try {
            if (!initialisation.await() || requestGeneration != speechRequestGeneration) return
            val utteranceId = UUID.randomUUID().toString()
            val engine = tts ?: return
            currentUtteranceId = utteranceId
            queued = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId) != TextToSpeech.ERROR
            if (queued) startBargeIn(requestGeneration)
        } catch (e: Exception) {
            Timber.w(e, "Could not queue TTS speech")
        } finally {
            if (!queued && requestGeneration == speechRequestGeneration) {
                currentUtteranceId = null
                _isSpeaking.value = false
                _isBusy.value = false
            }
        }
    }

    /**
     * Begins a token-to-speech stream for an in-flight agent response. Deltas
     * are pushed to Phonon as they arrive via [appendSpeechDelta]; call
     * [endSpeechStream] when the response completes. No-ops when TTS is
     * disabled — callers may invoke unconditionally.
     */
    fun beginSpeechStream() {
        if (streamActive) return
        val requestGeneration = beginSpeechRequest()
        scope.launch {
            try {
                if (!preferences.isTtsEnabled.first() ||
                    !preferences.isTtsAuto.first() ||
                    requestGeneration != speechRequestGeneration
                ) {
                    _isBusy.value = false
                    return@launch
                }
                streamBuffer.setLength(0)
                streamGeneration = requestGeneration
                streamActive = true
                if (ensurePhonon() && phononTts.beginStream {
                        scope.launch {
                            if (requestGeneration == speechRequestGeneration) {
                                streamActive = false
                                finishUtterance(PHONON_UTTERANCE_ID)
                            }
                        }
                    }
                ) {
                    streamUsesPhonon = true
                    currentUtteranceId = PHONON_UTTERANCE_ID
                    _isSpeaking.value = true
                    startBargeIn(requestGeneration)
                } else {
                    // Buffered fallback: speak once at endSpeechStream.
                    streamUsesPhonon = false
                    currentUtteranceId = PHONON_UTTERANCE_ID
                    _isSpeaking.value = true
                    startBargeIn(requestGeneration)
                }
            } catch (e: Exception) {
                Timber.w(e, "Speech stream start failed")
                streamActive = false
                if (requestGeneration == speechRequestGeneration) {
                    _isSpeaking.value = false
                    _isBusy.value = false
                }
            }
        }
    }

    /** Appends an LLM text delta to the active speech stream. */
    fun appendSpeechDelta(delta: String) {
        if (!streamActive || delta.isEmpty()) return
        streamBuffer.append(delta)
        if (streamUsesPhonon) phononTts.appendStreamText(delta)
    }

    /**
     * Ends the speech stream. [fullText] is the complete response — used for
     * the platform-TTS fallback and as a safety net if no deltas arrived.
     */
    fun endSpeechStream(fullText: String) {
        if (!streamActive) return
        streamActive = false
        val requestGeneration = streamGeneration
        val usesPhonon = streamUsesPhonon
        streamUsesPhonon = false
        val bufferedText = streamBuffer.toString()
        streamBuffer.setLength(0)
        if (usesPhonon) {
            phononTts.finishStream()
            // Playback completion arrives via the onFinished callback wired
            // in beginSpeechStream.
        } else {
            val text = bufferedText.ifBlank { fullText }
            if (text.isNotBlank() && requestGeneration == speechRequestGeneration) {
                scope.launch { speakWithPlatformTts(text, requestGeneration) }
            } else {
                finishUtterance(PHONON_UTTERANCE_ID)
            }
        }
    }

    fun speakIfAuto(text: String) {
        if (text.isBlank()) return
        val requestGeneration = beginSpeechRequest()
        scope.launch {
            try {
                if (preferences.isTtsAuto.first() && requestGeneration == speechRequestGeneration) {
                    queueSpeech(text, requestGeneration)
                } else if (requestGeneration == speechRequestGeneration) {
                    _isBusy.value = false
                }
            } catch (e: Exception) {
                if (requestGeneration == speechRequestGeneration) _isBusy.value = false
                Timber.w(e, "Could not check automatic speech preference")
            }
        }
    }

    fun stop() {
        speechRequestGeneration++
        streamActive = false
        streamUsesPhonon = false
        streamBuffer.setLength(0)
        currentUtteranceId = null
        bargeInDetector.stop()
        phononTts.stop()
        runCatching { tts?.stop() }
        _isSpeaking.value = false
        _isBusy.value = false
    }

    fun destroy() {
        stop()
        phononTts.close()
        tts?.shutdown()
        tts = null
    }

    private fun finishUtterance(utteranceId: String?) {
        if (utteranceId == currentUtteranceId) {
            currentUtteranceId = null
            bargeInDetector.stop()
            _isSpeaking.value = false
            _isBusy.value = false
        }
    }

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
        const val PHONON_UTTERANCE_ID = "phonon"
    }
}
