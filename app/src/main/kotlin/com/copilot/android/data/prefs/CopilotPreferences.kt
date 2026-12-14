package com.copilot.android.data.prefs

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.copilot.android.core.inference.OpenAIProviderConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore("copilot_prefs")
private const val OPENAI_API_KEY_ALIAS = "android_copilot_openai_api_key"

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
        val OPENAI_BASE_URL = stringPreferencesKey("openai_base_url")
        val OPENAI_MODEL = stringPreferencesKey("openai_model")
        val OPENAI_CHAT_MODELS = stringPreferencesKey("openai_chat_models")
        val OPENAI_DECISION_MODEL = stringPreferencesKey("openai_decision_model")
        val OPENAI_API_KEY = stringPreferencesKey("openai_api_key_encrypted")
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
    val openAiBaseUrl: Flow<String> = store.data.map {
        it[Keys.OPENAI_BASE_URL] ?: OpenAIProviderConfig.DEFAULT_BASE_URL
    }
    val openAiModel: Flow<String> = store.data.map {
        it[Keys.OPENAI_MODEL] ?: OpenAIProviderConfig.DEFAULT_MODEL
    }
    /** Ordered fallback list of chat models (comma-separated in prefs). */
    val openAiChatModels: Flow<List<String>> = store.data.map {
        it[Keys.OPENAI_CHAT_MODELS]
            ?.split(',')
            ?.map(String::trim)
            ?.filter(String::isNotEmpty)
            ?.takeIf { it.isNotEmpty() }
            ?: OpenAIProviderConfig.DEFAULT_CHAT_MODELS
    }
    /** Model used for non-streaming decision tasks (memory distillation, content tools). */
    val openAiDecisionModel: Flow<String> = store.data.map {
        it[Keys.OPENAI_DECISION_MODEL]?.trim()?.takeIf(String::isNotEmpty)
            ?: OpenAIProviderConfig.DEFAULT_DECISION_MODEL
    }
    val hasOpenAiApiKey: Flow<Boolean> = store.data.map {
        !it[Keys.OPENAI_API_KEY].isNullOrBlank()
    }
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

    suspend fun saveOpenAiProviderSettings(baseUrl: String, model: String, apiKey: String?) {
        val normalizedBaseUrl = OpenAIProviderConfig.normalizeBaseUrl(baseUrl)
            ?: throw IllegalArgumentException("Provider URL must be a valid HTTPS URL")
        val normalizedModel = model.trim().takeIf(String::isNotEmpty)
            ?: throw IllegalArgumentException("Model name cannot be empty")
        val encryptedApiKey = apiKey?.trim()?.takeIf(String::isNotEmpty)?.let(::encryptApiKey)
        store.edit { prefs ->
            prefs[Keys.OPENAI_BASE_URL] = normalizedBaseUrl
            prefs[Keys.OPENAI_MODEL] = normalizedModel
            if (encryptedApiKey != null) prefs[Keys.OPENAI_API_KEY] = encryptedApiKey
        }
    }

    suspend fun clearOpenAiApiKey() = store.edit { it.remove(Keys.OPENAI_API_KEY) }

    suspend fun setOpenAiChatModels(models: List<String>) = store.edit { prefs ->
        val cleaned = models.map(String::trim).filter(String::isNotEmpty).distinct()
        if (cleaned.isNotEmpty()) prefs[Keys.OPENAI_CHAT_MODELS] = cleaned.joinToString(",")
    }

    suspend fun setOpenAiDecisionModel(model: String) = store.edit { prefs ->
        val cleaned = model.trim()
        if (cleaned.isNotEmpty()) prefs[Keys.OPENAI_DECISION_MODEL] = cleaned
    }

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

    suspend fun getOpenAiApiKey(): String? = store.data.first()[Keys.OPENAI_API_KEY]
        ?.let { encrypted -> runCatching { decryptApiKey(encrypted) }.getOrNull() }

    private fun encryptApiKey(apiKey: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateOpenAiKey())
        val encrypted = cipher.doFinal(apiKey.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
    }

    private fun decryptApiKey(encryptedApiKey: String): String {
        val payload = Base64.decode(encryptedApiKey, Base64.NO_WRAP)
        val iv = payload.copyOfRange(0, GCM_IV_LENGTH_BYTES)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateOpenAiKey(), GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv))
        return cipher.doFinal(payload.copyOfRange(GCM_IV_LENGTH_BYTES, payload.size))
            .decodeToString()
    }

    private fun getOrCreateOpenAiKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(OPENAI_API_KEY_ALIAS, null) as? SecretKey)?.let { return it }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        keyGenerator.init(
            KeyGenParameterSpec.Builder(
                OPENAI_API_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        return keyGenerator.generateKey()
    }

    companion object {
        private const val GCM_IV_LENGTH_BYTES = 12
        private const val GCM_TAG_LENGTH_BITS = 128
        val DEFAULT_WAKE_WORD_PHRASES: Set<String> =
            setOf("hey copilot", "okay copilot", "hi copilot")
    }
}
