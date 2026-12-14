package com.copilot.android.agent.device

import com.copilot.android.data.db.ToolStatDao
import com.copilot.android.data.db.ToolStatEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Per-tool success/failure telemetry, persisted to Room (`tool_stats`) so
 * reliability stats survive process restarts. Exposed as a [StateFlow] so a
 * debug UI can surface tool reliability.
 */
@Singleton
class ToolTelemetry @Inject constructor(
    private val toolStatDao: ToolStatDao?,
) {
    constructor() : this(null)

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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _stats = MutableStateFlow<Map<String, ToolStat>>(emptyMap())
    val stats: StateFlow<Map<String, ToolStat>> = _stats.asStateFlow()

    init {
        toolStatDao?.let { dao ->
            scope.launch {
                dao.getAll().collect { persisted ->
                    _stats.update { current ->
                        // Seed tools not yet seen this session; live records win.
                        persisted.fold(current) { acc, row ->
                            if (acc.containsKey(row.toolName)) acc else acc + (row.toolName to row.toStat())
                        }
                    }
                }
            }
        }
    }

    fun record(toolName: String, success: Boolean, durationMs: Long) {
        val stat = _stats.updateAndGet { current ->
            val prev = current[toolName]
            current + (toolName to ToolStat(
                toolName = toolName,
                successes = (prev?.successes ?: 0) + if (success) 1 else 0,
                failures = (prev?.failures ?: 0) + if (success) 0 else 1,
                lastUsedAt = System.currentTimeMillis(),
                lastDurationMs = durationMs,
                lastSucceeded = success,
            ))
        }[toolName] ?: return
        toolStatDao?.let { dao ->
            scope.launch {
                runCatching { dao.upsert(stat.toEntity()) }
                    .onFailure { Timber.w(it, "Failed to persist tool stat for %s", toolName) }
            }
        }
        Timber.d("tool=%s success=%s durationMs=%d", toolName, success, durationMs)
    }

    private fun ToolStat.toEntity() = ToolStatEntity(
        toolName = toolName,
        successes = successes,
        failures = failures,
        lastUsedAt = lastUsedAt,
        lastDurationMs = lastDurationMs,
        lastSucceeded = lastSucceeded,
    )

    private fun ToolStatEntity.toStat() = ToolStat(
        toolName = toolName,
        successes = successes,
        failures = failures,
        lastUsedAt = lastUsedAt,
        lastDurationMs = lastDurationMs,
        lastSucceeded = lastSucceeded,
    )
}
