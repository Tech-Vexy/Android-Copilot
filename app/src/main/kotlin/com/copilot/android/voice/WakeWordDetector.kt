package com.copilot.android.voice

import com.copilot.android.data.prefs.CopilotPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * On-device wake word detection ("Hey Copilot").
 *
 * When the trigger phrase is detected it fires [onWakeWordDetected], which
 * triggers [VoiceInputManager.startListening].
 *
 * Battery note: continuous microphone + model inference is expensive. The user
 * can disable this in Settings — when disabled, only push-to-talk works.
 *
 * Status: stub. No wake-word model/runtime is bundled yet, so detection is a
 * no-op. To enable it, integrate an on-device engine and call
 * [onWakeWordDetected] when the trigger score crosses the threshold.
 */
@Singleton
class WakeWordDetector @Inject constructor(
    private val voiceInputManager: VoiceInputManager,
    private val preferences: CopilotPreferences,
) {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var prefsJob: Job? = null

    fun start() {
        if (prefsJob?.isActive == true) return
        if (!scope.isActive) {
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }
        prefsJob = scope.launch {
            preferences.isWakeWordEnabled.collect { enabled ->
                if (enabled) {
                    Timber.i("WakeWordDetector: enabled but no model bundled — detection inactive")
                } else {
                    Timber.i("WakeWordDetector: disabled in settings")
                }
            }
        }
    }

    fun stop() {
        prefsJob?.cancel()
        prefsJob = null
    }

    private fun onWakeWordDetected() {
        scope.launch(Dispatchers.Main) {
            voiceInputManager.startListening()
        }
    }
}
