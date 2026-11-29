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
 * In a full ADK 1.0 integration this would use the Room-backed
 * [SessionService] provided by the ADK Android artifact. The file-based
 * approach here is a lightweight alternative that keeps ADK as the
 * agent orchestration layer while keeping session storage simple and
 * easy to test without the full ADK runtime.
 */
@Singleton
class RoomSessionRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val sessionsDir = File(context.filesDir, "sessions").also { it.mkdirs() }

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
            File(sessionsDir, "$sessionId.json").writeText(json.toString())
        } catch (e: Exception) {
            Timber.e(e, "Failed to save session %s", sessionId)
        }
    }

    suspend fun loadSession(sessionId: String): List<ChatMessage> = withContext(Dispatchers.IO) {
        try {
            val file = File(sessionsDir, "$sessionId.json")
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
        File(sessionsDir, "$sessionId.json").delete()
    }
}
