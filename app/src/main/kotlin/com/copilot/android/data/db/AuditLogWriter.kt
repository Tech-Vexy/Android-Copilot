package com.copilot.android.data.db

import com.copilot.android.core.RiskTier
import com.copilot.android.core.security.SensitiveAppGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Fire-and-forget writer for the [AuditLogDao]. Called from
 * [com.copilot.android.agent.device.DeviceActionExecutor.execute] after every
 * tool dispatch. Writes happen on a dedicated scope so auditing never blocks
 * or fails tool execution.
 */
@Singleton
class AuditLogWriter @Inject constructor(
    private val dao: AuditLogDao,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun record(
        toolName: String,
        args: Map<String, String>,
        success: Boolean,
        resultSummary: String,
        riskTier: RiskTier,
    ) {
        val entry = AuditLogEntity(
            toolName = toolName.take(MAX_TOOL_NAME),
            argsSummary = redact(args.entries.joinToString(", ") { "${it.key}=${it.value}" })
                .take(MAX_ARGS_CHARS),
            success = success,
            resultSummary = redact(resultSummary).take(MAX_RESULT_CHARS),
            riskTier = riskTier.name,
        )
        scope.launch {
            runCatching { dao.insert(entry) }
                .onFailure { Timber.w(it, "Audit log insert failed") }
        }
    }

    private fun redact(text: String): String =
        SensitiveAppGuard.redactForDisplay(text)

    private companion object {
        const val MAX_TOOL_NAME = 80
        const val MAX_ARGS_CHARS = 1_000
        const val MAX_RESULT_CHARS = 500
    }
}
