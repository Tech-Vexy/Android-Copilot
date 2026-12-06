package com.copilot.android.agent.device

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.util.ArrayDeque
import java.util.UUID

/**
 * Undo journal for reversible device actions.
 *
 * Entries are stored as *replayable specs* — a tool name plus string args —
 * rather than closures, so the journal survives process death: specs are
 * persisted to `filesDir/undo_journal.json` and rehydrated on app start.
 * [undoLast] replays the newest spec through [restoreHandler], which the
 * [DeviceActionExecutor] registers at construction.
 */
object UndoJournal {

    data class Entry(
        val id: String = UUID.randomUUID().toString(),
        val toolName: String,
        val description: String,
        val createdAt: Long = System.currentTimeMillis(),
        /** Tool to re-invoke to restore prior state, e.g. "setBrightness". */
        val restoreTool: String? = null,
        val restoreArgs: Map<String, String> = emptyMap(),
    )

    private const val MAX_ENTRIES = 20
    private const val STORE_FILE = "undo_journal.json"

    private val entries = ArrayDeque<Entry>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var journalFile: File? = null

    /**
     * Replays a persisted undo spec. Registered by [DeviceActionExecutor];
     * must call the underlying tool with undo-recording disabled.
     */
    @Volatile
    var restoreHandler: (suspend (String, Map<String, String>) -> ActionResult)? = null

    /** Call once at app start so the journal can persist and reload. */
    fun attach(context: Context) {
        journalFile = File(context.filesDir, STORE_FILE)
        loadPersisted()
    }

    @Synchronized
    fun record(entry: Entry) {
        entries.addFirst(entry)
        while (entries.size > MAX_ENTRIES) {
            entries.removeLast()
        }
        persist()
    }

    @Synchronized
    fun pendingCount(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
        persist()
    }

    /** Removes and replays the most recent undoable action. */
    suspend fun undoLast(): ActionResult {
        val entry = synchronized(this) {
            if (entries.isEmpty()) null else entries.removeFirst()
        } ?: return ActionResult.Failure("Nothing to undo")

        persist()
        val tool = entry.restoreTool
        val handler = restoreHandler
        return if (tool != null && handler != null) {
            try {
                val result = handler(tool, entry.restoreArgs)
                if (result is ActionResult.Success) {
                    ActionResult.Success("Undo complete: ${entry.description}")
                } else {
                    result
                }
            } catch (e: Exception) {
                ActionResult.Failure("Undo failed for ${entry.toolName}: ${e.message}", e)
            }
        } else {
            ActionResult.Failure("Cannot undo '${entry.description}' — restore path unavailable")
        }
    }

    // -----------------------------------------------------------------------
    // Persistence
    // -----------------------------------------------------------------------

    private fun persist() {
        val file = journalFile ?: return
        val snapshot = synchronized(this) { entries.toList() }
        scope.launch {
            runCatching {
                val json = JSONArray()
                snapshot.forEach { entry ->
                    json.put(JSONObject().apply {
                        put("toolName", entry.toolName)
                        put("description", entry.description)
                        put("createdAt", entry.createdAt)
                        put("restoreTool", entry.restoreTool)
                        put("restoreArgs", JSONObject(entry.restoreArgs))
                    })
                }
                file.writeText(json.toString())
            }.onFailure { Timber.w(it, "Failed to persist undo journal") }
        }
    }

    @Synchronized
    private fun loadPersisted() {
        val file = journalFile ?: return
        runCatching {
            if (!file.exists()) return
            val json = JSONArray(file.readText())
            val loaded = (0 until json.length()).mapNotNull { i ->
                val obj = json.optJSONObject(i) ?: return@mapNotNull null
                val tool = obj.optString("restoreTool").takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val argsObj = obj.optJSONObject("restoreArgs") ?: JSONObject()
                val args = argsObj.keys().asSequence().associateWith { argsObj.getString(it) }
                Entry(
                    toolName = obj.optString("toolName"),
                    description = obj.optString("description"),
                    createdAt = obj.optLong("createdAt", System.currentTimeMillis()),
                    restoreTool = tool,
                    restoreArgs = args,
                )
            }
            entries.clear()
            entries.addAll(loaded.take(MAX_ENTRIES))
            Timber.i("Loaded %d persisted undo entries", entries.size)
        }.onFailure { Timber.w(it, "Failed to load undo journal") }
    }
}
