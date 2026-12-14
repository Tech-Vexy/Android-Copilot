package com.copilot.android.ui.settings

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.copilot.android.core.inference.OpenAIProviderConfig
import com.copilot.android.core.security.SensitiveAppGuard
import com.copilot.android.core.shizuku.ShizukuManager
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.service.CopilotAccessibilityService
import com.copilot.android.service.CopilotDeviceAdminReceiver
import com.copilot.android.service.CopilotNotificationListenerService
import com.copilot.android.service.CopilotVoiceInteractionService
import com.copilot.android.voice.WakeWordDetector
import com.copilot.android.ui.theme.glassBackground

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onReplayOnboarding: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val wakeWordEnabled by viewModel.wakeWordEnabled.collectAsState(initial = false)
    val ttsEnabled by viewModel.ttsEnabled.collectAsState(initial = true)
    val ttsAuto by viewModel.ttsAuto.collectAsState(initial = true)
    val speechLanguage by viewModel.speechLanguage.collectAsState(initial = "")
    val overlayLocked by viewModel.overlayLocked.collectAsState(initial = false)
    val idleTimeoutSec by viewModel.overlayIdleTimeoutSec.collectAsState(initial = 30)
    val theme by viewModel.theme.collectAsState(initial = "system")
    val protectedPackages by viewModel.protectedPackages.collectAsState(initial = emptySet())
    val pausedPackages by viewModel.pausedPackages.collectAsState(initial = emptySet())
    val shizukuState by viewModel.shizukuState.collectAsState()
    val wakeWordPhrases by viewModel.wakeWordPhrases.collectAsState()
    val googleConnected by viewModel.googleConnected.collectAsState()
    val googleEmail by viewModel.googleEmail.collectAsState()
    val googleBusy by viewModel.googleBusy.collectAsState()
    val googleConnectMessage by viewModel.googleConnectMessage.collectAsState()
    val indexedFolderName by viewModel.indexedFolderName.collectAsState()
    val indexedFileCount by viewModel.indexedFileCount.collectAsState()
    val isIndexing by viewModel.isIndexing.collectAsState()
    val openAiBaseUrl by viewModel.openAiBaseUrl.collectAsState()
    val openAiModel by viewModel.openAiModel.collectAsState()
    val openAiApiKeyConfigured by viewModel.openAiApiKeyConfigured.collectAsState()
    val openAiSettingsMessage by viewModel.openAiSettingsMessage.collectAsState()

    var isAccessibilityGranted by remember { mutableStateOf(CopilotAccessibilityService.isConnected) }
    var isNotificationGranted by remember {
        mutableStateOf(CopilotNotificationListenerService.isPermissionGranted(context))
    }
    var isOverlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var isAssistantDefault by remember { mutableStateOf(isCopilotAssistant(context)) }
    var adminStatus by remember { mutableStateOf(deviceAdminStatus(context)) }
    var confirmClearHistory by remember { mutableStateOf(false) }
    var isBatteryUnrestricted by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }

    fun refreshAssistantState() {
        isAssistantDefault = isCopilotAssistant(context)
        adminStatus = deviceAdminStatus(context)
        isBatteryUnrestricted = isIgnoringBatteryOptimizations(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isAccessibilityGranted = CopilotAccessibilityService.isConnected
                isNotificationGranted = CopilotNotificationListenerService.isPermissionGranted(context)
                isOverlayGranted = Settings.canDrawOverlays(context)
                refreshAssistantState()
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
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .glassBackground(),
        ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 8.dp),
        ) {
            // ---- Permissions Status ----
            item {
                SettingsSectionHeader("Permissions")
            }
            item {
                PermissionRow(
                    icon = Icons.Outlined.Accessibility,
                    title = "Accessibility Service",
                    isGranted = isAccessibilityGranted,
                    onFix = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                )
            }
            item {
                PermissionRow(
                    icon = Icons.Outlined.Notifications,
                    title = "Notification Listener",
                    isGranted = isNotificationGranted,
                    onFix = {
                        context.startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
                    }
                )
            }
            item {
                PermissionRow(
                    icon = Icons.Outlined.Layers,
                    title = "Display Over Other Apps",
                    isGranted = isOverlayGranted,
                    onFix = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:${context.packageName}")
                        )
                        context.startActivity(intent)
                    }
                )
            }
            item {
                PermissionRow(
                    icon = Icons.Outlined.SupportAgent,
                    title = "Default Assistant",
                    isGranted = isAssistantDefault,
                    onFix = {
                        context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
                    }
                )
            }
            item {
                DeviceAdminRow(
                    status = adminStatus,
                    onEnable = {
                        context.startActivity(deviceAdminActivationIntent(context))
                    },
                )
            }
            item {
                BatteryOptimizationRow(
                    isUnrestricted = isBatteryUnrestricted,
                    onFix = {
                        // Direct exemption request first; fall back to the
                        // battery-optimization settings list if it can't resolve.
                        val direct = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:${context.packageName}"),
                        )
                        val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        runCatching { context.startActivity(direct) }
                            .onFailure { context.startActivity(fallback) }
                    },
                )
            }

            // ---- Voice ----
            item { SettingsSectionHeader("Voice") }
            item {
                SwitchSettingRow(
                    icon = Icons.Outlined.RecordVoiceOver,
                    title = "Wake Word Detection",
                    subtitle = if (viewModel.wakeWordAvailable) {
                        "Say 'Hey Copilot' from any screen. Uses microphone continuously."
                    } else {
                        "Not available — no wake-word engine is bundled in this build."
                    },
                    checked = wakeWordEnabled && viewModel.wakeWordAvailable,
                    onToggle = viewModel::setWakeWordEnabled,
                    enabled = viewModel.wakeWordAvailable,
                )
            }
            item {
                SwitchSettingRow(
                    icon = Icons.Outlined.VolumeUp,
                    title = "Voice Responses",
                    subtitle = "Agent responses are spoken aloud",
                    checked = ttsEnabled,
                    onToggle = viewModel::setTtsEnabled,
                )
            }
            item {
                SwitchSettingRow(
                    icon = Icons.Outlined.AutoMode,
                    title = "Auto-speak All Responses",
                    subtitle = "Speak every response without tapping the speaker icon",
                    checked = ttsAuto,
                    onToggle = viewModel::setTtsAuto,
                    enabled = ttsEnabled,
                )
            }
            item {
                var expanded by remember { mutableStateOf(false) }
                Box {
                    ListItem(
                        headlineContent = { Text("Speech Language") },
                        supportingContent = {
                            Text(
                                SPEECH_LANGUAGES.firstOrNull { it.first == speechLanguage }?.second
                                    ?: "System default",
                            )
                        },
                        leadingContent = { Icon(Icons.Outlined.Language, null) },
                        modifier = Modifier.clickable { expanded = true },
                    )
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        DropdownMenuItem(
                            text = { Text("System default") },
                            onClick = {
                                viewModel.setSpeechLanguage("")
                                expanded = false
                            },
                        )
                        SPEECH_LANGUAGES.forEach { (tag, label) ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    viewModel.setSpeechLanguage(tag)
                                    expanded = false
                                },
                            )
                        }
                    }
                }
            }

            item {
                WakeWordPhrasesSection(
                    phrases = wakeWordPhrases,
                    onAdd = viewModel::addWakeWordPhrase,
                    onRemove = viewModel::removeWakeWordPhrase,
                    onReset = viewModel::resetWakeWordPhrases,
                )
            }

            // ---- Overlay ----
            item { SettingsSectionHeader("Overlay") }
            item {
                SwitchSettingRow(
                    icon = Icons.Outlined.PushPin,
                    title = "Lock Overlay Position",
                    subtitle = "Prevent accidental dragging of the bubble",
                    checked = overlayLocked,
                    onToggle = viewModel::setOverlayLocked,
                )
            }
            item {
                val timeouts = listOf(15 to "15 seconds", 30 to "30 seconds", 60 to "60 seconds", 0 to "Never")
                var timeoutExpanded by remember { mutableStateOf(false) }
                Box {
                    ListItem(
                        headlineContent = { Text("Auto-collapse After Idle") },
                        supportingContent = {
                            Text(timeouts.firstOrNull { it.first == idleTimeoutSec }?.second ?: "${idleTimeoutSec}s")
                        },
                        leadingContent = { Icon(Icons.Outlined.Timer, null) },
                        modifier = Modifier.clickable { timeoutExpanded = true },
                    )
                    DropdownMenu(
                        expanded = timeoutExpanded,
                        onDismissRequest = { timeoutExpanded = false },
                    ) {
                        timeouts.forEach { (sec, label) ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    viewModel.setOverlayIdleTimeoutSec(sec)
                                    timeoutExpanded = false
                                },
                            )
                        }
                    }
                }
            }

            // ---- Appearance ----
            item { SettingsSectionHeader("Appearance") }
            item {
                val themes = listOf("system" to "Follow system", "light" to "Light", "dark" to "Dark")
                var expanded by remember { mutableStateOf(false) }
                Box {
                    ListItem(
                        headlineContent = { Text("Theme") },
                        supportingContent = { Text(themes.firstOrNull { it.first == theme }?.second ?: "System") },
                        leadingContent = { Icon(Icons.Outlined.Palette, null) },
                        modifier = Modifier.clickable { expanded = true },
                    )
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        themes.forEach { (key, label) ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                onClick = {
                                    viewModel.setTheme(key)
                                    expanded = false
                                },
                            )
                        }
                    }
                }
            }

            // ---- Privileged Execution (Shizuku) ----
            item { SettingsSectionHeader("Privileged Execution") }
            item {
                val (title, subtitle, granted) = when (shizukuState) {
                    ShizukuManager.State.READY -> Triple(
                        "Shizuku bridge",
                        "Connected — shell-level tools available",
                        true,
                    )
                    ShizukuManager.State.DENIED -> Triple(
                        "Shizuku bridge",
                        "Installed but permission denied — tap Grant",
                        false,
                    )
                    ShizukuManager.State.STARTING -> Triple(
                        "Shizuku bridge",
                        "Connecting…",
                        false,
                    )
                    else -> Triple(
                        "Shizuku bridge",
                        "Shizuku app not running — start it (ADB or root mode) to enable privileged tools",
                        false,
                    )
                }
                ListItem(
                    headlineContent = { Text(title) },
                    supportingContent = { Text(subtitle) },
                    leadingContent = { Icon(Icons.Outlined.Security, null) },
                    trailingContent = {
                        if (granted) {
                            Icon(
                                Icons.Outlined.CheckCircle,
                                contentDescription = "Connected",
                                tint = MaterialTheme.colorScheme.tertiary,
                            )
                        } else if (shizukuState == ShizukuManager.State.DENIED) {
                            TextButton(onClick = viewModel::requestShizukuPermission) { Text("Grant") }
                        }
                    },
                )
            }

            // ---- Integrations ----
            item { SettingsSectionHeader("Integrations") }
            item {
                OpenAIProviderSettingsSection(
                    baseUrl = openAiBaseUrl,
                    model = openAiModel,
                    apiKeyConfigured = openAiApiKeyConfigured,
                    message = openAiSettingsMessage,
                    onSave = viewModel::saveOpenAiProviderSettings,
                    onClearApiKey = viewModel::clearOpenAiApiKey,
                )
            }
            item {
                ListItem(
                    headlineContent = { Text("Google account") },
                    supportingContent = {
                        Text(
                            if (googleConnected) {
                                "Connected${googleEmail?.let { " as $it" } ?: ""} — Calendar, " +
                                    "Gmail, Docs, Sheets, Slides and YouTube tools enabled"
                            } else {
                                "Not connected — enables Calendar, Gmail, Docs, Sheets, " +
                                    "Slides and YouTube tools"
                            },
                        )
                    },
                    leadingContent = { Icon(Icons.Outlined.AccountCircle, null) },
                    trailingContent = {
                        if (googleConnected) {
                            TextButton(onClick = viewModel::disconnectGoogle) { Text("Disconnect") }
                        } else {
                            TextButton(
                                enabled = !googleBusy,
                                onClick = {
                                    context.findActivity()?.let(viewModel::connectGoogle)
                                },
                            ) {
                                Text(if (googleBusy) "Connecting…" else "Connect")
                            }
                        }
                    },
                )
            }
            item {
                val folderPicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocumentTree(),
                ) { uri -> uri?.let(viewModel::indexFolder) }
                ListItem(
                    headlineContent = { Text("Indexed files folder") },
                    supportingContent = {
                        Text(
                            if (indexedFolderName != null) {
                                "$indexedFolderName — $indexedFileCount file(s) indexed" +
                                    if (isIndexing) " (indexing…)" else ""
                            } else {
                                "Pick a folder so Copilot can search its text files"
                            },
                        )
                    },
                    leadingContent = { Icon(Icons.Outlined.Folder, null) },
                    trailingContent = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (indexedFolderName != null) {
                                TextButton(
                                    enabled = !isIndexing,
                                    onClick = viewModel::reindexFiles,
                                ) { Text("Reindex") }
                                TextButton(onClick = viewModel::clearFileIndex) { Text("Clear") }
                            }
                            TextButton(onClick = { folderPicker.launch(null) }) {
                                Text(if (indexedFolderName == null) "Choose" else "Change")
                            }
                        }
                    },
                )
            }

            // ---- Privacy Shield ----
            item { SettingsSectionHeader("Privacy Shield") }
            item {
                PrivacyShieldSection(
                    customPackages = protectedPackages,
                    builtInCount = SensitiveAppGuard.defaultProtectedPackages.size,
                    onAdd = viewModel::addProtectedPackage,
                    onRemove = viewModel::removeProtectedPackage,
                )
            }
            item {
                ChatHistoryItem(onClear = { confirmClearHistory = true })
            }
            item {
                PausedAppsSection(
                    packages = pausedPackages,
                    onAdd = viewModel::addPausedPackage,
                    onRemove = viewModel::removePausedPackage,
                )
            }

            // ---- About ----
            item { SettingsSectionHeader("About") }
            item {
                ListItem(
                    headlineContent = { Text("Android Copilot") },
                    supportingContent = { Text("Version 1.0.0 — Kotlin + Koog") },
                    leadingContent = { Icon(Icons.Outlined.Info, null) },
                )
            }
            item {
                ListItem(
                    headlineContent = { Text("Replay setup") },
                    supportingContent = { Text("Re-run the onboarding permission walkthrough") },
                    leadingContent = { Icon(Icons.Outlined.Assistant, null) },
                    trailingContent = {
                        TextButton(onClick = {
                            viewModel.replayOnboarding()
                            onReplayOnboarding()
                        }) {
                            Text("Start")
                        }
                    },
                )
            }
        }
        }
    }

    googleConnectMessage?.let { message ->
        AlertDialog(
            onDismissRequest = viewModel::consumeGoogleConnectMessage,
            title = { Text("Google account") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = viewModel::consumeGoogleConnectMessage) { Text("OK") }
            },
        )
    }

    if (confirmClearHistory) {
        AlertDialog(
            onDismissRequest = { confirmClearHistory = false },
            title = { Text("Clear chat history?") },
            text = {
                Text("Permanently deletes every saved Copilot conversation. This cannot be undone.")
            },
            dismissButton = {
                TextButton(onClick = { confirmClearHistory = false }) {
                    Text("Cancel")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearChatHistory()
                    confirmClearHistory = false
                }) {
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun ChatHistoryItem(onClear: () -> Unit) {
    ListItem(
        headlineContent = { Text("Clear chat history") },
        supportingContent = {
            Text("Permanently delete all saved conversations")
        },
        leadingContent = { Icon(Icons.Outlined.DeleteSweep, contentDescription = null) },
        trailingContent = {
            TextButton(onClick = onClear) {
                Text("Clear", color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@Composable
private fun PrivacyShieldSection(
    customPackages: Set<String>,
    builtInCount: Int,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    var showAddDialog by remember { mutableStateOf(false) }
    var packageInput by remember { mutableStateOf("") }

    Column {
        ListItem(
            headlineContent = { Text("Shield sensitive apps") },
            supportingContent = {
                Text("Built-in protected apps: $builtInCount • Custom: ${customPackages.size}")
            },
            leadingContent = { Icon(Icons.Outlined.Lock, contentDescription = null) },
        )

        Text(
            text = "Protected apps are excluded from screen text, screenshots, UI actions, and notifications. " +
                "Add custom package names below for apps not covered automatically.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )

        if (customPackages.isEmpty()) {
            Text(
                text = "No custom apps added.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        } else {
            customPackages.sorted().forEach { packageName ->
                ListItem(
                    headlineContent = { Text(packageName) },
                    supportingContent = { Text("Screen text, screenshots, UI actions, and notifications are blocked") },
                    leadingContent = { Icon(Icons.Outlined.Lock, contentDescription = null) },
                    trailingContent = {
                        IconButton(onClick = { onRemove(packageName) }) {
                            Icon(Icons.Outlined.Delete, contentDescription = "Remove protection")
                        }
                    },
                )
            }
        }

        TextButton(
            onClick = {
                packageInput = ""
                showAddDialog = true
            },
            modifier = Modifier.padding(start = 8.dp),
        ) {
            Text("Add protected package")
        }
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Protect package") },
            text = {
                OutlinedTextField(
                    value = packageInput,
                    onValueChange = { packageInput = it },
                    label = { Text("Package name") },
                    supportingText = { Text("Example: com.example.bank") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (packageInput.isNotBlank()) {
                            onAdd(packageInput)
                            showAddDialog = false
                        }
                    },
                    enabled = packageInput.isNotBlank(),
                ) {
                    Text("Add")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun PausedAppsSection(
    packages: Set<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    var showAddDialog by remember { mutableStateOf(false) }
    var packageInput by remember { mutableStateOf("") }

    Column {
        ListItem(
            headlineContent = { Text("Pause Copilot in apps") },
            supportingContent = {
                Text("Copilot ignores voice and text input while these apps are open")
            },
            leadingContent = { Icon(Icons.Outlined.PauseCircleOutline, contentDescription = null) },
        )

        if (packages.isEmpty()) {
            Text(
                text = "No apps paused.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        } else {
            packages.sorted().forEach { packageName ->
                ListItem(
                    headlineContent = { Text(packageName) },
                    supportingContent = { Text("Copilot stays silent while this app is open") },
                    leadingContent = { Icon(Icons.Outlined.PauseCircleOutline, contentDescription = null) },
                    trailingContent = {
                        IconButton(onClick = { onRemove(packageName) }) {
                            Icon(Icons.Outlined.Delete, contentDescription = "Remove pause")
                        }
                    },
                )
            }
        }

        TextButton(
            onClick = {
                packageInput = ""
                showAddDialog = true
            },
            modifier = Modifier.padding(start = 8.dp),
        ) {
            Text("Pause an app")
        }
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Pause Copilot in app") },
            text = {
                OutlinedTextField(
                    value = packageInput,
                    onValueChange = { packageInput = it },
                    label = { Text("Package name") },
                    supportingText = { Text("Example: com.example.bank") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (packageInput.isNotBlank()) {
                            onAdd(packageInput)
                            showAddDialog = false
                        }
                    },
                    enabled = packageInput.isNotBlank(),
                ) {
                    Text("Add")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) {
                    Text("Cancel")
                }
            },
        )
    }
}

@Composable
private fun WakeWordPhrasesSection(
    phrases: Set<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onReset: () -> Unit,
) {
    var showAddDialog by remember { mutableStateOf(false) }
    var phraseInput by remember { mutableStateOf("") }

    Column {
        ListItem(
            headlineContent = { Text("Wake word phrases") },
            supportingContent = { Text("${phrases.size} active phrase${if (phrases.size == 1) "" else "s"}") },
            leadingContent = { Icon(Icons.Outlined.RecordVoiceOver, contentDescription = null) },
        )
        Text(
            text = "Phrases that wake Copilot. Each phrase is matched case-insensitively anywhere in a spoken utterance.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        )
        phrases.sorted().forEach { phrase ->
            ListItem(
                headlineContent = { Text(phrase) },
                leadingContent = { Icon(Icons.Outlined.Mic, contentDescription = null) },
                trailingContent = {
                    IconButton(
                        onClick = { onRemove(phrase) },
                        enabled = phrases.size > 1,
                    ) {
                        Icon(Icons.Outlined.Delete, contentDescription = "Remove phrase")
                    }
                },
            )
        }
        Row(
            modifier = Modifier.padding(start = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TextButton(onClick = { phraseInput = ""; showAddDialog = true }) {
                Text("Add phrase")
            }
            if (phrases != CopilotPreferences.DEFAULT_WAKE_WORD_PHRASES) {
                TextButton(onClick = onReset) {
                    Text("Reset defaults")
                }
            }
        }
    }

    if (showAddDialog) {
        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = { Text("Add wake phrase") },
            text = {
                OutlinedTextField(
                    value = phraseInput,
                    onValueChange = { phraseInput = it },
                    label = { Text("Phrase") },
                    supportingText = { Text("Example: hey copilot") },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (phraseInput.isNotBlank()) {
                            onAdd(phraseInput.trim().lowercase())
                            showAddDialog = false
                        }
                    },
                    enabled = phraseInput.isNotBlank(),
                ) { Text("Add") }
            },
            dismissButton = {
                TextButton(onClick = { showAddDialog = false }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun OpenAIProviderSettingsSection(
    baseUrl: String,
    model: String,
    apiKeyConfigured: Boolean,
    message: String?,
    onSave: (String, String, String) -> Unit,
    onClearApiKey: () -> Unit,
) {
    var endpoint by remember(baseUrl) { mutableStateOf(baseUrl) }
    var modelId by remember(model) { mutableStateOf(model) }
    var apiKey by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("OpenAI-compatible provider", style = MaterialTheme.typography.titleSmall)
        Text(
            text = if (apiKeyConfigured) "API key saved on this device" else "API key not configured",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
        )
        OutlinedTextField(
            value = endpoint,
            onValueChange = { endpoint = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Base URL") },
            supportingText = { Text("For NVIDIA NIM: ${OpenAIProviderConfig.DEFAULT_BASE_URL}") },
            singleLine = true,
        )
        OutlinedTextField(
            value = modelId,
            onValueChange = { modelId = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Model ID") },
            singleLine = true,
        )
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(if (apiKeyConfigured) "Replace API key (optional)" else "API key") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            singleLine = true,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                onSave(endpoint, modelId, apiKey)
                apiKey = ""
            }) {
                Text("Save provider")
            }
            if (apiKeyConfigured) {
                TextButton(onClick = onClearApiKey) { Text("Forget key") }
            }
        }
        message?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
        }
        Text(
            text = "Requests go directly from this device to your provider. The API key is encrypted with Android Keystore.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
        )
    }
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Text(
        text = title,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

@Composable
private fun PermissionRow(
    icon: ImageVector,
    title: String,
    isGranted: Boolean,
    onFix: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = {
            Text(if (isGranted) "Granted" else "Not granted — tap to fix")
        },
        leadingContent = { Icon(icon, null) },
        trailingContent = {
            if (isGranted) {
                Icon(Icons.Outlined.CheckCircle, contentDescription = "Granted",
                    tint = MaterialTheme.colorScheme.tertiary)
            } else {
                TextButton(onClick = onFix) { Text("Fix") }
            }
        },
        modifier = Modifier.clickable(enabled = !isGranted, onClick = onFix),
    )
}

@Composable
private fun SwitchSettingRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        leadingContent = { Icon(icon, null) },
        trailingContent = {
            Switch(
                checked = checked,
                onCheckedChange = onToggle,
                enabled = enabled,
            )
        },
        modifier = Modifier.clickable(enabled = enabled) { onToggle(!checked) },
    )
}

@Composable
private fun DeviceAdminRow(status: String, onEnable: () -> Unit) {
    val enabled = status != "not enabled"
    ListItem(
        headlineContent = { Text("Device Administrator") },
        supportingContent = {
            Text(
                when (status) {
                    "device owner" -> "Device owner — lock, reboot and wipe available"
                    "profile owner" -> "Profile owner — lock, reboot and profile wipe available"
                    "device admin" -> "Active — screen lock available (reboot/shutdown need owner or Shizuku)"
                    else -> "Not enabled — tap to grant screen lock and power controls"
                },
            )
        },
        leadingContent = { Icon(Icons.Outlined.AdminPanelSettings, null) },
        trailingContent = {
            if (enabled) {
                Icon(
                    Icons.Outlined.CheckCircle,
                    contentDescription = "Enabled",
                    tint = MaterialTheme.colorScheme.tertiary,
                )
            } else {
                TextButton(onClick = onEnable) { Text("Enable") }
            }
        },
        modifier = Modifier.clickable(enabled = !enabled, onClick = onEnable),
    )
}

/** Returns "device owner" | "profile owner" | "device admin" | "not enabled". */
private fun deviceAdminStatus(context: android.content.Context): String {
    val dpm = context.getSystemService(DevicePolicyManager::class.java)
        ?: return "not enabled"
    val admin = ComponentName(context, CopilotDeviceAdminReceiver::class.java)
    return when {
        dpm.isDeviceOwnerApp(context.packageName) -> "device owner"
        dpm.isProfileOwnerApp(context.packageName) -> "profile owner"
        dpm.isAdminActive(admin) -> "device admin"
        else -> "not enabled"
    }
}

private fun deviceAdminActivationIntent(context: android.content.Context): Intent =
    Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
        putExtra(
            DevicePolicyManager.EXTRA_DEVICE_ADMIN,
            ComponentName(context, CopilotDeviceAdminReceiver::class.java),
        )
        putExtra(
            DevicePolicyManager.EXTRA_ADD_EXPLANATION,
            "Android Copilot uses device admin rights to lock the screen and, " +
                "when provisioned as device owner, reboot or wipe the device.",
        )
    }

@Composable
private fun BatteryOptimizationRow(isUnrestricted: Boolean, onFix: () -> Unit) {
    val enabled = isUnrestricted
    ListItem(
        headlineContent = { Text("Battery optimization") },
        supportingContent = {
            Text(
                if (enabled) {
                    "Exempt — Copilot can keep the assistant and wake word alive"
                } else {
                    "Not exempt — OEMs may kill Copilot in the background"
                },
            )
        },
        leadingContent = { Icon(Icons.Outlined.BatteryChargingFull, null) },
        trailingContent = {
            if (enabled) {
                Icon(
                    Icons.Outlined.CheckCircle,
                    contentDescription = "Exempt",
                    tint = MaterialTheme.colorScheme.tertiary,
                )
            } else {
                TextButton(onClick = onFix) { Text("Exempt") }
            }
        },
        modifier = Modifier.clickable(enabled = !enabled, onClick = onFix),
    )
}

private fun isIgnoringBatteryOptimizations(context: android.content.Context): Boolean {
    val power = context.getSystemService(PowerManager::class.java) ?: return true
    return power.isIgnoringBatteryOptimizations(context.packageName)
}

private val SPEECH_LANGUAGES = listOf(
    "en-US" to "English (US)",
    "en-GB" to "English (UK)",
    "es-ES" to "Spanish",
    "fr-FR" to "French",
    "de-DE" to "German",
    "it-IT" to "Italian",
    "pt-BR" to "Portuguese (Brazil)",
    "nl-NL" to "Dutch",
    "pl-PL" to "Polish",
    "ru-RU" to "Russian",
    "uk-UA" to "Ukrainian",
    "tr-TR" to "Turkish",
    "ar-SA" to "Arabic",
    "hi-IN" to "Hindi",
    "ja-JP" to "Japanese",
    "ko-KR" to "Korean",
    "zh-CN" to "Chinese (Simplified)",
    "id-ID" to "Indonesian",
    "vi-VN" to "Vietnamese",
    "th-TH" to "Thai",
)

private fun isCopilotAssistant(context: android.content.Context): Boolean {
    // The active assistant's VoiceInteractionService component is published in
    // Settings.Secure as "voice_interaction_service" (flattened ComponentName).
    val active = Settings.Secure.getString(
        context.contentResolver,
        "voice_interaction_service",
    ) ?: return false
    return active.startsWith(context.packageName)
}
