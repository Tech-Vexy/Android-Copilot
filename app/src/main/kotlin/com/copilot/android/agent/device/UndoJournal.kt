package com.copilot.android.agent.device

import java.util.ArrayDeque
import java.util.UUID

/**
 * In-memory undo journal for reversible device actions.
 *
 * Borrowed from PC Assistant's undo journal concept, adapted to Android Copilot's
 * suspendable [ActionResult] tool API. Entries live for the current process only;
 * durable undo would require a Room audit table.
 */
object UndoJournal {

    data class Entry(
        val id: String = UUID.randomUUID().toString(),
        val toolName: String,
        val description: String,
        val createdAt: Long = System.currentTimeMillis(),
        val restore: suspend () -> ActionResult,
    )

    private const val MAX_ENTRIES = 20
    private val entries = ArrayDeque<Entry>()

    @Synchronized
    fun record(entry: Entry) {
        entries.addFirst(entry)
        while (entries.size > MAX_ENTRIES) {
            entries.removeLast()
        }
    }

    @Synchronized
    fun pendingCount(): Int = entries.size

    @Synchronized
    fun clear() {
        entries.clear()
    }

    /** Removes and runs the most recent undoable action. */
    suspend fun undoLast(): ActionResult {
        val entry = synchronized(this) {
            if (entries.isEmpty()) null else entries.removeFirst()
        } ?: return ActionResult.Failure("Nothing to undo")

        return try {
            val result = entry.restore()
            if (result is ActionResult.Success) {
                ActionResult.Success("Undo complete: ${entry.description}")
            } else {
                result
            }
        } catch (e: Exception) {
            ActionResult.Failure("Undo failed for ${entry.toolName}: ${e.message}", e)
        }
    }
}
