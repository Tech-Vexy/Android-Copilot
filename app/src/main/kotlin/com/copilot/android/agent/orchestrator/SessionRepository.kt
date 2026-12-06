package com.copilot.android.agent.orchestrator

import android.content.Context
import com.copilot.android.core.ChatMessage
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists conversation session history to a local JSON file.
 *
 * Despite the legacy name this is intentionally file-backed, not Room-backed:
 * sessions are append-mostly blobs that are cheap to rewrite wholesale and do
 * not need relational queries. Renamed from `RoomSessionRepository` to stop
 * implying a Room dependency that does not exist.
 */
@Singleton
class SessionRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val sessionsDir = File(context.filesDir, "sessions").also { it.mkdirs() }

    /** Session ids are internally generated UUIDs; sanitize anyway so a
     *  hostile value can never escape [sessionsDir]. */
    private fun sessionFile(sessionId: String): File =
        File(sessionsDir, "${sessionId.takeWhile { it.isLetterOrDigit() || it == '-' }}.json")

    suspend fun saveSession(sessionId: String, messages: List<ChatMessage>) = withContext(Dispatchers.IO) {
        try {
            val json = JSONArray()
            messages.forEach { msg ->
                json.put(JSONObject().apply {
                    put("id", msg.id)
                    put("text", msg.text)
                    put("fromUser", msg.fromUser)
                    put("timestamp", msg.timestamp)
                })
            }
            sessionFile(sessionId).writeText(json.toString())
            pruneOldSessions()
        } catch (e: Exception) {
            Timber.e(e, "Failed to save session %s", sessionId)
        }
    }

    /** Keeps only the [MAX_SESSION_FILES] most recently modified session files. */
    private fun pruneOldSessions() {
        val files = sessionsDir.listFiles { f -> f.extension == "json" } ?: return
        if (files.size <= MAX_SESSION_FILES) return
        files.sortedByDescending { it.lastModified() }
            .drop(MAX_SESSION_FILES)
            .forEach { file ->
                if (file.delete()) Timber.d("Pruned old session file %s", file.name)
            }
    }

    suspend fun loadSession(sessionId: String): List<ChatMessage> = withContext(Dispatchers.IO) {
        try {
            val file = sessionFile(sessionId)
            if (!file.exists()) return@withContext emptyList()
            val json = JSONArray(file.readText())
            (0 until json.length()).map { i ->
                val obj = json.getJSONObject(i)
                ChatMessage(
                    id = obj.getString("id"),
                    text = obj.getString("text"),
                    fromUser = obj.getBoolean("fromUser"),
                    timestamp = obj.getLong("timestamp"),
                )
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to load session %s", sessionId)
            emptyList()
        }
    }

    suspend fun deleteSession(sessionId: String) = withContext(Dispatchers.IO) {
        sessionFile(sessionId).delete()
    }

    /** Deletes every persisted session file (privacy wipe). */
    suspend fun deleteAllSessions() = withContext(Dispatchers.IO) {
        sessionsDir.listFiles()?.forEach { it.delete() }
    }

    private companion object {
        const val MAX_SESSION_FILES = 30
    }
}
