package com.copilot.android.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.copilot.android.core.tts.TtsManager
import com.copilot.android.data.prefs.CopilotPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * On-device wake word detection ("Hey Copilot").
 *
 * Uses [SpeechRecognizer] in a continuous partial-results loop: every
 * hypothesis is checked against [wakeWordRegex] on-device — no audio leaves
 * the device and no extra model dependency is required. When the phrase is
 * heard the detector releases the microphone and delegates to
 * [VoiceInputManager.startListening] for the actual command; when voice
 * capture and agent speech finish, detection resumes automatically.
 *
 * Trade-off vs. a dedicated hotword engine (Porcupine/ML Kit): SpeechRecognizer
 * restarts cost a few hundred ms of latency and keep the recognizer warm, so
 * battery use is higher than a purpose-built VAD pipeline — but it needs no
 * bundled model and works on every device with a speech recognizer.
 */
@Singleton
class WakeWordDetector @Inject constructor(
    @ApplicationContext private val context: Context,
    private val voiceInputManager: VoiceInputManager,
    private val preferences: CopilotPreferences,
    private val ttsManager: TtsManager,
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())
    private var listeningJob: Job? = null

    /** BCP-47 speech language override; "" means follow the system locale. */
    @Volatile
    private var speechLanguageTag = ""

    @Volatile
    private var wakeWordRegex: Regex = WAKE_WORD_REGEX

    init {
        scope.launch {
            preferences.speechLanguage.collect { tag ->
                speechLanguageTag = tag
            }
        }
        scope.launch {
            preferences.wakeWordPhrases.collect { phrases ->
                wakeWordRegex = buildWakeWordRegex(phrases)
            }
        }
    }

    private fun speechLocale(): Locale =
        speechLanguageTag.takeIf { it.isNotBlank() }
            ?.let { runCatching { Locale.forLanguageTag(it) }.getOrNull() }
            ?.takeIf { it.language.isNotBlank() }
            ?: Locale.getDefault()

    @Volatile
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var active = false

    /** Consecutive non-routine recognition errors, used for restart backoff. */
    @Volatile
    private var consecutiveErrors = 0

    private val _isListening = MutableStateFlow(false)
    val isListening: StateFlow<Boolean> = _isListening.asStateFlow()

    /** Whether a speech recognizer is available on this device. */
    val isAvailable: Boolean
        get() = SpeechRecognizer.isRecognitionAvailable(context)

    fun start() {
        if (listeningJob?.isActive == true) return
        if (!isAvailable) {
            Timber.i("WakeWordDetector: no speech recognizer — wake word is inactive")
            return
        }
        listeningJob = scope.launch {
            combine(
                preferences.isWakeWordEnabled,
                voiceInputManager.isListening,
                voiceInputManager.isAssistantActive,
                voiceInputManager.isSessionActive,
                ttsManager.isBusy,
            ) { enabled, listening, assistantActive, sessionActive, ttsBusy ->
                enabled && !listening && !assistantActive && !sessionActive && !ttsBusy
            }
                .distinctUntilChanged()
                .collect { shouldListen ->
                    if (shouldListen) {
                        active = true
                        startRecognition()
                    } else {
                        stopRecognition()
                    }
                }
        }
        Timber.i("WakeWordDetector: started")
    }

    fun stop() {
        active = false
        _isListening.value = false
        listeningJob?.cancel()
        listeningJob = null
        handler.removeCallbacksAndMessages(null)
        destroyRecognizer()
        Timber.i("WakeWordDetector: stopped")
    }

    // -----------------------------------------------------------------------
    // Recognition loop
    // -----------------------------------------------------------------------

    private fun startRecognition() {
        if (!active || recognizer != null) return
        if (!SpeechRecognizer.isRecognitionAvailable(context) ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            active = false
            _isListening.value = false
            return
        }

        val sr = SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: android.os.Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: android.os.Bundle?) {}

            override fun onPartialResults(partialResults: android.os.Bundle?) {
                val text = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?: return
                if (wakeWordRegex.containsMatchIn(text)) {
                    onWakeWordDetected()
                }
            }

            override fun onResults(results: android.os.Bundle?) {
                consecutiveErrors = 0
                val best = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                // Some recognizers only deliver final results — the wake phrase
                // must be checked here too, not just in partials.
                if (best != null && wakeWordRegex.containsMatchIn(best)) {
                    onWakeWordDetected(best)
                    return
                }
                // No wake word in the final result — keep listening.
                restartRecognition()
            }

            override fun onError(error: Int) {
                // ERROR_NO_MATCH / ERROR_SPEECH_TIMEOUT are routine end-of-utterance
                // signals; restart after a short pause. Other errors (network,
                // busy, too-many-requests) back off exponentially so a broken
                // recognizer doesn't spin in a tight failure loop.
                val routine = error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                val delayMs = if (routine) {
                    RESTART_DELAY_MS
                } else {
                    consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(4)
                    _isListening.value = false
                    (RESTART_DELAY_MS shl consecutiveErrors).coerceAtMost(MAX_RESTART_DELAY_MS)
                }
                Timber.d("Wake word recognition error %d — retrying in %dms", error, delayMs)
                restartRecognition(delayMs = delayMs)
            }
        })

        try {
            sr.startListening(recognitionIntent())
            _isListening.value = true
        } catch (e: Exception) {
            Timber.w(e, "Wake word recognition failed to start")
            restartRecognition(delayMs = RESTART_DELAY_MS)
        }
    }

    /**
     * Releases the microphone and hands off to command capture. When the
     * triggering utterance already contains a command after the wake phrase
     * (e.g. "Hey Copilot what's the weather"), that tail is submitted
     * directly instead of opening a fresh capture window.
     */
    private fun onWakeWordDetected(triggerText: String? = null) {
        Timber.i("Wake word detected")
        val tail = triggerText
            ?.let { wakeWordRegex.replaceFirst(it, "") }
            ?.trim()
            ?.trimStart(',', '.', '!', '?', ' ')
        stopRecognition()
        scope.launch {
            if (!tail.isNullOrBlank()) {
                voiceInputManager.submitRecognizedText(tail)
            } else {
                voiceInputManager.startListening()
            }
        }
    }

    private fun restartRecognition(delayMs: Long = 0L) {
        destroyRecognizer()
        if (!active) return
        if (delayMs <= 0L) {
            startRecognition()
        } else {
            handler.postDelayed({ startRecognition() }, delayMs)
        }
    }

    private fun stopRecognition() {
        active = false
        _isListening.value = false
        handler.removeCallbacksAndMessages(null)
        destroyRecognizer()
    }

    private fun destroyRecognizer() {
        recognizer?.let {
            runCatching { it.stopListening() }
            runCatching { it.destroy() }
        }
        recognizer = null
    }

    private fun recognitionIntent(): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, speechLocale().toLanguageTag())
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_TIMEOUT_MS)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_TIMEOUT_MS)
    }

    internal companion object {
        private val WHITESPACE_REGEX = Regex("""\s+""")
        val DEFAULT_PHRASES: Set<String> = setOf("hey copilot", "okay copilot", "hi copilot")
        val WAKE_WORD_REGEX: Regex = buildWakeWordRegex(DEFAULT_PHRASES)

        /**
         * Compiles a case-insensitive word-boundary regex matching any phrase
         * in [phrases], collapsing internal whitespace to `\s+` and falling
         * back to [DEFAULT_PHRASES] when no non-blank phrases remain.
         */
        fun buildWakeWordRegex(phrases: Set<String>): Regex {
            val cleaned = phrases
                .asSequence()
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
                .toList()
                .ifEmpty { DEFAULT_PHRASES.toList() }
            val alternatives = cleaned.joinToString("|") { phrase ->
                phrase.split(WHITESPACE_REGEX)
                    .filter { it.isNotEmpty() }
                    .joinToString("""\s+""") { Regex.escape(it) }
            }
            return Regex("""(?i)(?:(?<!\w)(?:$alternatives)(?!\w))""")
        }

        const val RESTART_DELAY_MS = 400L
        const val MAX_RESTART_DELAY_MS = 4000L
        const val SILENCE_TIMEOUT_MS = 4000L
    }
}
