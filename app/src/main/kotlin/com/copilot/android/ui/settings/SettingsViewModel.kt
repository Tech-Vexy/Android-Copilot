package com.copilot.android.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.voice.WakeWordDetector
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferences: CopilotPreferences,
    wakeWordDetector: WakeWordDetector,
) : ViewModel() {
    val wakeWordEnabled: Flow<Boolean> = preferences.isWakeWordEnabled
    val ttsEnabled: Flow<Boolean> = preferences.isTtsEnabled
    val ttsAuto: Flow<Boolean> = preferences.isTtsAuto
    val overlayLocked: Flow<Boolean> = preferences.isOverlayLocked
    val overlayIdleTimeoutSec: Flow<Int> = preferences.overlayIdleTimeoutSec
    val theme: Flow<String> = preferences.theme
    val protectedPackages: Flow<Set<String>> = preferences.protectedPackages

    /**
     * Whether a wake-word engine is actually bundled.
     * When false, the Settings toggle should be shown as disabled with an explanation.
     */
    val wakeWordAvailable: Boolean = wakeWordDetector.isAvailable

    fun setWakeWordEnabled(v: Boolean) = viewModelScope.launch { preferences.setWakeWordEnabled(v) }
    fun setTtsEnabled(v: Boolean) = viewModelScope.launch { preferences.setTtsEnabled(v) }
    fun setTtsAuto(v: Boolean) = viewModelScope.launch { preferences.setTtsAuto(v) }
    fun setOverlayLocked(v: Boolean) = viewModelScope.launch { preferences.setOverlayLocked(v) }
    fun setOverlayIdleTimeoutSec(sec: Int) = viewModelScope.launch { preferences.setOverlayIdleTimeoutSec(sec) }
    fun setTheme(v: String) = viewModelScope.launch { preferences.setTheme(v) }
    fun addProtectedPackage(packageName: String) = viewModelScope.launch {
        preferences.addProtectedPackage(packageName)
    }
    fun removeProtectedPackage(packageName: String) = viewModelScope.launch {
        preferences.removeProtectedPackage(packageName)
    }
}
