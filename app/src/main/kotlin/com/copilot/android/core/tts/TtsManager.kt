package com.copilot.android.core.tts

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.copilot.android.data.prefs.CopilotPreferences
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var tts: TextToSpeech? = null
    private var isInitialised = false

    init {
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val langResult = tts?.setLanguage(Locale.getDefault())
                isInitialised = langResult != TextToSpeech.LANG_MISSING_DATA &&
                    langResult != TextToSpeech.LANG_NOT_SUPPORTED
                if (isInitialised) {
                    Timber.i("TTS initialised")
                } else {
                    Timber.w("TTS language not supported: %s", Locale.getDefault())
                }
            } else {
                Timber.e("TTS initialisation failed status=%d", status)
            }
        }
    }

    fun speak(text: String) {
        scope.launch {
            val ttsEnabled = preferences.isTtsEnabled.first()
            if (!ttsEnabled || !isInitialised) return@launch
            val utteranceId = UUID.randomUUID().toString()
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        }
    }

    fun speakIfAuto(text: String) {
        scope.launch {
            val autoEnabled = preferences.isTtsAuto.first()
            if (autoEnabled) speak(text)
        }
    }

    fun stop() {
        tts?.stop()
    }

    val isSpeaking: Boolean get() = tts?.isSpeaking == true

    fun destroy() {
        tts?.stop()
        tts?.shutdown()
        tts = null
    }
}
