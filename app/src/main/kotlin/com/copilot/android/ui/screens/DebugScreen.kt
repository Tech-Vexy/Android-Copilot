package com.copilot.android.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.copilot.android.core.InferenceSource
import com.copilot.android.ui.theme.glassBackground
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebugScreen(
    onBack: () -> Unit,
    viewModel: DebugViewModel = hiltViewModel(),
) {
    var prompt by remember { mutableStateOf("") }
    val results by viewModel.results.collectAsState()
    val isLoading by viewModel.isLoading.collectAsState()
    val lastSource by viewModel.lastSource.collectAsState()
    val toolStats by viewModel.toolStats.collectAsState()
    var showToolStats by remember { mutableStateOf(false) }
    val auditLog by viewModel.auditLog.collectAsState()
    var showAuditLog by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(results.size) {
        if (results.isNotEmpty()) {
            scope.launch { listState.animateScrollToItem(results.size - 1) }
        }
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                title = { Text("Debug: Inference Test") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .glassBackground()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            lastSource?.let { source ->
                val (label, color) = when (source) {
                    InferenceSource.CLOUD -> "☁ Served by configured cloud provider" to MaterialTheme.colorScheme.secondary
                    InferenceSource.UNAVAILABLE -> "✗ Inference unavailable" to MaterialTheme.colorScheme.error
                }
                Text(label, color = color, style = MaterialTheme.typography.labelSmall)
            }

            if (toolStats.isNotEmpty()) {
                TextButton(onClick = { showToolStats = !showToolStats }) {
                    Text(
                        if (showToolStats) "Hide tool telemetry (${toolStats.size})"
                        else "Show tool telemetry (${toolStats.size})"
                    )
                }
                if (showToolStats) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            toolStats.forEach { stat ->
                                Text(
                                    text = "${stat.toolName}: ${stat.successes}/${stat.total} ok " +
                                        "(${(stat.successRate * 100).toInt()}%)",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                }
            }

            if (auditLog.isNotEmpty() || showAuditLog) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { showAuditLog = !showAuditLog }) {
                        Text(
                            if (showAuditLog) "Hide action audit log (${auditLog.size})"
                            else "Show action audit log (${auditLog.size})"
                        )
                    }
                    if (showAuditLog && auditLog.isNotEmpty()) {
                        TextButton(onClick = viewModel::clearAuditLog) {
                            Text("Clear", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                if (showAuditLog && auditLog.isNotEmpty()) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                        shape = MaterialTheme.shapes.medium,
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            auditLog.take(30).forEach { entry ->
                                val time = java.text.SimpleDateFormat(
                                    "HH:mm:ss", java.util.Locale.getDefault(),
                                ).format(java.util.Date(entry.timestamp))
                                val status = if (entry.success) "✓" else "✗"
                                Text(
                                    text = "$time $status ${entry.toolName} " +
                                        "[${entry.riskTier}] ${entry.argsSummary}",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                                if (entry.resultSummary.isNotBlank()) {
                                    Text(
                                        text = "    → ${entry.resultSummary.take(120)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (results.isEmpty() && !isLoading) {
                Box(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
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
                                imageVector = Icons.Outlined.BugReport,
                                contentDescription = null,
                                modifier = Modifier.padding(16.dp),
                                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                        Text("No test results yet", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "Enter a prompt below to check which inference engine responds.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(results) { result ->
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MaterialTheme.shapes.medium,
                        ) {
                            Text(
                                text = result,
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = viewModel::sendTestError) {
                    Text("Send Sentry test error")
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("Test prompt") },
                    maxLines = 2,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = {
                        if (prompt.isNotBlank() && !isLoading) {
                            viewModel.test(prompt)
                            prompt = ""
                        }
                    }),
                )
                IconButton(
                    onClick = {
                        if (prompt.isNotBlank() && !isLoading) {
                            viewModel.test(prompt)
                            prompt = ""
                        }
                    },
                    enabled = !isLoading,
                ) {
                    if (isLoading) CircularProgressIndicator(Modifier.size(20.dp))
                    else Icon(Icons.Outlined.Send, contentDescription = "Send")
                }
            }
        }
    }
}
