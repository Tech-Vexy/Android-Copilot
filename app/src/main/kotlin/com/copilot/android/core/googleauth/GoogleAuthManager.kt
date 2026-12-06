package com.copilot.android.core.googleauth

import android.app.Activity
import android.os.Bundle
import android.util.Base64
import com.copilot.android.BuildConfig
import com.copilot.android.data.prefs.CopilotPreferences
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONObject
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * OAuth 2.0 access to Google Workspace APIs (Calendar, Gmail, Docs, Sheets,
 * Slides, YouTube) for the assistant's Google integration tools.
 *
 * Uses the Google Identity `AuthorizationClient` with offline access so a
 * refresh token is captured alongside the short-lived access token. Tokens
 * are persisted in [CopilotPreferences]; refresh requires the web OAuth
 * client credentials baked in via `GOOGLE_OAUTH_WEB_CLIENT_ID` /
 * `GOOGLE_OAUTH_WEB_CLIENT_SECRET` build fields (see README/CI).
 */
@Singleton
class GoogleAuthManager @Inject constructor(
    @ApplicationContext private val context: android.content.Context,
    private val preferences: CopilotPreferences,
) {

    data class AuthStatus(
        val connected: Boolean,
        val email: String?,
        val hasRefreshToken: Boolean,
    )

    sealed interface ConnectResult {
        data class Success(val email: String?) : ConnectResult
        data class Error(val message: String) : ConnectResult
        data object Cancelled : ConnectResult
    }

    private val authorizationClient by lazy { AuthorizationClient.create(context) }

    val accountEmail: Flow<String?> = preferences.googleAccountEmail

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _connected = MutableStateFlow(false)

    /** Synchronous connection state for capability gating and UI. */
    val connected: StateFlow<Boolean> = _connected.asStateFlow()

    private val refreshTokenFlow: Flow<String?> = preferences.googleRefreshToken

    init {
        scope.launch {
            accountEmail.collect { _connected.value = !it.isNullOrBlank() }
        }
    }

    fun authRequest(): AuthorizationRequest {
        val builder = AuthorizationRequest.builder()
            .setRequestedScopes(*SCOPES)
            .setPrompt(AuthorizationRequest.Prompt.CONSENT)
            .setOfflineAccess(true)
            .setForceCodeForRefreshToken(true)
        val webClientId = BuildConfig.GOOGLE_OAUTH_WEB_CLIENT_ID
        if (webClientId.isNotBlank()) {
            builder.setServerClientId(webClientId)
        }
        return builder.build()
    }

    /**
     * Runs the interactive consent flow. Must be called with a foreground
     * [Activity] — typically from the Settings screen.
     */
    suspend fun connect(activity: Activity): ConnectResult {
        val result = authorizationClient.authorize(activity, authRequest()).await()
            ?: return ConnectResult.Error("Google sign-in was cancelled or failed")

        val params = result.tokenResponseParams ?: Bundle()
        val accessToken = result.accessToken
        if (accessToken.isNullOrBlank()) {
            return ConnectResult.Error("Google did not return an access token")
        }
        val expiresIn = params.getString("expires_in")?.toLongOrNull() ?: 3600L
        val refreshToken = params.getString("refresh_token")
            ?: result.serverAuthCode?.let { exchangeAuthCode(it) }
        val email = extractEmail(params)

        preferences.setGoogleAccount(
            email = email ?: "connected",
            accessToken = accessToken,
            refreshToken = refreshToken,
            tokenExpiryEpochSec = System.currentTimeMillis() / 1000 + expiresIn,
        )
        return ConnectResult.Success(email)
    }

    /** Returns a usable access token, refreshing via the stored refresh token when expired. */
    suspend fun accessToken(): String? {
        val token = preferences.getGoogleAccessToken()
        val expiry = preferences.getGoogleTokenExpiryEpochSec()
        val nowSec = System.currentTimeMillis() / 1000
        if (token != null && expiry > nowSec + TOKEN_EXPIRY_SKEW_SEC) return token

        val refresh = refreshTokenFlow.first()
        if (refresh.isNullOrBlank()) {
            Timber.w("Google access token expired and no refresh token stored")
            return null
        }
        return refreshAccessToken(refresh)
    }

    suspend fun status(): AuthStatus {
        val email = accountEmail.first()
        val refresh = refreshTokenFlow.first()
        return AuthStatus(
            connected = !email.isNullOrBlank(),
            email = email,
            hasRefreshToken = !refresh.isNullOrBlank(),
        )
    }

    suspend fun disconnect() {
        preferences.clearGoogleAccount()
    }

    // ------------------------------------------------------------------
    // Token plumbing
    // ------------------------------------------------------------------

    private suspend fun refreshAccessToken(refreshToken: String): String? {
        val clientId = BuildConfig.GOOGLE_OAUTH_WEB_CLIENT_ID
        val clientSecret = BuildConfig.GOOGLE_OAUTH_WEB_CLIENT_SECRET
        if (clientId.isBlank() || clientSecret.isBlank()) {
            Timber.w("Cannot refresh Google token: web OAuth client not configured")
            return null
        }
        return try {
            val body = listOf(
                "client_id" to clientId,
                "client_secret" to clientSecret,
                "refresh_token" to refreshToken,
                "grant_type" to "refresh_token",
            ).joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            val response = postForm("https://oauth2.googleapis.com/token", body)
            val json = JSONObject(response)
            val newToken = json.optString("access_token").takeIf { it.isNotBlank() }
                ?: return null
            val expiresIn = json.optLong("expires_in", 3600L)
            preferences.setGoogleAccessToken(
                newToken,
                System.currentTimeMillis() / 1000 + expiresIn,
            )
            newToken
        } catch (e: Exception) {
            Timber.w(e, "Google token refresh failed")
            null
        }
    }

    /** Exchanges a one-time server auth code for tokens (offline access). */
    private suspend fun exchangeAuthCode(code: String): String? {
        val clientId = BuildConfig.GOOGLE_OAUTH_WEB_CLIENT_ID
        val clientSecret = BuildConfig.GOOGLE_OAUTH_WEB_CLIENT_SECRET
        if (clientId.isBlank() || clientSecret.isBlank()) return null
        return try {
            val body = listOf(
                "client_id" to clientId,
                "client_secret" to clientSecret,
                "code" to code,
                "grant_type" to "authorization_code",
                "redirect_uri" to "",
            ).joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
            }
            val json = JSONObject(postForm("https://oauth2.googleapis.com/token", body))
            json.optString("refresh_token").takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Timber.w(e, "Google auth-code exchange failed")
            null
        }
    }

    private fun postForm(url: String, body: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.readText().orEmpty()
            if (code !in 200..299) throw java.io.IOException("HTTP $code: ${text.take(300)}")
            return text
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun <T> Task<T>.await(): T? = suspendCancellableCoroutine { cont ->
        addOnCompleteListener { task ->
            if (!cont.isActive) return@addOnCompleteListener
            if (task.isSuccessful) {
                cont.resume(task.result)
            } else {
                Timber.w(task.exception, "Google authorization task failed")
                cont.resume(null)
            }
        }
    }

    /** Best-effort email extraction from the id_token JWT inside token params. */
    private fun extractEmail(params: Bundle): String? {
        val idToken = params.getString("id_token") ?: return null
        return try {
            val parts = idToken.split(".")
            if (parts.size < 2) return null
            val payload = String(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP))
            JSONObject(payload).optString("email").takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            Timber.d(e, "Could not decode id_token email")
            null
        }
    }

    companion object {
        /** Refresh this far ahead of the recorded expiry. */
        private const val TOKEN_EXPIRY_SKEW_SEC = 120L

        val SCOPES: Array<Scope> = arrayOf(
            Scope("https://www.googleapis.com/auth/calendar"),
            Scope("https://www.googleapis.com/auth/gmail.modify"),
            Scope("https://www.googleapis.com/auth/documents"),
            Scope("https://www.googleapis.com/auth/spreadsheets"),
            Scope("https://www.googleapis.com/auth/presentations"),
            Scope("https://www.googleapis.com/auth/youtube.readonly"),
        )
    }
}
