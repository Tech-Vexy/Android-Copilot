package com.copilot.android.service

import android.service.voice.VoiceInteractionService
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber

/**
 * Top-level voice interaction service — kept deliberately lightweight because
 * the system keeps the selected assistant's service running at all times.
 *
 * All heavy work (overlay UI, speech capture) lives in
 * [CopilotVoiceInteractionSessionService] and the main [CopilotService].
 *
 * Once the user selects Android Copilot under Settings → Apps → Default apps →
 * Digital assistant app, the system routes the assistant gestures here — the
 * same triggers Gemini Live uses: power-button long-press, fingerprint hold,
 * gesture-pill hold, and Home long-press.
 */
@AndroidEntryPoint
class CopilotVoiceInteractionService : VoiceInteractionService() {

    override fun onCreate() {
        super.onCreate()
        Timber.i("CopilotVoiceInteractionService created")
    }

    override fun onLaunchVoiceAssistFromKeyguard() {
        Timber.i("Assist requested from keyguard")
    }
}
