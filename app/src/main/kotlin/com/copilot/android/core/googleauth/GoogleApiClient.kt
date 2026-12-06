package com.copilot.android.core.googleauth

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Error surfaced by [GoogleApiClient] for non-2xx responses or auth failures. */
class GoogleApiException(
    val httpStatus: Int,
    message: String,
) : Exception(message)

/**
 * Minimal authenticated REST client for Google APIs.
 *
 * Every call resolves a fresh access token through [GoogleAuthManager] (which
 * transparently refreshes when expired) and speaks plain HTTPS + org.json —
 * no heavyweight API client dependencies.
 */
class GoogleApiClient(private val authManager: GoogleAuthManager) {

    /** True when a Google account is connected and a token can be obtained. */
    suspend fun isReady(): Boolean = authManager.accessToken() != null

    suspend fun getJson(url: String): JSONObject = request("GET", url, null)?.let { JSONObject(it) }
        ?: throw GoogleApiException(0, "Empty response")

    suspend fun getJsonArray(url: String): JSONArray =
        request("GET", url, null)?.let { JSONArray(it) }
            ?: throw GoogleApiException(0, "Empty response")

    suspend fun postJson(url: String, body: JSONObject): JSONObject =
        JSONObject(request("POST", url, body.toString()) ?: "{}")

    suspend fun patchJson(url: String, body: JSONObject): JSONObject =
        JSONObject(request("PATCH", url, body.toString()) ?: "{}")

    suspend fun putJson(url: String, body: JSONObject): JSONObject =
        JSONObject(request("PUT", url, body.toString()) ?: "{}")

    suspend fun delete(url: String) {
        request("DELETE", url, null)
    }

    /** Returns the raw response body for non-JSON endpoints (e.g. Docs export). */
    suspend fun getText(url: String): String = request("GET", url, null) ?: ""

    private suspend fun request(method: String, url: String, jsonBody: String?): String =
        withContext(Dispatchers.IO) {
            val token = authManager.accessToken()
                ?: throw GoogleApiException(401, "Google account is not connected — connect it in Settings")

            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = 20_000
                readTimeout = 30_000
                setRequestProperty("Authorization", "Bearer $token")
                setRequestProperty("Accept", "application/json")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
            }
            try {
                if (jsonBody != null) {
                    conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val text = stream?.bufferedReader()?.readText().orEmpty()
                if (code !in 200..299) {
                    val detail = runCatching { JSONObject(text).optString("error") }.getOrDefault("")
                    Timber.w("Google API %s %s -> %d %s", method, url, code, detail.take(200))
                    throw GoogleApiException(code, apiErrorMessage(code, detail.ifBlank { text.take(200) }))
                }
                text
            } finally {
                conn.disconnect()
            }
        }

    private fun apiErrorMessage(code: Int, detail: String): String = when (code) {
        401 -> "Google authorization expired — reconnect the account in Settings"
        403 -> "Google API access denied ($detail). Check that the API is enabled and scopes were granted."
        404 -> "Not found ($detail)"
        429 -> "Google API rate limit hit — try again shortly"
        else -> "Google API error $code: $detail"
    }

    companion object {
        fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
    }
}
