package com.copilot.android.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore("copilot_prefs")

/** Manages all persistent user settings and onboarding state via DataStore. */
@Singleton
class CopilotPreferences @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val store = context.dataStore

    // -----------------------------------------------------------------------
    // Keys
    // -----------------------------------------------------------------------
    private object Keys {
        val ONBOARDING_COMPLETE = booleanPreferencesKey("onboarding_complete")
        val WAKE_WORD_ENABLED = booleanPreferencesKey("wake_word_enabled")
        val LIVE_VOICE_ENABLED = booleanPreferencesKey("live_voice_enabled")
        val TTS_ENABLED = booleanPreferencesKey("tts_enabled")
        val TTS_AUTO = booleanPreferencesKey("tts_auto") // speak every response without prompt
        val TTS_VOICE_ID = stringPreferencesKey("tts_voice_id") // Phonon voiceId; "" = default
        val OVERLAY_LOCKED = booleanPreferencesKey("overlay_locked")
        val OVERLAY_IDLE_TIMEOUT_SEC = intPreferencesKey("overlay_idle_timeout_sec")
        val THEME = stringPreferencesKey("theme") // "system", "light", "dark"
        val CURRENT_SESSION_ID = stringPreferencesKey("current_session_id")
        val PROTECTED_PACKAGES = stringSetPreferencesKey("protected_packages")
        val PAUSED_PACKAGES = stringSetPreferencesKey("paused_packages")
        val SPEECH_LANGUAGE = stringPreferencesKey("speech_language") // BCP-47; "" = system default
    }

    // -----------------------------------------------------------------------
    // Flows
    // -----------------------------------------------------------------------
    val isOnboardingComplete: Flow<Boolean> = store.data.map { it[Keys.ONBOARDING_COMPLETE] ?: false }
    val isWakeWordEnabled: Flow<Boolean> = store.data.map { it[Keys.WAKE_WORD_ENABLED] ?: true }
    val isLiveVoiceEnabled: Flow<Boolean> = store.data.map { it[Keys.LIVE_VOICE_ENABLED] ?: false }
    val isTtsEnabled: Flow<Boolean> = store.data.map { it[Keys.TTS_ENABLED] ?: true }
    val isTtsAuto: Flow<Boolean> = store.data.map { it[Keys.TTS_AUTO] ?: true }
    val ttsVoiceId: Flow<String> = store.data.map { it[Keys.TTS_VOICE_ID] ?: "" }
    val isOverlayLocked: Flow<Boolean> = store.data.map { it[Keys.OVERLAY_LOCKED] ?: false }
    val overlayIdleTimeoutSec: Flow<Int> = store.data.map { it[Keys.OVERLAY_IDLE_TIMEOUT_SEC] ?: 30 }
    val theme: Flow<String> = store.data.map { it[Keys.THEME] ?: "system" }
    val currentSessionId: Flow<String?> = store.data.map { it[Keys.CURRENT_SESSION_ID] }
    val protectedPackages: Flow<Set<String>> = store.data.map {
        it[Keys.PROTECTED_PACKAGES] ?: emptySet()
    }
    val pausedPackages: Flow<Set<String>> = store.data.map {
        it[Keys.PAUSED_PACKAGES] ?: emptySet()
    }
    val speechLanguage: Flow<String> = store.data.map { it[Keys.SPEECH_LANGUAGE] ?: "" }

    // -----------------------------------------------------------------------
    // Setters
    // -----------------------------------------------------------------------
    suspend fun setOnboardingComplete(value: Boolean) = store.edit { it[Keys.ONBOARDING_COMPLETE] = value }
    suspend fun setWakeWordEnabled(value: Boolean) = store.edit { it[Keys.WAKE_WORD_ENABLED] = value }
    suspend fun setLiveVoiceEnabled(value: Boolean) = store.edit { it[Keys.LIVE_VOICE_ENABLED] = value }
    suspend fun setTtsEnabled(value: Boolean) = store.edit { it[Keys.TTS_ENABLED] = value }
    suspend fun setTtsAuto(value: Boolean) = store.edit { it[Keys.TTS_AUTO] = value }
    suspend fun setTtsVoiceId(value: String) = store.edit { it[Keys.TTS_VOICE_ID] = value }
    suspend fun setOverlayLocked(value: Boolean) = store.edit { it[Keys.OVERLAY_LOCKED] = value }
    suspend fun setOverlayIdleTimeoutSec(value: Int) = store.edit { it[Keys.OVERLAY_IDLE_TIMEOUT_SEC] = value }
    suspend fun setTheme(value: String) = store.edit { it[Keys.THEME] = value }
    suspend fun setCurrentSessionId(id: String) = store.edit { it[Keys.CURRENT_SESSION_ID] = id }

    suspend fun setProtectedPackages(packages: Set<String>) = store.edit {
        it[Keys.PROTECTED_PACKAGES] = packages
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { it.lowercase() }
            .toSet()
    }

    suspend fun addProtectedPackage(packageName: String) = store.edit { prefs ->
        val normalized = packageName.trim().lowercase()
        if (normalized.isNotEmpty()) {
            val current = prefs[Keys.PROTECTED_PACKAGES] ?: emptySet()
            prefs[Keys.PROTECTED_PACKAGES] = current + normalized
        }
    }

    suspend fun removeProtectedPackage(packageName: String) = store.edit { prefs ->
        val normalized = packageName.trim().lowercase()
        val current = prefs[Keys.PROTECTED_PACKAGES] ?: emptySet()
        prefs[Keys.PROTECTED_PACKAGES] = current - normalized
    }

    suspend fun setPausedPackages(packages: Set<String>) = store.edit {
        it[Keys.PAUSED_PACKAGES] = packages
            .map(String::trim)
            .filter(String::isNotEmpty)
            .map { it.lowercase() }
            .toSet()
    }

    suspend fun addPausedPackage(packageName: String) = store.edit { prefs ->
        val normalized = packageName.trim().lowercase()
        if (normalized.isNotEmpty()) {
            val current = prefs[Keys.PAUSED_PACKAGES] ?: emptySet()
            prefs[Keys.PAUSED_PACKAGES] = current + normalized
        }
    }

    suspend fun removePausedPackage(packageName: String) = store.edit { prefs ->
        val normalized = packageName.trim().lowercase()
        val current = prefs[Keys.PAUSED_PACKAGES] ?: emptySet()
        prefs[Keys.PAUSED_PACKAGES] = current - normalized
    }

    suspend fun setSpeechLanguage(tag: String) = store.edit {
        it[Keys.SPEECH_LANGUAGE] = tag.trim()
    }
}
