package com.copilot.android.core.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SensitiveAppGuardTest {

    @Before
    fun resetGuard() {
        SensitiveAppGuard.setCustomProtectedPackages(emptySet())
    }

    @Test
    fun `default blacklist blocks banking and SIM toolkit packages`() {
        assertTrue(SensitiveAppGuard.isProtected("com.chase.sig.android"))
        assertTrue(SensitiveAppGuard.isProtected("com.android.stk"))
        assertTrue(SensitiveAppGuard.isProtected("com.mediatek.stk2"))
        assertFalse(SensitiveAppGuard.isProtected("com.example.notes"))
    }

    @Test
    fun `custom protected packages are honored`() {
        SensitiveAppGuard.addProtectedPackage("COM.Example.Bank")
        assertTrue(SensitiveAppGuard.isProtected("com.example.bank"))
        SensitiveAppGuard.removeProtectedPackage("com.example.bank")
        assertFalse(SensitiveAppGuard.isProtected("com.example.bank"))
    }

    @Test
    fun `bulk custom packages are normalized and replace the previous set`() {
        SensitiveAppGuard.setCustomProtectedPackages(
            setOf("  COM.Example.Bank ", "", "Com.Example.Wallet"),
        )

        assertEquals(setOf("com.example.bank", "com.example.wallet"), SensitiveAppGuard.customPackages())
        assertTrue(SensitiveAppGuard.isProtected("COM.EXAMPLE.BANK"))

        SensitiveAppGuard.setCustomProtectedPackages(setOf("com.example.payments"))

        assertEquals(setOf("com.example.payments"), SensitiveAppGuard.customPackages())
        assertFalse(SensitiveAppGuard.isProtected("com.example.bank"))
    }

    @Test
    fun `custom package snapshots do not change after later updates`() {
        SensitiveAppGuard.addProtectedPackage("com.example.bank")
        val snapshot = SensitiveAppGuard.customPackages()

        SensitiveAppGuard.addProtectedPackage("com.example.wallet")

        assertEquals(setOf("com.example.bank"), snapshot)
        assertEquals(setOf("com.example.bank", "com.example.wallet"), SensitiveAppGuard.customPackages())
    }

    @Test
    fun `flag secure blocks even unknown packages`() {
        val decision = SensitiveAppGuard.evaluate("com.example.app", isFlagSecure = true)
        assertTrue(decision.isBlocked)
        assertNotNull(decision.reason)
    }

    @Test
    fun `protected app notifications are dropped`() {
        assertNull(
            SensitiveAppGuard.scrubNotification(
                packageName = "io.metamask",
                title = "Login",
                text = "Approve transaction",
            )
        )
    }

    @Test
    fun `OTP notifications are redacted when keyword and digits are present`() {
        val scrubbed = SensitiveAppGuard.scrubNotification(
            packageName = "com.example.mail",
            title = "Verification code",
            text = "Your code is 483920. Do not share it.",
        )
        assertNotNull(scrubbed)
        assertTrue(scrubbed!!.otpRedacted)
        assertFalse(scrubbed.text.contains("483920"))
        assertTrue(scrubbed.text.contains("[REDACTED_OTP]"))
    }

    @Test
    fun `plain notifications pass through unchanged`() {
        val scrubbed = SensitiveAppGuard.scrubNotification(
            packageName = "com.example.mail",
            title = "Lunch",
            text = "Meet at noon",
        )
        assertEquals("Lunch", scrubbed?.title)
        assertEquals("Meet at noon", scrubbed?.text)
        assertFalse(scrubbed?.otpRedacted == true)
    }

    @Test
    fun `redactForDisplay removes OTP digits on keyword lines`() {
        assertEquals(
            "Your verification code is [REDACTED].",
            SensitiveAppGuard.redactForDisplay("Your verification code is 483920."),
        )
    }

    @Test
    fun `redactForDisplay removes card-number-shaped runs anywhere`() {
        assertEquals(
            "Card [REDACTED] declined",
            SensitiveAppGuard.redactForDisplay("Card 4111111111111111 declined"),
        )
    }

    @Test
    fun `redactForDisplay leaves ordinary numbers alone`() {
        val line = "Order 4521 ships Tuesday, total 89.99"
        assertEquals(line, SensitiveAppGuard.redactForDisplay(line))
    }

    @Test
    fun `redactScreenLines applies redaction per line`() {
        val lines = SensitiveAppGuard.redactScreenLines(
            listOf("Hello", "Your OTP is 112233", "Call 0712 345 678"),
        )
        assertEquals("Hello", lines[0])
        assertTrue(lines[1].contains("[REDACTED]"))
        assertFalse(lines[1].contains("112233"))
        assertEquals("Call 0712 345 678", lines[2])
    }
}
