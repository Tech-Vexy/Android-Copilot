package com.copilot.android.agent.device

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class UndoJournalTest {

    @Before
    fun reset() {
        UndoJournal.clear()
    }

    @Test
    fun `undoLast returns failure when empty`() = runTest {
        val result = UndoJournal.undoLast()
        assertTrue(result is ActionResult.Failure)
        assertEquals("Nothing to undo", (result as ActionResult.Failure).message)
    }

    @Test
    fun `undoLast replays most recent restore spec`() = runTest {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        UndoJournal.restoreHandler = { tool, args ->
            calls += tool to args
            ActionResult.Success("restored")
        }

        UndoJournal.record(
            UndoJournal.Entry(
                toolName = "setVolume",
                description = "first",
                restoreTool = "setVolume",
                restoreArgs = mapOf("level" to "40"),
            )
        )
        UndoJournal.record(
            UndoJournal.Entry(
                toolName = "setBrightness",
                description = "second",
                restoreTool = "setBrightness",
                restoreArgs = mapOf("level" to "80"),
            )
        )

        val result = UndoJournal.undoLast()
        assertTrue(result is ActionResult.Success)
        assertEquals(listOf("setBrightness" to mapOf("level" to "80")), calls)
        assertEquals(1, UndoJournal.pendingCount())

        UndoJournal.undoLast()
        assertEquals(2, calls.size)
        assertEquals("setVolume", calls[1].first)
    }

    @Test
    fun `undoLast fails gracefully when no restore handler`() = runTest {
        UndoJournal.restoreHandler = null
        UndoJournal.record(
            UndoJournal.Entry(
                toolName = "setBrightness",
                description = "orphaned",
                restoreTool = "setBrightness",
                restoreArgs = mapOf("level" to "80"),
            )
        )

        val result = UndoJournal.undoLast()
        assertTrue(result is ActionResult.Failure)
    }
}
