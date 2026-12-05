package com.copilot.android.service

import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import com.copilot.android.overlay.OverlayManager
import com.copilot.android.voice.VoiceInputManager
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

/**
 * Creates [VoiceInteractionSession]s when the system invokes Copilot as the
 * default assistant. The session does not render its own window — it wakes the
 * existing pipeline (overlay bubble + voice capture) and lets
 * [VoiceInputManager.transcript] drive the agent exactly like a wake-word or
 * bubble-tap invocation.
 */
@AndroidEntryPoint
class CopilotVoiceInteractionSessionService : VoiceInteractionSessionService() {

    @Inject
    lateinit var overlayManager: OverlayManager

    @Inject
    lateinit var voiceInputManager: VoiceInputManager

    override fun onNewSession(args: Bundle?): VoiceInteractionSession {
        Timber.i("Voice interaction session requested")
        return CopilotSession(this)
    }

    private inner class CopilotSession(service: VoiceInteractionSessionService) :
        VoiceInteractionSession(service) {

        override fun onShow(args: Bundle?, showFlags: Int) {
            Timber.i("Voice interaction session shown (flags=%d)", showFlags)
            if (!CopilotService.start(service)) {
                Timber.w("Could not start CopilotService for assist invocation")
            }
            overlayManager.show()
            voiceInputManager.startListening()
        }

        override fun onHide() {
            Timber.i("Voice interaction session hidden")
            voiceInputManager.stopListening()
        }

        override fun onDone() {
            Timber.i("Voice interaction session done")
            voiceInputManager.stopListening()
        }
    }
}
