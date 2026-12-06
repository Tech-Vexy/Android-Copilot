package com.copilot.android.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.copilot.android.data.db.MemoryEntity
import com.copilot.android.data.db.WorkflowEntity
import com.copilot.android.ui.theme.glassBackground

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkflowsMemoryScreen(
    onBack: () -> Unit,
    viewModel: WorkflowsMemoryViewModel = hiltViewModel(),
) {
    val workflows by viewModel.workflows.collectAsState()
    val memories by viewModel.memories.collectAsState()
    val isRunning by viewModel.isRunningWorkflow.collectAsState()
    val statusMessage by viewModel.statusMessage.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var workflowToRun by remember { mutableStateOf<WorkflowEntity?>(null) }
    var workflowToDelete by remember { mutableStateOf<WorkflowEntity?>(null) }
    var workflowToSchedule by remember { mutableStateOf<WorkflowEntity?>(null) }
    var memoryToDelete by remember { mutableStateOf<MemoryEntity?>(null) }
    var confirmClearMemories by remember { mutableStateOf(false) }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(statusMessage) {
        statusMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearStatus()
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                title = { Text("Workflows & Memory") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (selectedTab == 1 && memories.isNotEmpty()) {
                        IconButton(onClick = { confirmClearMemories = true }) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteSweep,
                                contentDescription = "Clear all memories",
                            )
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .glassBackground(),
        ) {
            TabRow(selectedTabIndex = selectedTab) {
                Tab(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    text = { Text("Workflows (${workflows.size})") },
                    icon = { Icon(Icons.Outlined.Route, contentDescription = null) },
                )
                Tab(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    text = { Text("Memory (${memories.size})") },
                    icon = { Icon(Icons.Outlined.Psychology, contentDescription = null) },
                )
            }

            if (isRunning) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (selectedTab == 0) {
                WorkflowsTab(
                    workflows = workflows,
                    isRunning = isRunning,
                    onRun = { workflowToRun = it },
                    onDelete = { workflowToDelete = it },
                    onSchedule = { workflowToSchedule = it },
                )
            } else {
                MemoriesTab(
                    memories = memories,
                    onDelete = { memoryToDelete = it },
                )
            }
        }
    }

    workflowToRun?.let { entity ->
        AlertDialog(
            onDismissRequest = { workflowToRun = null },
            title = { Text("Run workflow '${entity.name}'?") },
            text = {
                Text("Trigger: \"${entity.triggerPhrase}\". Copilot will execute all saved steps sequentially.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.runWorkflow(entity)
                        workflowToRun = null
                    },
                ) {
                    Text("Run")
                }
            },
            dismissButton = {
                TextButton(onClick = { workflowToRun = null }) {
                    Text("Cancel")
                }
            },
        )
    }

    workflowToSchedule?.let { entity ->
        ScheduleWorkflowDialog(
            workflow = entity,
            onConfirm = { time ->
                viewModel.setWorkflowSchedule(entity, time)
                workflowToSchedule = null
            },
            onDismiss = { workflowToSchedule = null },
        )
    }

    workflowToDelete?.let { entity ->
        ConfirmDeleteDialog(
            title = "Delete workflow '${entity.name}'?",
            message = "This cannot be undone.",
            onConfirm = {
                viewModel.deleteWorkflow(entity)
                workflowToDelete = null
            },
            onDismiss = { workflowToDelete = null },
        )
    }

    memoryToDelete?.let { entity ->
        ConfirmDeleteDialog(
            title = "Forget this memory?",
            message = "Copilot will no longer remember '${entity.summary}'.",
            onConfirm = {
                viewModel.deleteMemory(entity)
                memoryToDelete = null
            },
            onDismiss = { memoryToDelete = null },
        )
    }

    if (confirmClearMemories) {
        AlertDialog(
            onDismissRequest = { confirmClearMemories = false },
            title = { Text("Clear all memories?") },
            text = { Text("Copilot will forget all learned preferences and facts.") },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.clearAllMemories()
                        confirmClearMemories = false
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("Clear All")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClearMemories = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun WorkflowsTab(
    workflows: List<WorkflowEntity>,
    isRunning: Boolean,
    onRun: (WorkflowEntity) -> Unit,
    onDelete: (WorkflowEntity) -> Unit,
    onSchedule: (WorkflowEntity) -> Unit,
) {
    if (workflows.isEmpty()) {
        EmptyState(
            title = "No saved workflows yet",
            subtitle = "Ask Copilot in the overlay to save a routine, like \"Save a morning workflow that lowers volume and opens Spotify\".",
            icon = Icons.Outlined.Route,
        )
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(workflows, key = { it.id }) { workflow ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(workflow.name, style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = buildString {
                                append("Trigger: \"${workflow.triggerPhrase}\" • Runs: ${workflow.runCount}")
                                workflow.scheduleTime?.let { append(" • Daily at $it") }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(
                            onClick = { onSchedule(workflow) },
                            enabled = !isRunning,
                        ) {
                            Icon(
                                Icons.Outlined.Schedule,
                                contentDescription = "Schedule workflow",
                                tint = if (workflow.scheduleTime != null) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    LocalContentColor.current
                                },
                            )
                        }
                        IconButton(
                            onClick = { onRun(workflow) },
                            enabled = !isRunning,
                        ) {
                            Icon(Icons.Outlined.PlayArrow, contentDescription = "Run workflow")
                        }
                        IconButton(onClick = { onDelete(workflow) }) {
                            Icon(Icons.Outlined.Delete, contentDescription = "Delete workflow")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MemoriesTab(
    memories: List<MemoryEntity>,
    onDelete: (MemoryEntity) -> Unit,
) {
    if (memories.isEmpty()) {
        EmptyState(
            title = "No remembered preferences yet",
            subtitle = "As you chat with Copilot, durable preferences (like favourite contacts or quiet hours) appear here.",
            icon = Icons.Outlined.Psychology,
        )
        return
    }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        items(memories, key = { it.id }) { memory ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = memory.category.uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(memory.summary, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "${memory.key}: ${memory.value}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                        )
                    }
                    IconButton(onClick = { onDelete(memory) }) {
                        Icon(Icons.Outlined.Delete, contentDescription = "Delete memory")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ScheduleWorkflowDialog(
    workflow: WorkflowEntity,
    onConfirm: (String?) -> Unit,
    onDismiss: () -> Unit,
) {
    val existing = workflow.scheduleTime
    val initialHour = existing?.substringBefore(':')?.toIntOrNull() ?: 8
    val initialMinute = existing?.substringAfter(':', "")?.toIntOrNull() ?: 0
    val timePickerState = rememberTimePickerState(
        initialHour = initialHour,
        initialMinute = initialMinute,
        is24Hour = true,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Schedule '${workflow.name}'") },
        text = {
            Column {
                Text(
                    text = "Runs automatically every day at the selected time.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                )
                Spacer(Modifier.height(12.dp))
                TimePicker(state = timePickerState)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onConfirm(String.format("%02d:%02d", timePickerState.hour, timePickerState.minute))
            }) {
                Text("Schedule")
            }
        },
        dismissButton = {
            Row {
                if (existing != null) {
                    TextButton(onClick = { onConfirm(null) }) {
                        Text("Clear", color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        },
    )
}

@Composable
private fun ConfirmDeleteDialog(
    title: String,
    message: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                colors = ButtonDefaults.textButtonColors(
                    contentColor = MaterialTheme.colorScheme.error,
                ),
            ) {
                Text("Delete")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun EmptyState(title: String, subtitle: String, icon: ImageVector) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                modifier = Modifier.size(64.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.padding(16.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            )
        }
    }
}
