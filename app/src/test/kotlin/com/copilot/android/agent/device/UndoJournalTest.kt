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
    fun `undoLast runs most recent restore`() = runTest {
        var first = 0
        var second = 0
        UndoJournal.record(
            UndoJournal.Entry(toolName = "setVolume", description = "first") {
                first++
                ActionResult.Success("first restored")
            }
        )
        UndoJournal.record(
            UndoJournal.Entry(toolName = "setBrightness", description = "second") {
                second++
                ActionResult.Success("second restored")
            }
        )

        val result = UndoJournal.undoLast()
        assertTrue(result is ActionResult.Success)
        assertEquals(0, first)
        assertEquals(1, second)
        assertEquals(1, UndoJournal.pendingCount())
    }
}
