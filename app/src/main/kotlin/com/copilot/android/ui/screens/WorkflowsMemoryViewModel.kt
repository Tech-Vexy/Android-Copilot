package com.copilot.android.ui.screens

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.copilot.android.agent.memory.MemoryAgent
import com.copilot.android.agent.workflow.StepResult
import com.copilot.android.agent.workflow.WorkflowAgent
import com.copilot.android.data.db.MemoryEntity
import com.copilot.android.data.db.WorkflowEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class WorkflowsMemoryViewModel @Inject constructor(
    private val workflowAgent: WorkflowAgent,
    private val memoryAgent: MemoryAgent,
) : ViewModel() {

    val workflows: StateFlow<List<WorkflowEntity>> = workflowAgent.getAllWorkflows()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val memories: StateFlow<List<MemoryEntity>> = memoryAgent.getAllMemories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _isRunningWorkflow = MutableStateFlow(false)
    val isRunningWorkflow: StateFlow<Boolean> = _isRunningWorkflow.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    fun runWorkflow(entity: WorkflowEntity) {
        if (_isRunningWorkflow.value) return
        viewModelScope.launch {
            _isRunningWorkflow.value = true
            try {
                val results = workflowAgent.executeWorkflow(entity)
                val failures = results.filterIsInstance<StepResult.Failure>()
                val succeeded = results.size - failures.size
                _statusMessage.value = if (failures.isEmpty()) {
                    "Workflow '${entity.name}' completed ($succeeded/${results.size} steps)"
                } else {
                    "Workflow '${entity.name}': $succeeded/${results.size} succeeded — ${failures.first().message}"
                }
            } finally {
                _isRunningWorkflow.value = false
            }
        }
    }

    fun deleteWorkflow(entity: WorkflowEntity) {
        viewModelScope.launch {
            workflowAgent.deleteWorkflow(entity)
            _statusMessage.value = "Deleted workflow '${entity.name}'"
        }
    }

    /** Sets ("HH:mm") or clears (null) the daily schedule for a workflow. */
    fun setWorkflowSchedule(entity: WorkflowEntity, scheduleTime: String?) {
        viewModelScope.launch {
            if (workflowAgent.setSchedule(entity, scheduleTime)) {
                _statusMessage.value = if (scheduleTime == null) {
                    "Schedule cleared for '${entity.name}'"
                } else {
                    "'${entity.name}' will run daily at $scheduleTime"
                }
            } else {
                _statusMessage.value = "Invalid time — use HH:mm (24h)"
            }
        }
    }

    fun deleteMemory(entity: MemoryEntity) {
        viewModelScope.launch {
            memoryAgent.deleteMemory(entity)
        }
    }

    fun clearAllMemories() {
        viewModelScope.launch {
            memoryAgent.clearAllMemories()
            _statusMessage.value = "Cleared all stored memories"
        }
    }

    fun clearStatus() {
        _statusMessage.value = null
    }
}
