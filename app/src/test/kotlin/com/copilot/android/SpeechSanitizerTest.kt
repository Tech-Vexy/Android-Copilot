package com.copilot.android.core.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [SpeechSanitizer].
 *
 * Key invariants:
 *  - Markdown structural syntax is stripped; visible content is preserved.
 *  - Negative numbers and dashes that are part of words/phrases survive.
 *  - URLs become "link"; code blocks lose fences but keep surrounding text.
 *  - Blank or whitespace-only input stays blank.
 */
class SpeechSanitizerTest {

    private fun sanitize(text: String) = SpeechSanitizer.sanitize(text)

    // -----------------------------------------------------------------------
    // Blank / trivial
    // -----------------------------------------------------------------------

    @Test
    fun `blank input returns empty string`() {
        assertEquals("", sanitize(""))
        assertEquals("", sanitize("   "))
        assertEquals("", sanitize("\n\n"))
    }

    // -----------------------------------------------------------------------
    // Headings
    // -----------------------------------------------------------------------

    @Test
    fun `heading markers are stripped`() {
        assertEquals("Battery status", sanitize("## Battery status"))
        assertEquals("Title", sanitize("### Title"))
    }

    // -----------------------------------------------------------------------
    // List bullets — core regression for the leading-dash fix
    // -----------------------------------------------------------------------

    @Test
    fun `list bullet dash followed by space is stripped`() {
        val result = sanitize("- Item one\n- Item two")
        assertFalse("Bullet dash before space should be removed", result.contains("- Item"))
        assertTrue(result.contains("Item one"))
        assertTrue(result.contains("Item two"))
    }

    @Test
    fun `leading dash on negative number is preserved`() {
        // "-5 degrees" must not become " 5 degrees"
        val result = sanitize("-5 degrees outside")
        assertTrue(
            "Leading dash on negative number must survive: got '$result'",
            result.contains("-5"),
        )
    }

    @Test
    fun `leading dash on negative number in multiline context is preserved`() {
        val result = sanitize("Temperature: -5 degrees\nWind chill: -10 mph")
        assertTrue(result.contains("-5"))
        assertTrue(result.contains("-10"))
    }

    @Test
    fun `asterisk bullet followed by space is stripped`() {
        val result = sanitize("* First item\n* Second item")
        assertFalse(result.trimStart().startsWith("*"))
        assertTrue(result.contains("First item"))
    }

    @Test
    fun `plus bullet followed by space is stripped`() {
        val result = sanitize("+ Step A\n+ Step B")
        assertFalse(result.trimStart().startsWith("+"))
        assertTrue(result.contains("Step A"))
    }

    @Test
    fun `bullet dot followed by space is stripped`() {
        val result = sanitize("• Item")
        assertFalse(result.contains("•"))
        assertTrue(result.contains("Item"))
    }

    // -----------------------------------------------------------------------
    // Numbered lists
    // -----------------------------------------------------------------------

    @Test
    fun `numbered list markers are stripped`() {
        val result = sanitize("1. First step\n2. Second step")
        assertFalse(result.contains("1."))
        assertTrue(result.contains("First step"))
        assertTrue(result.contains("Second step"))
    }

    // -----------------------------------------------------------------------
    // Horizontal rules
    // -----------------------------------------------------------------------

    @Test
    fun `horizontal rules are stripped`() {
        val result = sanitize("Above\n---\nBelow")
        assertFalse(result.contains("---"))
        assertTrue(result.contains("Above"))
        assertTrue(result.contains("Below"))
    }

    // -----------------------------------------------------------------------
    // Blockquotes
    // -----------------------------------------------------------------------

    @Test
    fun `blockquote markers are stripped`() {
        val result = sanitize("> This is a quote")
        assertFalse(result.startsWith(">"))
        assertTrue(result.contains("This is a quote"))
    }

    // -----------------------------------------------------------------------
    // Bold / italic (stripped by the final character filter)
    // -----------------------------------------------------------------------

    @Test
    fun `bold asterisks are stripped and word survives`() {
        val result = sanitize("**important** text")
        assertFalse(result.contains("*"))
        assertTrue(result.contains("important"))
    }

    @Test
    fun `italic underscores are stripped and word survives`() {
        val result = sanitize("_emphasized_ word")
        assertFalse(result.contains("_"))
        assertTrue(result.contains("emphasized"))
    }

    // -----------------------------------------------------------------------
    // URLs and links
    // -----------------------------------------------------------------------

    @Test
    fun `bare URLs are replaced with link`() {
        val result = sanitize("See https://example.com for details")
        assertFalse(result.contains("https://"))
        assertTrue(result.contains("link"))
        assertTrue(result.contains("See"))
        assertTrue(result.contains("for details"))
    }

    @Test
    fun `markdown links keep visible label and drop URL`() {
        val result = sanitize("Visit [Google](https://google.com)")
        assertTrue(result.contains("Google"))
        assertFalse(result.contains("https://"))
        assertFalse(result.contains("["))
        assertFalse(result.contains("]"))
    }

    @Test
    fun `markdown images are removed entirely`() {
        val result = sanitize("Here is an image: ![alt text](https://img.com/pic.png)")
        assertFalse(result.contains("https://"))
        assertFalse(result.contains("!["))
    }

    // -----------------------------------------------------------------------
    // Code blocks
    // -----------------------------------------------------------------------

    @Test
    fun `fenced code blocks are stripped`() {
        val result = sanitize("Example:\n```kotlin\nval x = 1\n```\nEnd.")
        assertFalse(result.contains("```"))
        assertTrue(result.contains("Example:"))
        assertTrue(result.contains("End."))
    }

    @Test
    fun `inline code backticks are stripped and content kept`() {
        val result = sanitize("Call `startListening()` to begin")
        assertFalse(result.contains("`"))
        assertTrue(result.contains("startListening"))
    }

    // -----------------------------------------------------------------------
    // Plain text is returned intact (modulo whitespace normalisation)
    // -----------------------------------------------------------------------

    @Test
    fun `plain prose is returned unchanged`() {
        val input = "The battery is at 85 percent and charging."
        assertEquals(input, sanitize(input))
    }

    @Test
    fun `percentage and currency symbols survive`() {
        val result = sanitize("Price: 5.99 (20% off)")
        assertTrue(result.contains("5.99"))
        assertTrue(result.contains("20%"))
    }

    @Test
    fun `em dash survives`() {
        val result = sanitize("Step 1 — connect the cable")
        assertTrue(result.contains("—"))
    }

    // -----------------------------------------------------------------------
    // Whitespace normalisation
    // -----------------------------------------------------------------------

    @Test
    fun `multiple spaces are collapsed to one`() {
        val result = sanitize("too   many    spaces")
        assertFalse(result.contains("  "))
    }

    @Test
    fun `leading and trailing whitespace is trimmed`() {
        assertEquals("hello world", sanitize("  hello world  "))
    }
}
