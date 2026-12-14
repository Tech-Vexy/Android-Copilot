package com.copilot.android.agent.orchestrator

import androidx.room.withTransaction
import com.copilot.android.core.ChatMessage
import com.copilot.android.data.db.ChatMessageEntity
import com.copilot.android.data.db.ChatSessionEntity
import com.copilot.android.data.db.CopilotDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists conversation session history in Room (`chat_sessions` /
 * `chat_messages`). Sessions are rewritten wholesale on each exchange — the
 * same append-mostly blob pattern the previous JSON-file store used — inside
 * a single transaction so a crash can't leave a session half-written.
 */
@Singleton
class SessionRepository @Inject constructor(
    private val db: CopilotDatabase,
) {
    private val sessionDao get() = db.chatSessionDao()
    private val messageDao get() = db.chatMessageDao()

    suspend fun saveSession(sessionId: String, messages: List<ChatMessage>) = withContext(Dispatchers.IO) {
        try {
            db.withTransaction {
                sessionDao.upsert(
                    ChatSessionEntity(
                        id = sessionId,
                        title = deriveTitle(messages),
                        createdAt = messages.firstOrNull()?.timestamp
                            ?: System.currentTimeMillis(),
                        updatedAt = System.currentTimeMillis(),
                        messageCount = messages.size,
                    )
                )
                messageDao.deleteForSession(sessionId)
                messageDao.insertAll(
                    messages.map { msg ->
                        ChatMessageEntity(
                            sessionId = sessionId,
                            clientId = msg.id,
                            fromUser = msg.fromUser,
                            text = msg.text,
                            timestamp = msg.timestamp,
                        )
                    }
                )
                sessionDao.pruneToLatest(MAX_SESSION_COUNT)
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to save session %s", sessionId)
        }
    }

    suspend fun loadSession(sessionId: String): List<ChatMessage> = withContext(Dispatchers.IO) {
        try {
            messageDao.getForSession(sessionId).map { row ->
                ChatMessage(
                    id = row.clientId,
                    text = row.text,
                    fromUser = row.fromUser,
                    timestamp = row.timestamp,
                )
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to load session %s", sessionId)
            emptyList()
        }
    }

    suspend fun deleteSession(sessionId: String) = withContext(Dispatchers.IO) {
        db.withTransaction {
            messageDao.deleteForSession(sessionId)
            sessionDao.deleteById(sessionId)
        }
    }

    /**
     * One-time import of session history written by the pre-Room JSON-file
     * store (the `sessions` dir under `filesDir`). Imported files are deleted so this
     * is a no-op on subsequent launches; sessions already in Room are kept.
     */
    suspend fun importLegacySessions(legacyDir: File) = withContext(Dispatchers.IO) {
        val files = legacyDir.listFiles { f -> f.extension == "json" } ?: return@withContext
        files.forEach { file ->
            runCatching {
                val sessionId = file.nameWithoutExtension
                if (sessionDao.getById(sessionId) != null) {
                    file.delete()
                    return@runCatching
                }
                val json = JSONArray(file.readText())
                val messages = (0 until json.length()).map { i ->
                    val obj = json.getJSONObject(i)
                    ChatMessage(
                        id = obj.getString("id"),
                        text = obj.getString("text"),
                        fromUser = obj.getBoolean("fromUser"),
                        timestamp = obj.getLong("timestamp"),
                    )
                }
                if (messages.isNotEmpty()) {
                    saveSession(sessionId, messages)
                    Timber.i("Imported legacy session %s (%d messages)", sessionId, messages.size)
                }
                file.delete()
            }.onFailure { Timber.w(it, "Failed to import legacy session file %s", file.name) }
        }
    }

    /** Deletes every persisted session (privacy wipe). */
    suspend fun deleteAllSessions() = withContext(Dispatchers.IO) {
        db.withTransaction {
            messageDao.deleteAll()
            sessionDao.deleteAll()
        }
    }

    private fun deriveTitle(messages: List<ChatMessage>): String {
        val firstUser = messages.firstOrNull { it.fromUser }?.text?.trim()
        return when {
            firstUser.isNullOrEmpty() -> "Chat"
            firstUser.length <= TITLE_MAX_CHARS -> firstUser
            else -> firstUser.take(TITLE_MAX_CHARS - 1) + "…"
        }
    }

    private companion object {
        const val MAX_SESSION_COUNT = 50
        const val TITLE_MAX_CHARS = 48
    }
}
