package com.copilot.android.core.googleauth

import android.app.Activity
import android.app.PendingIntent
import com.copilot.android.BuildConfig
import com.copilot.android.data.prefs.CopilotPreferences
import com.google.android.gms.auth.api.identity.AuthorizationClient
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import kotlinx.coroutines.withContext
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

    private val authorizationClient by lazy { Identity.getAuthorizationClient(context) }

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
            .setRequestedScopes(SCOPES.toList())
        val webClientId = BuildConfig.GOOGLE_OAUTH_WEB_CLIENT_ID
        if (webClientId.isNotBlank()) {
            // Offline access yields a serverAuthCode we exchange for a
            // refresh token; forceCodeForRefreshToken guarantees one is issued.
            builder.requestOfflineAccess(webClientId, true)
        }
        return builder.build()
    }

    /**
     * Runs the interactive consent flow. Must be called with a foreground
     * [Activity] — typically from the Settings screen.
     */
    suspend fun connect(activity: Activity): ConnectResult {
        val first = try {
            authorizationClient.authorize(authRequest()).await()
        } catch (e: Exception) {
            Timber.w(e, "Google authorize() failed")
            return ConnectResult.Error(e.message ?: "authorization request failed")
        } ?: return ConnectResult.Error("Google sign-in was cancelled or failed")

        // When consent is still required the result carries a PendingIntent
        // that must be launched; the final tokens arrive in its result intent.
        val pendingIntent = first.pendingIntent
        val result = if (first.accessToken.isNullOrBlank() && pendingIntent != null) {
            resolvePendingIntent(activity, pendingIntent)
                ?: return ConnectResult.Cancelled
        } else {
            first
        }
        return handleResult(result)
    }

    private suspend fun handleResult(result: AuthorizationResult): ConnectResult {
        val accessToken = result.accessToken
        if (accessToken.isNullOrBlank()) {
            return ConnectResult.Error("Google did not return an access token")
        }
        val refreshToken = result.serverAuthCode?.let { exchangeAuthCode(it) }
        val email = runCatching { result.toGoogleSignInAccount()?.email }.getOrNull()

        preferences.setGoogleAccount(
            email = email ?: "connected",
            accessToken = accessToken,
            refreshToken = refreshToken,
            // The identity API does not report expiry; assume ~1h and let the
            // refresh path kick in early via TOKEN_EXPIRY_SKEW_SEC.
            tokenExpiryEpochSec = System.currentTimeMillis() / 1000 + 3_500L,
        )
        return ConnectResult.Success(email)
    }

    /**
     * Launches the consent [PendingIntent] through the activity result
     * registry and awaits the resolved [AuthorizationResult]. Returns null
     * when the user cancels or the activity cannot host the launcher.
     */
    private suspend fun resolvePendingIntent(
        activity: Activity,
        pendingIntent: PendingIntent,
    ): AuthorizationResult? {
        val component = activity as? ComponentActivity
            ?: run {
                Timber.w("Google connect requires a ComponentActivity")
                return null
            }
        return suspendCancellableCoroutine { cont ->
            val key = "google_auth_${System.nanoTime()}"
            lateinit var launcher: ActivityResultLauncher<IntentSenderRequest>
            try {
                launcher = component.activityResultRegistry.register(
                    key,
                    ActivityResultContracts.StartIntentSenderForResult(),
                ) { activityResult ->
                    launcher.unregister()
                    if (!cont.isActive) return@register
                    val data = activityResult.data
                    if (activityResult.resultCode != Activity.RESULT_OK || data == null) {
                        cont.resume(null)
                        return@register
                    }
                    val authResult = try {
                        authorizationClient.getAuthorizationResultFromIntent(data)
                    } catch (e: Exception) {
                        Timber.w(e, "Failed to parse Google auth result intent")
                        null
                    }
                    cont.resume(authResult)
                }
            } catch (e: Exception) {
                Timber.w(e, "Could not register Google auth launcher")
                cont.resume(null)
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation { runCatching { launcher.unregister() } }
            launcher.launch(
                IntentSenderRequest.Builder(pendingIntent.intentSender).build(),
            )
        }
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
            val response = withContext(Dispatchers.IO) {
                postForm("https://oauth2.googleapis.com/token", body)
            }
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
            val json = JSONObject(
                withContext(Dispatchers.IO) {
                    postForm("https://oauth2.googleapis.com/token", body)
                },
            )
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

    companion object {
        /** Refresh this far ahead of the recorded expiry. */
        private const val TOKEN_EXPIRY_SKEW_SEC = 120L

        val SCOPES: Array<Scope> = arrayOf(
            Scope("openid"),
            Scope("https://www.googleapis.com/auth/userinfo.email"),
            Scope("https://www.googleapis.com/auth/calendar"),
            Scope("https://www.googleapis.com/auth/gmail.modify"),
            Scope("https://www.googleapis.com/auth/documents"),
            Scope("https://www.googleapis.com/auth/spreadsheets"),
            Scope("https://www.googleapis.com/auth/presentations"),
            Scope("https://www.googleapis.com/auth/youtube.readonly"),
        )
    }
}
