package com.copilot.android.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.copilot.android.agent.orchestrator.AgentRunner
import com.copilot.android.core.shizuku.ShizukuManager
import com.copilot.android.core.tts.PhononTtsEngine
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.voice.WakeWordDetector
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferences: CopilotPreferences,
    private val phononTts: PhononTtsEngine,
    private val shizukuManager: ShizukuManager,
    private val agentRunner: AgentRunner,
    wakeWordDetector: WakeWordDetector,
) : ViewModel() {
    val wakeWordEnabled: Flow<Boolean> = preferences.isWakeWordEnabled
    val liveVoiceEnabled: Flow<Boolean> = preferences.isLiveVoiceEnabled
    val ttsEnabled: Flow<Boolean> = preferences.isTtsEnabled
    val ttsAuto: Flow<Boolean> = preferences.isTtsAuto
    val ttsVoiceId: Flow<String> = preferences.ttsVoiceId
    val overlayLocked: Flow<Boolean> = preferences.isOverlayLocked
    val overlayIdleTimeoutSec: Flow<Int> = preferences.overlayIdleTimeoutSec
    val theme: Flow<String> = preferences.theme
    val protectedPackages: Flow<Set<String>> = preferences.protectedPackages
    val pausedPackages: Flow<Set<String>> = preferences.pausedPackages
    val speechLanguage: Flow<String> = preferences.speechLanguage

    /** Shizuku privileged-bridge state for the Settings status row. */
    val shizukuState: StateFlow<ShizukuManager.State> = shizukuManager.state

    /**
     * Whether a wake-word engine is actually bundled.
     * When false, the Settings toggle should be shown as disabled with an explanation.
     */
    val wakeWordAvailable: Boolean = wakeWordDetector.isAvailable

    private val _phononVoices = MutableStateFlow<List<com.google.mediapipe.tasks.audio.texttospeech.VoiceInfo>>(emptyList())
    val phononVoices: StateFlow<List<com.google.mediapipe.tasks.audio.texttospeech.VoiceInfo>> =
        _phononVoices.asStateFlow()

    /** Loads the Phonon voice list (initialises the model if needed). */
    fun refreshPhononVoices() = viewModelScope.launch {
        if (phononTts.ensureReady()) {
            _phononVoices.value = phononTts.availableVoices()
        }
    }

    fun setWakeWordEnabled(v: Boolean) = viewModelScope.launch { preferences.setWakeWordEnabled(v) }
    fun setLiveVoiceEnabled(v: Boolean) = viewModelScope.launch { preferences.setLiveVoiceEnabled(v) }
    fun setTtsEnabled(v: Boolean) = viewModelScope.launch { preferences.setTtsEnabled(v) }
    fun setTtsAuto(v: Boolean) = viewModelScope.launch { preferences.setTtsAuto(v) }
    fun setTtsVoiceId(v: String) = viewModelScope.launch { preferences.setTtsVoiceId(v) }
    fun setSpeechLanguage(v: String) = viewModelScope.launch { preferences.setSpeechLanguage(v) }
    fun setOverlayLocked(v: Boolean) = viewModelScope.launch { preferences.setOverlayLocked(v) }
    fun setOverlayIdleTimeoutSec(sec: Int) = viewModelScope.launch { preferences.setOverlayIdleTimeoutSec(sec) }
    fun setTheme(v: String) = viewModelScope.launch { preferences.setTheme(v) }
    fun addProtectedPackage(packageName: String) = viewModelScope.launch {
        preferences.addProtectedPackage(packageName)
    }
    fun removeProtectedPackage(packageName: String) = viewModelScope.launch {
        preferences.removeProtectedPackage(packageName)
    }
    fun addPausedPackage(packageName: String) = viewModelScope.launch {
        preferences.addPausedPackage(packageName)
    }
    fun removePausedPackage(packageName: String) = viewModelScope.launch {
        preferences.removePausedPackage(packageName)
    }
    fun requestShizukuPermission() = shizukuManager.requestPermission()

    /** Wipes all persisted chat history and starts a fresh session. */
    fun clearChatHistory() = agentRunner.clearHistory()

    /** Marks onboarding incomplete so the setup walkthrough runs again. */
    fun replayOnboarding() = viewModelScope.launch {
        preferences.setOnboardingComplete(false)
    }
}
