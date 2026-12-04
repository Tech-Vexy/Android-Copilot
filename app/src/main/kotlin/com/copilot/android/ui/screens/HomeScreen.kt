package com.copilot.android.ui.screens

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.copilot.android.R
import com.copilot.android.service.CopilotAccessibilityService
import com.copilot.android.service.CopilotNotificationListenerService
import com.copilot.android.service.CopilotService
import com.copilot.android.voice.VoiceInputManager
import com.copilot.android.ui.theme.glassBackground
import com.copilot.android.ui.theme.glassBorderColor
import com.copilot.android.ui.theme.glassCardColors

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onNavigateSettings: () -> Unit,
    onNavigateWorkflowsMemory: () -> Unit,
    onNavigateDebug: () -> Unit,
    voiceInputManager: VoiceInputManager,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isAccessibilityActive by remember { mutableStateOf(CopilotAccessibilityService.isConnected) }
    var isNotificationActive by remember {
        mutableStateOf(CopilotNotificationListenerService.isPermissionGranted(context))
    }
    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var isServiceRunning by remember { mutableStateOf(CopilotService.isRunning(context)) }
    val isListening by voiceInputManager.isListening.collectAsState()

    fun startVoiceAssistant() {
        if (!isServiceRunning) {
            CopilotService.start(context)
            isServiceRunning = true
        }
        voiceInputManager.startListening()
    }

    val microphonePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startVoiceAssistant()
    }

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
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                title = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Image(
                            painter = painterResource(R.drawable.ic_android_robot),
                            contentDescription = null,
                            modifier = Modifier.size(34.dp),
                        )
                        Text("Android Copilot", fontWeight = FontWeight.SemiBold)
                    }
                },
                actions = {
                    IconButton(onClick = onNavigateSettings) {
                        Icon(Icons.Outlined.Settings, contentDescription = "Settings")
                    }
                },
            )
        }
    ) { padding ->
        val readyCount = listOf(hasOverlayPermission, isAccessibilityActive, isNotificationActive).count { it }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .glassBackground(),
        ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 20.dp, top = 12.dp, end = 20.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            item {
                Card(
                    shape = RoundedCornerShape(28.dp),
                    colors = glassCardColors(),
                    border = BorderStroke(1.dp, glassBorderColor()),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Surface(
                                modifier = Modifier.size(84.dp),
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surface,
                            ) {
                                Image(
                                    painter = painterResource(R.drawable.ic_android_robot),
                                    contentDescription = "Android Robot logo",
                                    modifier = Modifier.padding(10.dp),
                                )
                            }
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Surface(
                                    shape = CircleShape,
                                    color = if (isServiceRunning) MaterialTheme.colorScheme.tertiaryContainer
                                    else MaterialTheme.colorScheme.surfaceVariant,
                                ) {
                                    Text(
                                        text = if (isServiceRunning) "ASSISTANT ACTIVE" else "ASSISTANT PAUSED",
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (isServiceRunning) MaterialTheme.colorScheme.onTertiaryContainer
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    text = if (isServiceRunning) "Here when\nyou need me" else "Your assistant,\nready when you are",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                            }
                        }

                        Text(
                            text = if (isServiceRunning) {
                                "Tap the floating crystal and speak. Copilot listens without opening a chat window."
                            } else {
                                "Start a voice chat and keep Copilot available across your apps."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                        )

                        Button(
                            onClick = {
                                if (isListening) {
                                    voiceInputManager.stopListening()
                                } else if (isServiceRunning || hasOverlayPermission) {
                                    if (ContextCompat.checkSelfPermission(
                                            context,
                                            Manifest.permission.RECORD_AUDIO,
                                        ) == PackageManager.PERMISSION_GRANTED
                                    ) {
                                        startVoiceAssistant()
                                    } else {
                                        microphonePermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }
                                } else {
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}"),
                                    )
                                    context.startActivity(intent)
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(54.dp),
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            Icon(
                                imageVector = if (isListening) Icons.Outlined.PauseCircle else Icons.Outlined.PlayCircle,
                                contentDescription = null,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                when {
                                    isListening -> "Stop voice chat"
                                    isServiceRunning -> "Start voice chat"
                                    hasOverlayPermission -> "Start assistant"
                                    else -> "Set up overlay access"
                                }
                            )
                        }

                        if (isServiceRunning) {
                            TextButton(
                                onClick = {
                                    voiceInputManager.stopListening()
                                    CopilotService.stop(context)
                                    isServiceRunning = false
                                },
                                modifier = Modifier.align(Alignment.CenterHorizontally),
                            ) {
                                Text("Pause assistant")
                            }
                        }
                    }
                }
            }

            item {
                Card(
                    shape = RoundedCornerShape(24.dp),
                    colors = glassCardColors(),
                    border = BorderStroke(1.dp, glassBorderColor()),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Setup status", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "$readyCount of 3 ready",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        LinearProgressIndicator(
                            progress = { readyCount / 3f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        StatusRow(
                            label = "Overlay permission",
                            isActive = hasOverlayPermission,
                            onClick = {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}"),
                                )
                                context.startActivity(intent)
                            },
                        )
                        HorizontalDivider()
                        StatusRow(
                            label = "Accessibility service",
                            isActive = isAccessibilityActive,
                            onClick = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            },
                        )
                        HorizontalDivider()
                        StatusRow(
                            label = "Notification access",
                            isActive = isNotificationActive,
                            onClick = {
                                context.startActivity(
                                    Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                                )
                            },
                        )
                        TextButton(
                            onClick = onNavigateSettings,
                            modifier = Modifier.align(Alignment.End),
                        ) {
                            Text("Manage permissions")
                            Spacer(Modifier.width(6.dp))
                            Icon(Icons.Outlined.ArrowForward, contentDescription = null)
                        }
                    }
                }
            }

            item {
                Text("Your Copilot", style = MaterialTheme.typography.titleMedium)
            }

            item {
                HomeActionCard(
                    title = "Workflows & memory",
                    description = "Review routines and saved preferences",
                    icon = Icons.Outlined.Route,
                    onClick = onNavigateWorkflowsMemory,
                )
            }

            item {
                HomeActionCard(
                    title = "Diagnostics",
                    description = "Check assistant and inference status",
                    icon = Icons.Outlined.BugReport,
                    onClick = onNavigateDebug,
                )
            }
        }
        }
    }
}

@Composable
private fun StatusRow(label: String, isActive: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                text = if (isActive) "Ready" else "Tap to set up",
                style = MaterialTheme.typography.labelSmall,
                color = if (isActive) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.error,
            )
        }
        Icon(
            imageVector = if (isActive) Icons.Outlined.CheckCircle else Icons.Outlined.Error,
            contentDescription = if (isActive) "$label ready" else "$label needs attention",
            tint = if (isActive) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(4.dp))
        Icon(
            imageVector = Icons.Outlined.ArrowForward,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(16.dp),
        )
    }
}

@Composable
private fun HomeActionCard(
    title: String,
    description: String,
    icon: ImageVector,
    onClick: () -> Unit,
) {
    OutlinedCard(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.outlinedCardColors(
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.68f),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                modifier = Modifier.size(46.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.padding(11.dp),
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(Icons.Outlined.ArrowForward, contentDescription = null)
        }
    }
}
