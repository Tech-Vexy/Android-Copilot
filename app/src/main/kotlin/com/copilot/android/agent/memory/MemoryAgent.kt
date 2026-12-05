package com.copilot.android.agent.memory

import com.copilot.android.core.ChatMessage
import com.copilot.android.core.inference.InferenceEngine
import com.copilot.android.core.inference.InferenceResult
import com.copilot.android.data.db.MemoryDao
import com.copilot.android.data.db.MemoryEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Memory Agent:
 *  - [distilSessionFacts] — after each session, uses the inference engine to extract
 *    durable user facts/preferences as structured key-value pairs
 *  - [getMemoriesForPrompt] — retrieves the top-k memories for system-prompt injection
 *  - CRUD for the "My Profile" screen
 *
 * Storage is Room-backed via [MemoryDao]. AppSearch MemoryService would be the
 * full-ADK approach; the Room DAO keeps the same semantic API with simpler setup.
 */
@Singleton
class MemoryAgent @Inject constructor(
    private val memoryDao: MemoryDao,
    private val inferenceEngine: InferenceEngine,
) {
    @Serializable
    data class DistilledFact(
        val category: String,
        val key: String,
        val value: String,
        val summary: String,
    )

    // -----------------------------------------------------------------------
    // Distillation
    // -----------------------------------------------------------------------

    /**
     * Extracts durable facts from a completed conversation and stores them.
     * Called by [AgentRunner] when a session ends (or every N turns).
     */
    suspend fun distilSessionFacts(messages: List<ChatMessage>, sessionId: String): List<DistilledFact> {
        if (messages.isEmpty()) return emptyList()

        val transcript = messages.joinToString("\n") { msg ->
            val role = if (msg.fromUser) "User" else "Copilot"
            "$role: ${msg.text}"
        }

        val prompt = """
Extract durable user preferences and facts from this conversation.
Format as JSON array: [{"category": "contact_pref|app_pref|general", "key": "snake_case_key", "value": "raw value", "summary": "one-line human-readable summary"}]
Only include facts worth remembering long-term (preferred contact numbers, frequently used apps, explicit preferences like "never call after 10pm").
Return ONLY the JSON array. If nothing worth remembering, return [].

Conversation:
$transcript
""".trimIndent()

        val response = when (val result = inferenceEngine.generateText(
            systemPrompt = "You extract structured facts from conversations. You output only valid JSON arrays.",
            userPrompt = prompt,
        )) {
            is InferenceResult.Complete -> result.fullText
            is InferenceResult.Failure -> {
                Timber.w("Fact distillation failed: %s", result.message)
                return emptyList()
            }
            else -> return emptyList()
        }

        val facts = parseFacts(response) ?: return emptyList()

        // Persist
        facts.forEach { fact ->
            val existing = memoryDao.findByKey(fact.category, fact.key)
            if (existing != null) {
                memoryDao.update(existing.copy(
                    value = fact.value,
                    summary = fact.summary,
                    updatedAt = System.currentTimeMillis(),
                ))
            } else {
                memoryDao.insert(MemoryEntity(
                    id = UUID.randomUUID().toString(),
                    category = fact.category,
                    key = fact.key,
                    value = fact.value,
                    summary = fact.summary,
                    sourceSessionId = sessionId,
                ))
            }
        }
        Timber.i("Distilled %d facts from session %s", facts.size, sessionId)
        return facts
    }

    private fun parseFacts(json: String): List<DistilledFact>? = try {
        // Strip markdown code fences if present
        val cleaned = json
            .replace("```json", "")
            .replace("```", "")
            .trim()
        Json.decodeFromString(ListSerializer(DistilledFact.serializer()), cleaned)
    } catch (e: Exception) {
        Timber.w(e, "Failed to parse distilled facts JSON")
        null
    }

    // -----------------------------------------------------------------------
    // Retrieval for prompt injection
    // -----------------------------------------------------------------------

    suspend fun getMemoriesForPrompt(query: String? = null, topK: Int = 20): List<MemoryEntity> {
        if (query.isNullOrBlank()) return memoryDao.getTopK(topK)
        val matches = memoryDao.search(query, topK)
        return matches.ifEmpty { memoryDao.getTopK(topK) }
    }

    // -----------------------------------------------------------------------
    // Explicit remember / forget (agent tools)
    // -----------------------------------------------------------------------

    /**
     * Stores a user-supplied fact verbatim. The key is derived from the first
     * few significant words so repeat remembers update rather than duplicate.
     */
    suspend fun rememberFact(fact: String, category: String = "general"): String {
        val trimmed = fact.trim()
        if (trimmed.isEmpty()) return "Nothing to remember"
        val key = trimmed.lowercase()
            .split(Regex("\\W+"))
            .filter { it.length > 2 }
            .take(4)
            .joinToString("_")
            .ifBlank { "note_${System.currentTimeMillis()}" }
        val now = System.currentTimeMillis()
        val existing = memoryDao.findByKey(category, key)
        if (existing != null) {
            memoryDao.update(existing.copy(value = trimmed, summary = trimmed.take(140), updatedAt = now))
        } else {
            memoryDao.insert(MemoryEntity(
                id = UUID.randomUUID().toString(),
                category = category,
                key = key,
                value = trimmed,
                summary = trimmed.take(140),
                updatedAt = now,
            ))
        }
        Timber.i("rememberFact stored: %s", key)
        return "Remembered: $trimmed"
    }

    /** Deletes all memories whose summary/value matches [query]. Returns a human summary. */
    suspend fun forgetFacts(query: String): String {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return "Nothing to forget"
        val matches = memoryDao.search(trimmed, 50)
        if (matches.isEmpty()) return "No memories matched '$trimmed'"
        matches.forEach { memoryDao.delete(it) }
        Timber.i("forgetFacts removed %d memories for '%s'", matches.size, trimmed)
        return "Forgot ${matches.size} memor${if (matches.size == 1) "y" else "ies"} matching '$trimmed'"
    }

    // -----------------------------------------------------------------------
    // Profile screen CRUD
    // -----------------------------------------------------------------------

    fun getAllMemories(): Flow<List<MemoryEntity>> = memoryDao.getAllMemories()

    suspend fun updateMemory(entity: MemoryEntity) = memoryDao.update(entity)

    suspend fun deleteMemory(entity: MemoryEntity) = memoryDao.delete(entity)

    suspend fun clearAllMemories() = memoryDao.deleteAll()
}
