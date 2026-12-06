package com.copilot.android.agent.google

import android.util.Base64
import com.copilot.android.core.googleauth.GoogleApiClient
import com.copilot.android.core.googleauth.GoogleAuthManager
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Google Workspace tools for the assistant — the Android equivalent of the
 * ADK Google Apps toolsets (Calendar, Gmail, Docs, Sheets, Slides, YouTube).
 *
 * Each method maps to one agent-facing tool and returns a compact text
 * summary suitable for feeding back into the observe–act loop. All calls go
 * through [GoogleApiClient], which handles OAuth token refresh; when no
 * account is connected every method returns a "connect in Settings" hint.
 */
@Singleton
class GoogleWorkspaceAgent @Inject constructor(
    @ApplicationContext private val context: android.content.Context,
    authManager: GoogleAuthManager,
) {
    private val api = GoogleApiClient(authManager)
    private val authManagerRef = authManager

    private suspend fun requireAuth(): String? =
        if (api.isReady()) null else NOT_CONNECTED

    // ------------------------------------------------------------------
    // Google Account
    // ------------------------------------------------------------------

    suspend fun authStatus(): String {
        val status = authManagerRef.status()
        return if (status.connected) {
            buildString {
                append("Google account connected")
                status.email?.let { append(" as $it") }
                append(". Workspace tools available: Calendar, Gmail, Docs, Sheets, Slides, YouTube.")
                if (!status.hasRefreshToken) {
                    append(" Note: no refresh token stored — the session may expire; reconnect in Settings if tools start failing.")
                }
            }
        } else {
            NOT_CONNECTED
        }
    }

    suspend fun disconnect(): String {
        authManagerRef.disconnect()
        return "Google account disconnected. Workspace tools are now unavailable."
    }

    // ------------------------------------------------------------------
    // Calendar
    // ------------------------------------------------------------------

    suspend fun calendarListEvents(
        timeMin: String?,
        timeMax: String?,
        maxResults: Int?,
    ): String {
        requireAuth()?.let { return it }
        return try {
            val params = mutableListOf(
                "timeMin" to (timeMin ?: rfc3339(Date())),
                "singleEvents" to "true",
                "orderBy" to "startTime",
                "maxResults" to (maxResults?.coerceIn(1, 50) ?: 10).toString(),
            )
            timeMax?.let { params += "timeMax" to it }
            val url = "https://www.googleapis.com/calendar/v3/calendars/primary/events?" +
                params.joinToString("&") { (k, v) -> "${GoogleApiClient.enc(k)}=${GoogleApiClient.enc(v)}" }
            val items = api.getJson(url).optJSONArray("items") ?: JSONArray()
            if (items.length() == 0) return "No calendar events found in that window."
            buildString {
                append("${items.length()} event(s):\n")
                for (i in 0 until items.length()) {
                    val ev = items.getJSONObject(i)
                    val start = ev.optJSONObject("start")?.let {
                        it.optString("dateTime").ifBlank { it.optString("date") }
                    } ?: "?"
                    append("- ${ev.optString("summary", "(no title)")} — $start")
                    ev.optString("id").takeIf { it.isNotBlank() }?.let { append(" [id=$it]") }
                    ev.optString("location").takeIf { it.isNotBlank() }?.let { append(" @ $it") }
                    append('\n')
                }
            }.trim()
        } catch (e: Exception) {
            apiError(e)
        }
    }

    suspend fun calendarCreateEvent(
        summary: String,
        start: String,
        end: String,
        description: String?,
        location: String?,
    ): String {
        requireAuth()?.let { return it }
        if (summary.isBlank() || start.isBlank() || end.isBlank()) {
            return "Missing required fields: summary, start and end (ISO 8601 datetimes)."
        }
        return try {
            val body = JSONObject()
                .put("summary", summary)
                .put("start", JSONObject().put("dateTime", start))
                .put("end", JSONObject().put("dateTime", end))
            description?.takeIf { it.isNotBlank() }?.let { body.put("description", it) }
            location?.takeIf { it.isNotBlank() }?.let { body.put("location", it) }
            val ev = api.postJson(
                "https://www.googleapis.com/calendar/v3/calendars/primary/events",
                body,
            )
            val createdStart = ev.optJSONObject("start")?.let {
                it.optString("dateTime").ifBlank { it.optString("date") }
            }.orEmpty().ifBlank { start }
            val createdEnd = ev.optJSONObject("end")?.let {
                it.optString("dateTime").ifBlank { it.optString("date") }
            }.orEmpty().ifBlank { end }
            "Event created: '${ev.optString("summary")}' ($createdStart → $createdEnd)." +
                " Link: ${ev.optString("htmlLink")}"
        } catch (e: Exception) {
            apiError(e)
        }
    }

    suspend fun calendarDeleteEvent(eventId: String): String {
        requireAuth()?.let { return it }
        if (eventId.isBlank()) return "Missing eventId — list events first to get one."
        return try {
            api.delete(
                "https://www.googleapis.com/calendar/v3/calendars/primary/events/${GoogleApiClient.enc(eventId)}",
            )
            "Calendar event deleted."
        } catch (e: Exception) {
            apiError(e)
        }
    }

    // ------------------------------------------------------------------
    // Gmail
    // ------------------------------------------------------------------

    suspend fun gmailSearch(query: String, maxResults: Int?): String {
        requireAuth()?.let { return it }
        if (query.isBlank()) return "Missing Gmail search query."
        return try {
            val url = "https://gmail.googleapis.com/gmail/v1/users/me/messages?" +
                "q=${GoogleApiClient.enc(query)}" +
                "&maxResults=${maxResults?.coerceIn(1, 25) ?: 10}" +
                "&format=metadata" +
                "&metadataHeaders=Subject&metadataHeaders=From&metadataHeaders=Date"
            val messages = api.getJson(url).optJSONArray("messages") ?: JSONArray()
            if (messages.length() == 0) return "No Gmail messages matched '$query'."
            buildString {
                append("${messages.length()} message(s):\n")
                for (i in 0 until messages.length()) {
                    val meta = messages.getJSONObject(i)
                    val headers = meta.optJSONObject("payload")?.optJSONArray("headers") ?: JSONArray()
                    fun header(name: String): String {
                        for (h in 0 until headers.length()) {
                            val o = headers.getJSONObject(h)
                            if (o.optString("name").equals(name, true)) return o.optString("value")
                        }
                        return ""
                    }
                    append("- ${header("Subject").ifBlank { "(no subject)" }}")
                    append(" | from ${header("From")}")
                    append(" | ${header("Date")}")
                    append(" [id=${meta.optString("id")}]")
                    meta.optString("snippet").takeIf { it.isNotBlank() }
                        ?.let { append("\n  ${it.take(160)}") }
                    append('\n')
                }
            }.trim()
        } catch (e: Exception) {
            apiError(e)
        }
    }

    suspend fun gmailReadMessage(messageId: String): String {
        requireAuth()?.let { return it }
        if (messageId.isBlank()) return "Missing messageId — search Gmail first to get one."
        return try {
            val msg = api.getJson(
                "https://gmail.googleapis.com/gmail/v1/users/me/messages/${GoogleApiClient.enc(messageId)}?format=full",
            )
            val payload = msg.optJSONObject("payload") ?: JSONObject()
            val headers = payload.optJSONArray("headers") ?: JSONArray()
            fun header(name: String): String {
                for (h in 0 until headers.length()) {
                    val o = headers.getJSONObject(h)
                    if (o.optString("name").equals(name, true)) return o.optString("value")
                }
                return ""
            }
            val body = extractGmailText(payload)
            buildString {
                appendLine("From: ${header("From")}")
                appendLine("To: ${header("To")}")
                appendLine("Subject: ${header("Subject")}")
                appendLine("Date: ${header("Date")}")
                appendLine()
                append(body.ifBlank { msg.optString("snippet") })
            }.trim().take(8000)
        } catch (e: Exception) {
            apiError(e)
        }
    }

    suspend fun gmailSendMessage(to: String, subject: String, body: String): String {
        requireAuth()?.let { return it }
        if (to.isBlank() || subject.isBlank() || body.isBlank()) {
            return "Missing required fields: to, subject and body."
        }
        return try {
            val raw = buildString {
                append("To: $to\r\n")
                append("Subject: $subject\r\n")
                append("MIME-Version: 1.0\r\n")
                append("Content-Type: text/plain; charset=UTF-8\r\n")
                append("\r\n")
                append(body)
            }
            val encoded = Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.URL_SAFE or Base64.NO_WRAP)
            val sent = api.postJson(
                "https://gmail.googleapis.com/gmail/v1/users/me/messages/send",
                JSONObject().put("raw", encoded),
            )
            "Email sent to $to — '${subject}' [id=${sent.optString("id")}]."
        } catch (e: Exception) {
            apiError(e)
        }
    }

    // ------------------------------------------------------------------
    // Docs
    // ------------------------------------------------------------------

    suspend fun docsCreate(title: String): String {
        requireAuth()?.let { return it }
        if (title.isBlank()) return "Missing document title."
        return try {
            val doc = api.postJson(
                "https://docs.googleapis.com/v1/documents",
                JSONObject().put("title", title),
            )
            "Document created: '${doc.optString("title")}' — ${doc.optString("documentId")} " +
                "(${doc.optString("documentId").let { "https://docs.google.com/document/d/$it/edit" }})"
        } catch (e: Exception) {
            apiError(e)
        }
    }

    suspend fun docsRead(documentId: String): String {
        requireAuth()?.let { return it }
        if (documentId.isBlank()) return "Missing documentId."
        return try {
            val doc = api.getJson(
                "https://docs.googleapis.com/v1/documents/${GoogleApiClient.enc(documentId)}",
            )
            val text = extractDocsText(doc.optJSONObject("body"))
            "Document '${doc.optString("title")}' (${doc.optString("documentId")}):\n\n" +
                text.take(12000)
        } catch (e: Exception) {
            apiError(e)
        }
    }

    // ------------------------------------------------------------------
    // Sheets
    // ------------------------------------------------------------------

    suspend fun sheetsRead(spreadsheetId: String, range: String): String {
        requireAuth()?.let { return it }
        if (spreadsheetId.isBlank()) return "Missing spreadsheetId."
        return try {
            val safeRange = range.ifBlank { "A1:Z100" }
            val data = api.getJson(
                "https://sheets.googleapis.com/v4/spreadsheets/${GoogleApiClient.enc(spreadsheetId)}" +
                    "/values/${GoogleApiClient.enc(safeRange)}",
            )
            val values = data.optJSONArray("values") ?: JSONArray()
            if (values.length() == 0) return "No data in range $safeRange."
            buildString {
                append("Range $safeRange (${values.length()} rows):\n")
                for (i in 0 until values.length()) {
                    val row = values.optJSONArray(i) ?: JSONArray()
                    val cells = (0 until row.length()).joinToString(" | ") { row.optString(it) }
                    append("$cells\n")
                }
            }.trim().take(8000)
        } catch (e: Exception) {
            apiError(e)
        }
    }

    suspend fun sheetsAppend(spreadsheetId: String, range: String, valuesJson: String): String {
        requireAuth()?.let { return it }
        if (spreadsheetId.isBlank()) return "Missing spreadsheetId."
        val values = parseSheetValues(valuesJson)
        if (values.length() == 0) return "Could not parse values — pass a JSON array of rows."
        return try {
            val target = range.ifBlank { "A1" }
            val url = "https://sheets.googleapis.com/v4/spreadsheets/${GoogleApiClient.enc(spreadsheetId)}" +
                "/values/${GoogleApiClient.enc(target)}:append" +
                "?valueInputOption=USER_ENTERED&insertDataOption=INSERT_ROWS"
            val result = api.postJson(url, JSONObject().put("values", values))
            val updated = result.optJSONObject("updates")
            "Appended ${updated?.optInt("updatedRows") ?: values.length()} row(s) to the sheet."
        } catch (e: Exception) {
            apiError(e)
        }
    }

    // ------------------------------------------------------------------
    // Slides
    // ------------------------------------------------------------------

    suspend fun slidesCreate(title: String): String {
        requireAuth()?.let { return it }
        if (title.isBlank()) return "Missing presentation title."
        return try {
            val pres = api.postJson(
                "https://slides.googleapis.com/v1/presentations",
                JSONObject().put("title", title),
            )
            val id = pres.optString("presentationId")
            "Presentation created: '${pres.optString("title")}' — $id " +
                "(https://docs.google.com/presentation/d/$id/edit)"
        } catch (e: Exception) {
            apiError(e)
        }
    }

    // ------------------------------------------------------------------
    // YouTube
    // ------------------------------------------------------------------

    suspend fun youtubeSearch(query: String, maxResults: Int?): String {
        requireAuth()?.let { return it }
        if (query.isBlank()) return "Missing YouTube search query."
        return try {
            val url = "https://www.googleapis.com/youtube/v3/search?" +
                "part=snippet&type=video" +
                "&q=${GoogleApiClient.enc(query)}" +
                "&maxResults=${maxResults?.coerceIn(1, 15) ?: 5}"
            val items = api.getJson(url).optJSONArray("items") ?: JSONArray()
            if (items.length() == 0) return "No YouTube videos found for '$query'."
            buildString {
                append("${items.length()} video(s):\n")
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    val id = item.optJSONObject("id")?.optString("videoId").orEmpty()
                    val snippet = item.optJSONObject("snippet") ?: JSONObject()
                    append("- ${snippet.optString("title")}")
                    append(" — ${snippet.optString("channelTitle")}")
                    snippet.optJSONArray("thumbnails")?.let { thumbs ->
                        // no-op; thumbnails not needed in text output
                    }
                    if (id.isNotBlank()) append(" (https://youtu.be/$id)")
                    snippet.optString("description").take(140).takeIf { it.isNotBlank() }
                        ?.let { append("\n  ${it.replace('\n', ' ')}") }
                    append('\n')
                }
            }.trim()
        } catch (e: Exception) {
            apiError(e)
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private fun apiError(e: Exception): String = when (e) {
        is com.copilot.android.core.googleauth.GoogleApiException ->
            "Google API error (${e.httpStatus}): ${e.message}"
        else -> "Google request failed: ${e.message}"
    }

    /** Recursively collects textRun content from a Docs structural element tree. */
    private fun extractDocsText(element: JSONObject?): String {
        if (element == null) return ""
        val sb = StringBuilder()
        fun walk(node: Any?) {
            when (node) {
                is JSONObject -> {
                    node.optJSONObject("textRun")?.optString("content")?.let { sb.append(it) }
                    node.optJSONObject("autoText")?.let { }
                    for (key in node.keys()) {
                        if (key == "textRun") continue
                        walk(node.opt(key))
                    }
                }
                is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i))
            }
        }
        walk(element)
        return sb.toString().trim()
    }

    /** Finds the best text/plain body inside a Gmail message payload. */
    private fun extractGmailText(payload: JSONObject): String {
        // Direct body first
        payload.optJSONObject("body")?.optString("data")
            ?.takeIf { it.isNotBlank() }
            ?.let { return base64UrlDecode(it).take(8000) }
        // Recurse into multipart parts
        payload.optJSONArray("parts")?.let { parts ->
            var fallback = ""
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                val mime = part.optString("mimeType")
                val text = extractGmailText(part)
                if (mime == "text/plain" && text.isNotBlank()) return text.take(8000)
                if (fallback.isBlank() && text.isNotBlank()) fallback = text
            }
            if (fallback.isNotBlank()) return fallback.take(8000)
        }
        return ""
    }

    private fun base64UrlDecode(data: String): String = try {
        String(Base64.decode(data, Base64.URL_SAFE or Base64.NO_WRAP), Charsets.UTF_8)
    } catch (e: Exception) {
        Timber.d(e, "Gmail body decode failed")
        ""
    }

    /** Parses sheet values: JSON array-of-arrays preferred; '|'/',' rows as fallback. */
    private fun parseSheetValues(raw: String): JSONArray {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[")) {
            return runCatching { JSONArray(trimmed) }.getOrElse { JSONArray() }
        }
        val rows = JSONArray()
        trimmed.lines().filter { it.isNotBlank() }.forEach { line ->
            val cells = JSONArray()
            line.split('|', ',', ';').map { it.trim() }.filter { it.isNotEmpty() }
                .forEach { cells.put(it) }
            if (cells.length() > 0) rows.put(cells)
        }
        return rows
    }

    private fun rfc3339(date: Date): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(date)

    private companion object {
        const val NOT_CONNECTED =
            "Google account is not connected. Ask the user to connect it in Settings " +
                "(Integrations section) before using Calendar, Gmail, Docs, Sheets, Slides or YouTube tools."
    }
}
