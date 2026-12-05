package com.copilot.android.agent.device

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lightweight per-tool success/failure telemetry.
 *
 * Records every [DeviceActionExecutor.execute] invocation in memory and logs a
 * Timber line per call. Exposed as a [StateFlow] so a debug UI can surface
 * tool reliability without a database.
 */
@Singleton
class ToolTelemetry @Inject constructor() {

    data class ToolStat(
        val toolName: String,
        val successes: Int,
        val failures: Int,
        val lastUsedAt: Long,
        val lastDurationMs: Long,
        val lastSucceeded: Boolean,
    ) {
        val total: Int get() = successes + failures
        val successRate: Float get() = if (total == 0) 0f else successes.toFloat() / total
    }

    private val _stats = MutableStateFlow<Map<String, ToolStat>>(emptyMap())
    val stats: StateFlow<Map<String, ToolStat>> = _stats.asStateFlow()

    fun record(toolName: String, success: Boolean, durationMs: Long) {
        _stats.update { current ->
            val prev = current[toolName]
            current + (toolName to ToolStat(
                toolName = toolName,
                successes = (prev?.successes ?: 0) + if (success) 1 else 0,
                failures = (prev?.failures ?: 0) + if (success) 0 else 1,
                lastUsedAt = System.currentTimeMillis(),
                lastDurationMs = durationMs,
                lastSucceeded = success,
            ))
        }
        Timber.d("tool=%s success=%s durationMs=%d", toolName, success, durationMs)
    }
}
