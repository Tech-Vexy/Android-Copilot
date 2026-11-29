package com.copilot.android.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.copilot.android.core.InferenceSource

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

    Scaffold(
        topBar = {
            TopAppBar(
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
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            lastSource?.let { source ->
                val (label, color) = when (source) {
                    InferenceSource.ON_DEVICE -> "✓ Served from Gemini Nano (on-device)" to MaterialTheme.colorScheme.tertiary
                    InferenceSource.CLOUD -> "☁ Served from cloud Gemini" to MaterialTheme.colorScheme.secondary
                    InferenceSource.UNAVAILABLE -> "✗ Inference unavailable" to MaterialTheme.colorScheme.error
                }
                Text(label, color = color, style = MaterialTheme.typography.labelSmall)
            }

            LazyColumn(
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

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    modifier = Modifier.weight(1f),
                    label = { Text("Test prompt") },
                    maxLines = 2,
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
