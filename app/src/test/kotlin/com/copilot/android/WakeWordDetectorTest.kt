package com.copilot.android.voice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [WakeWordDetector.WAKE_WORD_REGEX].
 *
 * Invariants:
 *  - "Hey Copilot", "Hi Copilot", and "okay Copilot" (case-insensitive) match.
 *  - Bare "ok Copilot" does NOT match (too common in everyday speech).
 *  - The phrase can appear anywhere in an utterance.
 *  - Partial matches without the word boundary do not trigger.
 */
class WakeWordDetectorTest {

    private val regex = WakeWordDetector.WAKE_WORD_REGEX

    // -----------------------------------------------------------------------
    // Positive matches
    // -----------------------------------------------------------------------

    @Test
    fun `hey copilot matches`() {
        assertTrue(regex.containsMatchIn("hey copilot"))
    }

    @Test
    fun `Hey Copilot mixed case matches`() {
        assertTrue(regex.containsMatchIn("Hey Copilot"))
    }

    @Test
    fun `HEY COPILOT all caps matches`() {
        assertTrue(regex.containsMatchIn("HEY COPILOT"))
    }

    @Test
    fun `hi copilot matches`() {
        assertTrue(regex.containsMatchIn("hi copilot"))
    }

    @Test
    fun `okay copilot matches`() {
        assertTrue(regex.containsMatchIn("okay copilot"))
    }

    @Test
    fun `OKAY COPILOT all caps matches`() {
        assertTrue(regex.containsMatchIn("OKAY COPILOT"))
    }

    @Test
    fun `wake phrase inside a longer utterance matches`() {
        assertTrue(regex.containsMatchIn("hey copilot what is the weather today"))
    }

    @Test
    fun `wake phrase at the end of an utterance matches`() {
        assertTrue(regex.containsMatchIn("can you hear me hey copilot"))
    }

    // -----------------------------------------------------------------------
    // Negative matches — 'ok' must NOT fire
    // -----------------------------------------------------------------------

    @Test
    fun `ok copilot does NOT match`() {
        assertFalse(
            "Bare 'ok' should not trigger the wake word to avoid false positives",
            regex.containsMatchIn("ok copilot"),
        )
    }

    @Test
    fun `OK COPILOT all caps does NOT match`() {
        assertFalse(regex.containsMatchIn("OK COPILOT"))
    }

    @Test
    fun `that is ok copilot will handle it does NOT match`() {
        // Classic false-positive sentence that previously triggered detection.
        assertFalse(regex.containsMatchIn("that's ok copilot will handle it"))
    }

    @Test
    fun `ok sounds good copilot does NOT match`() {
        assertFalse(regex.containsMatchIn("ok sounds good copilot"))
    }

    // -----------------------------------------------------------------------
    // No partial / boundary failures
    // -----------------------------------------------------------------------

    @Test
    fun `heycopilot without space does NOT match`() {
        assertFalse(regex.containsMatchIn("heycopilot"))
    }

    @Test
    fun `copilot alone does NOT match`() {
        assertFalse(regex.containsMatchIn("copilot"))
    }

    @Test
    fun `hey alone does NOT match`() {
        assertFalse(regex.containsMatchIn("hey"))
    }

    @Test
    fun `ahey copilot with prefix character does NOT match as full word`() {
        // 'ahey' should not trigger because 'hey' is not at a word boundary.
        assertFalse(regex.containsMatchIn("aheyCopilot"))
    }

    @Test
    fun `empty string does NOT match`() {
        assertFalse(regex.containsMatchIn(""))
    }

    // -----------------------------------------------------------------------
    // Custom phrase regex builder
    // -----------------------------------------------------------------------

    @Test
    fun `buildWakeWordRegex matches custom phrases and ignores blank entries`() {
        val custom = WakeWordDetector.buildWakeWordRegex(setOf("  ", "Yo Assistant", ""))
        assertTrue(custom.containsMatchIn("yo assistant open maps"))
        assertTrue(custom.containsMatchIn("YO ASSISTANT"))
        assertFalse(custom.containsMatchIn("hey copilot"))
        assertFalse(custom.containsMatchIn("hello world"))
    }

    @Test
    fun `buildWakeWordRegex falls back to defaults when only blank phrases are given`() {
        val fallback = WakeWordDetector.buildWakeWordRegex(setOf("", "   "))
        assertTrue(fallback.containsMatchIn("hey copilot"))
        assertFalse(fallback.containsMatchIn("random words"))
        assertFalse(fallback.containsMatchIn(""))
    }

    @Test
    fun `buildWakeWordRegex matches extra whitespace and escapes regex characters`() {
        val custom = WakeWordDetector.buildWakeWordRegex(setOf("hey  jarvis [1]"))
        assertTrue(custom.containsMatchIn("Hey   jarvis [1] what time is it"))
    }
}
