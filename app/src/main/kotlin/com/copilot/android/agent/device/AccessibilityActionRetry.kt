package com.copilot.android.agent.device

import kotlinx.coroutines.delay

internal suspend fun retryAccessibilityAction(
    attempts: Int = DEFAULT_ATTEMPTS,
    delayMillis: Long = DEFAULT_DELAY_MILLIS,
    action: () -> Boolean,
): Boolean {
    require(attempts > 0) { "attempts must be positive" }
    require(delayMillis >= 0) { "delayMillis cannot be negative" }

    repeat(attempts) { attempt ->
        if (action()) return true
        if (attempt < attempts - 1) delay(delayMillis)
    }
    return false
}

private const val DEFAULT_ATTEMPTS = 10
private const val DEFAULT_DELAY_MILLIS = 200L