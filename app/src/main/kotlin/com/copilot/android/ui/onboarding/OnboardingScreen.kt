package com.copilot.android.ui.onboarding

import android.Manifest
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.copilot.android.R
import com.copilot.android.service.CopilotAccessibilityService
import com.copilot.android.service.CopilotDeviceAdminReceiver
import com.copilot.android.service.CopilotNotificationListenerService
import com.copilot.android.service.CopilotService
import com.copilot.android.ui.theme.glassBackground

/**
 * Multi-step onboarding that walks the user through all required permissions.
 * Steps are skipped if the permission is already granted.
 *
 * Steps:
 *   0 — Welcome
 *   1 — Accessibility Service
 *   2 — Notification Listener
 *   3 — Overlay (SYSTEM_ALERT_WINDOW)
 *   4 — Runtime permissions (Mic, Contacts, Phone)
 *   5 — Wake word toggle
 *   6 — Firebase / inference status
 */
@Composable
fun OnboardingScreen(
    onComplete: () -> Unit,
    viewModel: OnboardingViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val currentStep by viewModel.currentStep.collectAsState()
    val steps = onboardingSteps()
    var resumeTick by remember { mutableIntStateOf(0) }
    // Steps the user has already seen — prevents auto-skip from bouncing
    // them forward again if they navigate back to a granted step.
    val visitedSteps = remember { mutableStateOf(setOf<Int>()) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        viewModel.onPermissionsResult(results)
    }

    LaunchedEffect(currentStep) {
        visitedSteps.value = visitedSteps.value + currentStep
        if (currentStep >= steps.size) onComplete()
    }

    Scaffold(containerColor = Color.Transparent) { padding ->
        AnimatedContent(
            targetState = currentStep,
            transitionSpec = {
                slideInHorizontally { it } togetherWith slideOutHorizontally { -it }
            },
            label = "onboarding_step",
            modifier = Modifier
                .fillMaxSize()
                .glassBackground()
                .padding(padding),
        ) { step ->
            if (step < steps.size) {
                OnboardingStepPage(
                    step = steps[step],
                    stepIndex = step,
                    totalSteps = steps.size,
                    onBack = viewModel::previous,
                    isFirstVisit = step !in visitedSteps.value,
                    onPrimary = {
                        val s = steps[step]
                        when (step) {
                            1 -> { // Accessibility
                                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                context.startActivity(intent)
                            }
                            2 -> { // Notification Listener
                                val intent = Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS")
                                context.startActivity(intent)
                            }
                            3 -> { // Overlay
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                                context.startActivity(intent)
                            }
                            4 -> { // Runtime permissions
                                permissionsLauncher.launch(arrayOf(
                                    Manifest.permission.RECORD_AUDIO,
                                    Manifest.permission.READ_CONTACTS,
                                    Manifest.permission.CALL_PHONE,
                                    Manifest.permission.SEND_SMS,
                                ))
                            }
                            5 -> { // Device admin
                                val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                                    putExtra(
                                        DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                                        ComponentName(context, CopilotDeviceAdminReceiver::class.java),
                                    )
                                    putExtra(
                                        DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                                        "Android Copilot uses device admin rights to lock the screen " +
                                            "and, when provisioned as device owner, reboot or wipe the device.",
                                    )
                                }
                                context.startActivity(intent)
                            }
                            6 -> { // Wake word toggle
                                viewModel.setWakeWordEnabled(true)
                                viewModel.advance()
                            }
                            else -> viewModel.advance()
                        }
                    },
                    onSkip = viewModel::advance,
                    isAlreadyGranted = remember(step, resumeTick) {
                        when (step) {
                            1 -> CopilotAccessibilityService.isConnected
                            2 -> CopilotNotificationListenerService.isPermissionGranted(context)
                            3 -> Settings.canDrawOverlays(context)
                            5 -> isDeviceAdminActive(context)
                            else -> false
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun OnboardingStepPage(
    step: OnboardingStep,
    stepIndex: Int,
    totalSteps: Int,
    onBack: () -> Unit,
    onPrimary: () -> Unit,
    onSkip: () -> Unit,
    isAlreadyGranted: Boolean,
    isFirstVisit: Boolean,
) {
    var wasGranted by remember { mutableStateOf(isAlreadyGranted) }
    LaunchedEffect(isAlreadyGranted, isFirstVisit) {
        // Auto-advance when the permission is already granted on first visit,
        // or when it becomes granted while the user is on this step — but not
        // when navigating back to an already-granted step.
        val shouldAdvance = isAlreadyGranted && (isFirstVisit || !wasGranted)
        wasGranted = isAlreadyGranted
        if (shouldAdvance) onSkip()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Progress + step indicator
        Column {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (stepIndex > 0) {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back",
                        )
                    }
                } else {
                    Spacer(Modifier.size(48.dp))
                }
                Text(
                    text = "Step ${stepIndex + 1} of $totalSteps",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.size(48.dp))
            }
            LinearProgressIndicator(
                progress = { (stepIndex + 1f) / totalSteps },
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Spacer(Modifier.height(24.dp))

        // Icon + content
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier.weight(1f),
        ) {
            if (stepIndex == 0) {
                Surface(
                    modifier = Modifier.size(112.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_android_robot),
                        contentDescription = "Android Robot logo",
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(14.dp),
                    )
                }
            } else {
                Icon(
                    imageVector = step.icon,
                    contentDescription = null,
                    modifier = Modifier.size(80.dp),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(24.dp))
            Text(
                text = step.title,
                style = MaterialTheme.typography.titleLarge,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(16.dp))
            Text(
                text = step.description,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
            )
            if (step.whyExplanation.isNotBlank()) {
                Spacer(Modifier.height(16.dp))
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text(
                        text = "Why: ${step.whyExplanation}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }

        // Actions
        Column {
            Button(
                onClick = onPrimary,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(step.primaryLabel)
            }
            if (step.isSkippable) {
                Spacer(Modifier.height(8.dp))
                TextButton(
                    onClick = onSkip,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("Skip for now")
                }
            }
        }
    }
}

data class OnboardingStep(
    val title: String,
    val description: String,
    val whyExplanation: String = "",
    val icon: ImageVector,
    val primaryLabel: String,
    val isSkippable: Boolean = false,
)

@Composable
private fun onboardingSteps(): List<OnboardingStep> = listOf(
    OnboardingStep(
        title = "Welcome to Android Copilot",
        description = "Your AI assistant that understands your device, automates tasks, and remembers your preferences.",
        icon = Icons.Outlined.SmartToy,
        primaryLabel = "Get Started",
        isSkippable = false,
    ),
    OnboardingStep(
        title = "Accessibility Access",
        description = "Allows Copilot to read what's on screen and control your device on your behalf.",
        whyExplanation = "Required to navigate apps, click buttons, and understand screen content.",
        icon = Icons.Outlined.Accessibility,
        primaryLabel = "Open Accessibility Settings",
        isSkippable = false,
    ),
    OnboardingStep(
        title = "Notification Access",
        description = "Allows Copilot to read, dismiss, and reply to your notifications.",
        whyExplanation = "Required for 'What are my notifications?' and inline replies.",
        icon = Icons.Outlined.Notifications,
        primaryLabel = "Open Notification Settings",
        isSkippable = true,
    ),
    OnboardingStep(
        title = "Display Over Other Apps",
        description = "Allows the Copilot bubble to appear on top of any app.",
        whyExplanation = "Required for the floating chat overlay.",
        icon = Icons.Outlined.Layers,
        primaryLabel = "Grant Permission",
        isSkippable = false,
    ),
    OnboardingStep(
        title = "Microphone, Contacts & Phone",
        description = "Required to hear your voice commands, search contacts, and make calls.",
        icon = Icons.Outlined.Mic,
        primaryLabel = "Grant Permissions",
        isSkippable = false,
    ),
    OnboardingStep(
        title = "Device Administrator (Optional)",
        description = "Lets Copilot lock the screen and, on supported setups, reboot or shut down the device.",
        whyExplanation = "Standard device admin enables screen locking. Reboot, shutdown and wipe additionally need device-owner provisioning or a running Shizuku bridge.",
        icon = Icons.Outlined.AdminPanelSettings,
        primaryLabel = "Enable Device Admin",
        isSkippable = true,
    ),
    OnboardingStep(
        title = "Hey Copilot — Wake Word",
        description = "Say 'Hey Copilot' from any screen to activate voice mode hands-free.",
        whyExplanation = "Wake-word detection runs entirely on-device. Note: continuous microphone access has a battery impact.",
        icon = Icons.Outlined.RecordVoiceOver,
        primaryLabel = "Enable Wake Word",
        isSkippable = true,
    ),
    OnboardingStep(
        title = "AI Inference Setup",
        description = "Copilot uses Gemini 4 Hydrogen in the cloud for assistant responses.",
        icon = Icons.Outlined.Cloud,
        primaryLabel = "Done — Start Copilot",
        isSkippable = false,
    ),
)

private fun isDeviceAdminActive(context: android.content.Context): Boolean {
    val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
    return dpm.isAdminActive(
        ComponentName(context, CopilotDeviceAdminReceiver::class.java),
    )
}
