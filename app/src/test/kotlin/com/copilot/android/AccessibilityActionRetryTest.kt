package com.copilot.android

import com.copilot.android.agent.device.retryAccessibilityAction
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityActionRetryTest {

    @Test
    fun `retry succeeds when action becomes available`() = runTest {
        var attempts = 0

        val result = retryAccessibilityAction(attempts = 3, delayMillis = 10) {
            ++attempts == 3
        }

        assertTrue(result)
        assertEquals(3, attempts)
    }

    @Test
    fun `retry returns false after bounded attempts`() = runTest {
        var attempts = 0

        val result = retryAccessibilityAction(attempts = 4, delayMillis = 10) {
            attempts++
            false
        }

        assertFalse(result)
        assertEquals(4, attempts)
    }
}