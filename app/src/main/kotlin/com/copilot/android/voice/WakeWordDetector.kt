package com.copilot.android.voice

import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * On-device wake word detection ("Hey Copilot").
 *
 * When the trigger phrase is detected it should call
 * [VoiceInputManager.startListening].
 *
 * Status: stub. No wake-word model/runtime is bundled yet, so detection is a
 * no-op. To enable it, integrate an on-device engine and invoke
 * [VoiceInputManager.startListening] when the trigger score crosses the
 * threshold. The Settings toggle ([com.copilot.android.data.prefs.CopilotPreferences.isWakeWordEnabled])
 * is already wired for when the engine lands.
 */
@Singleton
class WakeWordDetector @Inject constructor() {

    fun start() {
        Timber.i("WakeWordDetector: stub start — no model bundled, detection inactive")
    }

    fun stop() {
        Timber.i("WakeWordDetector: stub stop")
    }
}
