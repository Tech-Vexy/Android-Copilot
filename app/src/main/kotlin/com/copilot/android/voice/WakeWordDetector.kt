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
 * no-op. To enable it, integrate an on-device engine (e.g. Android SpeechRecognizer
 * hotword API, PicoVoice Porcupine, or the ML Kit keyword spotting API) and invoke
 * [VoiceInputManager.startListening] when the trigger score crosses the threshold.
 *
 * [isAvailable] is intentionally `false` until an engine is integrated. The Settings
 * screen reads this value to show the toggle as disabled with an explanatory note,
 * preventing user confusion about why "Hey Copilot" does not work.
 */
@Singleton
class WakeWordDetector @Inject constructor() {

    /**
     * Whether a wake-word engine is actually bundled and functional.
     * Set to `true` once a real model/engine is integrated.
     */
    val isAvailable: Boolean = false

    fun start() {
        if (!isAvailable) {
            Timber.i("WakeWordDetector: no engine bundled — wake word is inactive")
            return
        }
        Timber.i("WakeWordDetector: start")
    }

    fun stop() {
        if (!isAvailable) return
        Timber.i("WakeWordDetector: stop")
    }
}
