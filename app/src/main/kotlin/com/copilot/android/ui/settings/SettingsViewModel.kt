package com.copilot.android.ui.settings

import android.app.Activity
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.copilot.android.agent.files.FilesIndexManager
import com.copilot.android.agent.orchestrator.AgentRunner
import com.copilot.android.core.inference.OpenAIProviderConfig
import com.copilot.android.core.googleauth.GoogleAuthManager
import com.copilot.android.core.googleauth.GoogleAuthManager.ConnectResult
import com.copilot.android.core.shizuku.ShizukuManager
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.voice.WakeWordDetector
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val preferences: CopilotPreferences,
    private val shizukuManager: ShizukuManager,
    private val agentRunner: AgentRunner,
    wakeWordDetector: WakeWordDetector,
    private val googleAuthManager: GoogleAuthManager,
    private val filesIndexManager: FilesIndexManager,
) : ViewModel() {
    val wakeWordEnabled: Flow<Boolean> = preferences.isWakeWordEnabled
    val ttsEnabled: Flow<Boolean> = preferences.isTtsEnabled
    val ttsAuto: Flow<Boolean> = preferences.isTtsAuto
    val overlayLocked: Flow<Boolean> = preferences.isOverlayLocked
    val overlayIdleTimeoutSec: Flow<Int> = preferences.overlayIdleTimeoutSec
    val theme: Flow<String> = preferences.theme
    val protectedPackages: Flow<Set<String>> = preferences.protectedPackages
    val pausedPackages: Flow<Set<String>> = preferences.pausedPackages
    val speechLanguage: Flow<String> = preferences.speechLanguage
    val wakeWordPhrases: StateFlow<Set<String>> = preferences.wakeWordPhrases
        .stateIn(viewModelScope, SharingStarted.Eagerly, CopilotPreferences.DEFAULT_WAKE_WORD_PHRASES)
    val openAiBaseUrl: StateFlow<String> = preferences.openAiBaseUrl
        .stateIn(viewModelScope, SharingStarted.Eagerly, OpenAIProviderConfig.DEFAULT_BASE_URL)
    val openAiModel: StateFlow<String> = preferences.openAiModel
        .stateIn(viewModelScope, SharingStarted.Eagerly, OpenAIProviderConfig.DEFAULT_MODEL)
    val openAiApiKeyConfigured: StateFlow<Boolean> = preferences.hasOpenAiApiKey
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    private val _openAiSettingsMessage = MutableStateFlow<String?>(null)
    val openAiSettingsMessage: StateFlow<String?> = _openAiSettingsMessage

    /** Shizuku privileged-bridge state for the Settings status row. */
    val shizukuState: StateFlow<ShizukuManager.State> = shizukuManager.state

    // ---- Integrations: Google account + indexed files ----

    val googleEmail: StateFlow<String?> = googleAuthManager.accountEmail
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val googleConnected: StateFlow<Boolean> = googleAuthManager.connected
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)
    private val _googleBusy = MutableStateFlow(false)
    val googleBusy: StateFlow<Boolean> = _googleBusy

    /** One-shot result of the last connect attempt, for the UI snackbar/dialog. */
    private val _googleConnectMessage = MutableStateFlow<String?>(null)
    val googleConnectMessage: StateFlow<String?> = _googleConnectMessage

    val indexedFolderName: StateFlow<String?> = preferences.indexedFolderName
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    val indexedFileCount: StateFlow<Int> = preferences.indexedFileCount
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val indexedAt: StateFlow<Long> = preferences.indexedAt
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0L)
    val isIndexing: StateFlow<Boolean> = filesIndexManager.isIndexing
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /**
     * Whether a wake-word engine is actually bundled.
     * When false, the Settings toggle should be shown as disabled with an explanation.
     */
    val wakeWordAvailable: Boolean = wakeWordDetector.isAvailable

    fun setWakeWordEnabled(v: Boolean) = viewModelScope.launch { preferences.setWakeWordEnabled(v) }
    fun setTtsEnabled(v: Boolean) = viewModelScope.launch { preferences.setTtsEnabled(v) }
    fun setTtsAuto(v: Boolean) = viewModelScope.launch { preferences.setTtsAuto(v) }
    fun setSpeechLanguage(v: String) = viewModelScope.launch { preferences.setSpeechLanguage(v) }
    fun setOverlayLocked(v: Boolean) = viewModelScope.launch { preferences.setOverlayLocked(v) }
    fun setOverlayIdleTimeoutSec(sec: Int) = viewModelScope.launch { preferences.setOverlayIdleTimeoutSec(sec) }
    fun setTheme(v: String) = viewModelScope.launch { preferences.setTheme(v) }
    fun saveOpenAiProviderSettings(baseUrl: String, model: String, apiKey: String) = viewModelScope.launch {
        try {
            preferences.saveOpenAiProviderSettings(baseUrl, model, apiKey)
            _openAiSettingsMessage.value = when {
                apiKey.isNotBlank() -> "Provider settings and encrypted API key saved."
                openAiApiKeyConfigured.value -> "Provider settings saved."
                else -> "Provider settings saved. Add an API key to start chatting."
            }
        } catch (e: IllegalArgumentException) {
            _openAiSettingsMessage.value = e.message ?: "Provider settings are invalid."
        } catch (e: Exception) {
            _openAiSettingsMessage.value = "Could not save provider settings: ${e.message}"
        }
    }

    fun clearOpenAiApiKey() = viewModelScope.launch {
        preferences.clearOpenAiApiKey()
        _openAiSettingsMessage.value = "Provider API key removed."
    }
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
    fun addWakeWordPhrase(phrase: String) = viewModelScope.launch {
        preferences.addWakeWordPhrase(phrase)
    }
    fun removeWakeWordPhrase(phrase: String) = viewModelScope.launch {
        preferences.removeWakeWordPhrase(phrase)
    }
    fun resetWakeWordPhrases() = viewModelScope.launch {
        preferences.resetWakeWordPhrases()
    }
    fun requestShizukuPermission() = shizukuManager.requestPermission()

    /** Runs the Google OAuth consent flow; requires a foreground Activity. */
    fun connectGoogle(account: Activity) {
        if (_googleBusy.value) return
        _googleBusy.value = true
        viewModelScope.launch {
            val result = googleAuthManager.connect(account)
            _googleConnectMessage.value = when (result) {
                is ConnectResult.Success ->
                    "Google account connected${result.email?.let { " ($it)" } ?: ""}"
                is ConnectResult.Error -> "Google sign-in failed: ${result.message}"
                ConnectResult.Cancelled -> "Google sign-in cancelled"
            }
            _googleBusy.value = false
        }
    }

    fun disconnectGoogle() = viewModelScope.launch { googleAuthManager.disconnect() }

    fun consumeGoogleConnectMessage() {
        _googleConnectMessage.value = null
    }

    /** Persist the SAF tree picked by the folder picker and reindex. */
    fun indexFolder(uri: Uri) = filesIndexManager.adoptFolder(uri)

    fun reindexFiles() = viewModelScope.launch { filesIndexManager.reindex() }

    fun clearFileIndex() = viewModelScope.launch { filesIndexManager.clearIndex() }

    /** Wipes all persisted chat history and starts a fresh session. */
    fun clearChatHistory() = agentRunner.clearHistory()

    /** Marks onboarding incomplete so the setup walkthrough runs again. */
    fun replayOnboarding() = viewModelScope.launch {
        preferences.setOnboardingComplete(false)
    }
}
