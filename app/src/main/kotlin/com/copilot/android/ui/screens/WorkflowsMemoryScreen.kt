package com.copilot.android.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Route
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.copilot.android.data.db.MemoryEntity
import com.copilot.android.data.db.WorkflowEntity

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
    var confirmClearMemories by remember { mutableStateOf(false) }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(statusMessage) {
        statusMessage?.let { msg ->
            snackbarHostState.showSnackbar(msg)
            viewModel.clearStatus()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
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
                .padding(padding),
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
                    onDelete = viewModel::deleteWorkflow,
                )
            } else {
                MemoriesTab(
                    memories = memories,
                    onDelete = viewModel::deleteMemory,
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
) {
    if (workflows.isEmpty()) {
        EmptyState(
            title = "No saved workflows yet",
            subtitle = "Ask Copilot in the overlay to save a routine, like \"Save a morning workflow that lowers volume and opens Spotify\".",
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
                            text = "Trigger: \"${workflow.triggerPhrase}\" • Runs: ${workflow.runCount}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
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

@Composable
private fun EmptyState(title: String, subtitle: String) {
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
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            )
        }
    }
}
