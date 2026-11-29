package com.copilot.android.ui.screens

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.copilot.android.service.CopilotAccessibilityService
import com.copilot.android.service.CopilotNotificationListenerService
import com.copilot.android.service.CopilotService

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onNavigateSettings: () -> Unit,
    onNavigateWorkflowsMemory: () -> Unit,
    onNavigateDebug: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isAccessibilityActive by remember { mutableStateOf(CopilotAccessibilityService.isConnected) }
    var isNotificationActive by remember {
        mutableStateOf(CopilotNotificationListenerService.isPermissionGranted(context))
    }
    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var isServiceRunning by remember { mutableStateOf(CopilotService.isRunning(context)) }

    fun refreshStatus() {
        isAccessibilityActive = CopilotAccessibilityService.isConnected
        isNotificationActive = CopilotNotificationListenerService.isPermissionGranted(context)
        hasOverlayPermission = Settings.canDrawOverlays(context)
        isServiceRunning = CopilotService.isRunning(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Android Copilot") },
                actions = {
                    IconButton(onClick = onNavigateSettings) {
                        Icon(Icons.Outlined.Settings, contentDescription = "Settings")
                    }
                },
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        ) {
            Icon(
                imageVector = Icons.Outlined.SmartToy,
                contentDescription = null,
                modifier = Modifier.size(88.dp),
                tint = if (isServiceRunning) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.45f),
            )
            Text(
                text = if (isServiceRunning) "Copilot is active" else "Copilot overlay is paused",
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Text(
                text = if (isServiceRunning) {
                    "Look for the floating bubble over your apps.\nTap it to chat, or say 'Hey Copilot'."
                } else {
                    "Start the overlay service to access Copilot from any screen."
                },
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            )

            Button(
                onClick = {
                    if (isServiceRunning) {
                        CopilotService.stop(context)
                        isServiceRunning = false
                    } else if (hasOverlayPermission) {
                        CopilotService.start(context)
                        isServiceRunning = true
                    } else {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}"),
                        )
                        context.startActivity(intent)
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(
                    imageVector = if (isServiceRunning) Icons.Outlined.PauseCircle else Icons.Outlined.PlayCircle,
                    contentDescription = null,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        isServiceRunning -> "Pause Overlay Service"
                        hasOverlayPermission -> "Start Overlay Service"
                        else -> "Grant Overlay Permission"
                    }
                )
            }

            Spacer(Modifier.height(8.dp))

            StatusRow(
                label = "Overlay Permission",
                isActive = hasOverlayPermission,
            )
            StatusRow(
                label = "Accessibility",
                isActive = isAccessibilityActive,
            )
            StatusRow(
                label = "Notification Listener",
                isActive = isNotificationActive,
            )

            Spacer(Modifier.height(8.dp))

            OutlinedButton(
                onClick = onNavigateWorkflowsMemory,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.Route, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Workflows & Memory")
            }

            OutlinedButton(
                onClick = onNavigateDebug,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Outlined.BugReport, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Debug / Test Inference")
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, isActive: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        Icon(
            imageVector = if (isActive) Icons.Outlined.CheckCircle else Icons.Outlined.Error,
            contentDescription = null,
            tint = if (isActive) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(20.dp),
        )
    }
}
