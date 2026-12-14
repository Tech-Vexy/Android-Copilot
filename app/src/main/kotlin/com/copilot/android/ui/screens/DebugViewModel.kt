package com.copilot.android.ui.screens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.copilot.android.agent.device.ToolTelemetry
import com.copilot.android.data.db.AuditLogDao
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.inference.InferenceEngine
import com.copilot.android.core.inference.InferenceResult
import dagger.hilt.android.lifecycle.HiltViewModel
import io.sentry.Sentry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class DebugViewModel @Inject constructor(
    private val inferenceEngine: InferenceEngine,
    toolTelemetry: ToolTelemetry,
    private val auditLogDao: AuditLogDao,
) : ViewModel() {
    private val _results = MutableStateFlow<List<String>>(emptyList())
    val results: StateFlow<List<String>> = _results.asStateFlow()

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _lastSource = MutableStateFlow<InferenceSource?>(null)
    val lastSource: StateFlow<InferenceSource?> = _lastSource.asStateFlow()

    /** Recent device-action audit entries, newest first (max 50). */
    val auditLog: StateFlow<List<com.copilot.android.data.db.AuditLogEntity>> =
        auditLogDao.recent(50)
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun clearAuditLog() = viewModelScope.launch { auditLogDao.clear() }

    /** Sends an identifiable test exception through the app's Sentry init. */
    fun sendTestError() {
        val eventId = Sentry.captureException(
            RuntimeException("Sentry test error ${System.currentTimeMillis()}")
        )
        _results.value = _results.value + "[Sentry] Test error sent (event $eventId)"
    }

    /** Per-tool call stats, sorted by most recent use. Empty until tools run. */
    val toolStats: StateFlow<List<ToolTelemetry.ToolStat>> = toolTelemetry.stats
        .map { stats -> stats.values.sortedByDescending { it.lastUsedAt } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    fun test(prompt: String) {
        viewModelScope.launch {
            _isLoading.value = true
            var accum = ""
            inferenceEngine.streamText(
                systemPrompt = "You are a helpful assistant.",
                userPrompt = prompt,
            ).collect { result ->
                when (result) {
                    is InferenceResult.Partial -> accum += result.token
                    is InferenceResult.Complete -> {
                        _lastSource.value = result.source
                        val text = if (result.fullText.isNotBlank()) result.fullText else accum
                        _results.value = _results.value + "[${result.source.name}] $text"
                        _isLoading.value = false
                    }
                    is InferenceResult.Failure -> {
                        _results.value = _results.value + "ERROR: ${result.message}"
                        _isLoading.value = false
                    }
                }
            }
        }
    }
}
