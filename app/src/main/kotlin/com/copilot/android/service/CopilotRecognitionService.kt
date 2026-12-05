package com.copilot.android.service

import android.content.Intent
import android.os.Bundle
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import com.copilot.android.voice.VoiceInputManager
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject

/**
 * Handles voice-first assistant invocations (system mic button / hotword-style
 * triggers while Copilot holds the assistant role).
 *
 * Rather than reimplementing recognition, this starts the normal
 * [VoiceInputManager] capture and forwards the first transcript back to the
 * system via [Callback.results]. The transcript is also emitted on
 * [VoiceInputManager.transcript], so the agent pipeline runs either way.
 */
@AndroidEntryPoint
class CopilotRecognitionService : RecognitionService() {

    @Inject
    lateinit var voiceInputManager: VoiceInputManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        Timber.i("RecognitionService.onStartListening")
        if (listener == null) {
            voiceInputManager.startListening()
            return
        }
        CopilotService.start(this)
        voiceInputManager.startListening()

        scope.launch {
            val transcript = withTimeoutOrNull(RECOGNITION_TIMEOUT_MS) {
                voiceInputManager.transcript.first { it.isNotBlank() }
            }
            if (transcript == null) {
                runCatching { listener.error(SpeechRecognizer.ERROR_NO_MATCH) }
                return@launch
            }
            val results = Bundle().apply {
                putStringArrayList(
                    SpeechRecognizer.RESULTS_RECOGNITION,
                    arrayListOf(transcript),
                )
                putFloatArray(
                    SpeechRecognizer.CONFIDENCE_SCORES,
                    floatArrayOf(1.0f),
                )
            }
            runCatching { listener.results(results) }
        }
    }

    override fun onCancel(listener: Callback?) {
        Timber.i("RecognitionService.onCancel")
        voiceInputManager.stopListening()
    }

    override fun onStopListening(listener: Callback?) {
        Timber.i("RecognitionService.onStopListening")
        voiceInputManager.stopListening()
    }

    private companion object {
        const val RECOGNITION_TIMEOUT_MS = 15_000L
    }
}
