package com.copilot.android.data.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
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
        val TTS_ENABLED = booleanPreferencesKey("tts_enabled")
        val TTS_AUTO = booleanPreferencesKey("tts_auto") // speak every response without prompt
        val OVERLAY_LOCKED = booleanPreferencesKey("overlay_locked")
        val OVERLAY_IDLE_TIMEOUT_SEC = intPreferencesKey("overlay_idle_timeout_sec")
        val THEME = stringPreferencesKey("theme") // "system", "light", "dark"
        val CURRENT_SESSION_ID = stringPreferencesKey("current_session_id")
        val PROTECTED_PACKAGES = stringSetPreferencesKey("protected_packages")
        val PAUSED_PACKAGES = stringSetPreferencesKey("paused_packages")
        val SPEECH_LANGUAGE = stringPreferencesKey("speech_language") // BCP-47; "" = system default
        val WAKE_WORD_PHRASES = stringSetPreferencesKey("wake_word_phrases")
        val GOOGLE_ACCOUNT_EMAIL = stringPreferencesKey("google_account_email")
        val GOOGLE_ACCESS_TOKEN = stringPreferencesKey("google_access_token")
        val GOOGLE_REFRESH_TOKEN = stringPreferencesKey("google_refresh_token")
        val GOOGLE_TOKEN_EXPIRY = longPreferencesKey("google_token_expiry_epoch_sec")
        val INDEXED_FOLDER_URI = stringPreferencesKey("indexed_folder_uri")
        val INDEXED_FOLDER_NAME = stringPreferencesKey("indexed_folder_name")
        val INDEXED_FILE_COUNT = intPreferencesKey("indexed_file_count")
        val INDEXED_AT = longPreferencesKey("indexed_at_epoch_ms")
    }

    // -----------------------------------------------------------------------
    // Flows
    // -----------------------------------------------------------------------
    val isOnboardingComplete: Flow<Boolean> = store.data.map { it[Keys.ONBOARDING_COMPLETE] ?: false }
    val isWakeWordEnabled: Flow<Boolean> = store.data.map { it[Keys.WAKE_WORD_ENABLED] ?: true }
    val isTtsEnabled: Flow<Boolean> = store.data.map { it[Keys.TTS_ENABLED] ?: true }
    val isTtsAuto: Flow<Boolean> = store.data.map { it[Keys.TTS_AUTO] ?: true }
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
    val wakeWordPhrases: Flow<Set<String>> = store.data.map {
        it[Keys.WAKE_WORD_PHRASES]?.takeIf { set -> set.isNotEmpty() } ?: DEFAULT_WAKE_WORD_PHRASES
    }
    val googleAccountEmail: Flow<String?> = store.data.map { it[Keys.GOOGLE_ACCOUNT_EMAIL] }
    val googleRefreshToken: Flow<String?> = store.data.map { it[Keys.GOOGLE_REFRESH_TOKEN] }
    val indexedFolderUri: Flow<String?> = store.data.map { it[Keys.INDEXED_FOLDER_URI] }
    val indexedFolderName: Flow<String?> = store.data.map { it[Keys.INDEXED_FOLDER_NAME] }
    val indexedFileCount: Flow<Int> = store.data.map { it[Keys.INDEXED_FILE_COUNT] ?: 0 }
    val indexedAt: Flow<Long> = store.data.map { it[Keys.INDEXED_AT] ?: 0L }

    // -----------------------------------------------------------------------
    // Setters
    // -----------------------------------------------------------------------
    suspend fun setOnboardingComplete(value: Boolean) = store.edit { it[Keys.ONBOARDING_COMPLETE] = value }
    suspend fun setWakeWordEnabled(value: Boolean) = store.edit { it[Keys.WAKE_WORD_ENABLED] = value }
    suspend fun setTtsEnabled(value: Boolean) = store.edit { it[Keys.TTS_ENABLED] = value }
    suspend fun setTtsAuto(value: Boolean) = store.edit { it[Keys.TTS_AUTO] = value }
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

    suspend fun addWakeWordPhrase(phrase: String) = store.edit { prefs ->
        val normalized = phrase.trim().lowercase()
        if (normalized.isNotEmpty()) {
            val current = prefs[Keys.WAKE_WORD_PHRASES]?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_WAKE_WORD_PHRASES
            prefs[Keys.WAKE_WORD_PHRASES] = current + normalized
        }
    }

    suspend fun removeWakeWordPhrase(phrase: String) = store.edit { prefs ->
        val normalized = phrase.trim().lowercase()
        val current = prefs[Keys.WAKE_WORD_PHRASES]?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_WAKE_WORD_PHRASES
        val remaining = current - normalized
        if (remaining.isNotEmpty()) {
            prefs[Keys.WAKE_WORD_PHRASES] = remaining
        }
    }

    suspend fun resetWakeWordPhrases() = store.edit { prefs ->
        prefs[Keys.WAKE_WORD_PHRASES] = DEFAULT_WAKE_WORD_PHRASES
    }

    suspend fun setWakeWordPhrases(phrases: Set<String>) = store.edit { prefs ->
        prefs[Keys.WAKE_WORD_PHRASES] = phrases
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
            .ifEmpty { DEFAULT_WAKE_WORD_PHRASES }
    }

    // -----------------------------------------------------------------------
    // Google account (Workspace API OAuth)
    // -----------------------------------------------------------------------

    suspend fun setGoogleAccount(
        email: String?,
        accessToken: String?,
        refreshToken: String?,
        tokenExpiryEpochSec: Long,
    ) = store.edit { prefs ->
        if (email == null) {
            prefs.remove(Keys.GOOGLE_ACCOUNT_EMAIL)
            prefs.remove(Keys.GOOGLE_ACCESS_TOKEN)
            prefs.remove(Keys.GOOGLE_REFRESH_TOKEN)
            prefs.remove(Keys.GOOGLE_TOKEN_EXPIRY)
        } else {
            prefs[Keys.GOOGLE_ACCOUNT_EMAIL] = email
            if (accessToken != null) prefs[Keys.GOOGLE_ACCESS_TOKEN] = accessToken
            if (refreshToken != null) prefs[Keys.GOOGLE_REFRESH_TOKEN] = refreshToken
            prefs[Keys.GOOGLE_TOKEN_EXPIRY] = tokenExpiryEpochSec
        }
    }

    suspend fun setGoogleAccessToken(token: String, expiryEpochSec: Long) = store.edit { prefs ->
        prefs[Keys.GOOGLE_ACCESS_TOKEN] = token
        prefs[Keys.GOOGLE_TOKEN_EXPIRY] = expiryEpochSec
    }

    suspend fun clearGoogleAccount() = setGoogleAccount(null, null, null, 0L)

    // -----------------------------------------------------------------------
    // Indexed document folder (AppSearch file retrieval)
    // -----------------------------------------------------------------------

    suspend fun setIndexedFolder(uri: String, displayName: String) = store.edit { prefs ->
        prefs[Keys.INDEXED_FOLDER_URI] = uri
        prefs[Keys.INDEXED_FOLDER_NAME] = displayName
    }

    suspend fun clearIndexedFolder() = store.edit { prefs ->
        prefs.remove(Keys.INDEXED_FOLDER_URI)
        prefs.remove(Keys.INDEXED_FOLDER_NAME)
        prefs[Keys.INDEXED_FILE_COUNT] = 0
        prefs[Keys.INDEXED_AT] = 0L
    }

    suspend fun setIndexStats(fileCount: Int) = store.edit { prefs ->
        prefs[Keys.INDEXED_FILE_COUNT] = fileCount
        prefs[Keys.INDEXED_AT] = System.currentTimeMillis()
    }

    /** Raw credential reads used by [com.copilot.android.core.googleauth.GoogleAuthManager]. */
    suspend fun getGoogleAccessToken(): String? = store.data.first()[Keys.GOOGLE_ACCESS_TOKEN]
    suspend fun getGoogleTokenExpiryEpochSec(): Long =
        store.data.first()[Keys.GOOGLE_TOKEN_EXPIRY] ?: 0L

    companion object {
        val DEFAULT_WAKE_WORD_PHRASES: Set<String> =
            setOf("hey copilot", "okay copilot", "hi copilot")
    }
}
