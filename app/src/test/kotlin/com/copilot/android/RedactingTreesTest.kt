package com.copilot.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedactingTreesTest {

    @Test
    fun `phone numbers are redacted`() {
        val input = "Calling +254 712 345 678 now"
        val redacted = input.redactPii()
        assertFalse(redacted.contains("712 345"))
        assertTrue(redacted.contains("[PHONE]"))
    }

    @Test
    fun `contact tags are redacted`() {
        val input = "Resolved contact: [contact:Mum - Mobile]"
        val redacted = input.redactPii()
        assertFalse(redacted.contains("Mum"))
        assertTrue(redacted.contains("[CONTACT]"))
    }

    @Test
    fun `SMS body params are redacted`() {
        val input = "Sending sms_body=Hello how are you&to=123"
        val redacted = input.redactPii()
        assertFalse(redacted.contains("Hello how are you"))
        assertFalse(redacted.contains("how are you"))
        assertTrue(redacted.contains("[REDACTED]"))
        assertTrue(redacted.contains("&to=123"))
    }

    @Test
    fun `non-PII text is preserved`() {
        val input = "Opening Spotify to play music"
        val redacted = input.redactPii()
        assertTrue(redacted.contains("Spotify"))
        assertTrue(redacted.contains("music"))
    }

    @Test
    fun `spaces, dots, and short version numbers are not redacted as phone numbers`() {
        val input = "Waiting.......done       version 1.2.3.4"
        val redacted = input.redactPii()
        assertFalse(redacted.contains("[PHONE]"))
        assertTrue(redacted.contains("version 1.2.3.4"))
    }

    @Test
    fun `parenthesized phone numbers are redacted without eating trailing text`() {
        val input = "Dialing (555) 123-4567 now"
        val redacted = input.redactPii()
        assertFalse(redacted.contains("123-4567"))
        assertTrue(redacted.contains("[PHONE] now"))
    }
}
