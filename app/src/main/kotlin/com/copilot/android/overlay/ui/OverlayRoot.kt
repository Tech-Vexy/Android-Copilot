package com.copilot.android.overlay.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.copilot.android.R
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.PendingAction
import com.copilot.android.core.PendingChoice
import com.copilot.android.core.RiskTier
import kotlinx.coroutines.delay

/**
 * Root Compose entry point for the overlay.
 *
 * Voice-first, human-in-the-loop design: a floating voice control stays
 * collapsed during normal conversations and expands only for pending
 * confirmations or choices. There is intentionally no chat history.
 *
 * @param onDrag called with (dx, dy) to let [com.copilot.android.overlay.OverlayManager] move the window.
 * @param onExpandedChanged notifies the manager to toggle focusability for IME input.
 */
@Composable
fun OverlayRoot(
    onDrag: (dx: Float, dy: Float) -> Unit,
    onExpandedChanged: (Boolean) -> Unit = {},
    viewModel: OverlayViewModel,
) {
    val isExpanded by viewModel.isExpanded.collectAsState()
    val messages by viewModel.messages.collectAsState()
    val pendingActions by viewModel.pendingActions.collectAsState()
    val pendingChoices by viewModel.pendingChoices.collectAsState()
    val planProgress by viewModel.planProgress.collectAsState()
    val isListening by viewModel.isListening.collectAsState()
    val isVoiceCaptureListening by viewModel.isVoiceCaptureListening.collectAsState()
    val isVoiceSessionActive by viewModel.isVoiceSessionActive.collectAsState()
    val isWakeWordListening by viewModel.isWakeWordListening.collectAsState()
    val isSpeaking by viewModel.isSpeaking.collectAsState()
    val isSending by viewModel.isSending.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val inferenceSource by viewModel.inferenceSource.collectAsState()
    val idleTimeoutSec by viewModel.idleTimeoutSec.collectAsState(initial = 30)
    val partialTranscript by viewModel.partialTranscript.collectAsState()
    val errorRetryText by viewModel.errorRetryText.collectAsState()

    // Latest agent reply — the only "message" the sheet displays.
    val lastAgentText = remember(messages) {
        messages.lastOrNull { !it.fromUser }?.text.orEmpty()
    }

    LaunchedEffect(isExpanded) {
        onExpandedChanged(isExpanded)
    }

    // Keep ordinary voice conversations on the floating control; only open
    // the sheet when an explicit user decision is required.
    // Key on the actual list sizes so the effect re-runs whenever a new item
    // is added even if the lists were already non-empty (a boolean isNotEmpty()
    // key would not fire again in that case).
    LaunchedEffect(pendingActions.size, pendingChoices.size) {
        if (pendingActions.isNotEmpty() || pendingChoices.isNotEmpty()) {
            viewModel.expand()
        } else {
            viewModel.collapse()
        }
    }

    Box(contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(
            visible = isExpanded,
            enter = expandVertically(expandFrom = Alignment.Bottom),
            exit = shrinkVertically(shrinkTowards = Alignment.Bottom),
        ) {
            BottomSheet(
                lastAgentText = lastAgentText,
                partialTranscript = partialTranscript,
                pendingActions = pendingActions,
                pendingChoices = pendingChoices,
                planProgress = planProgress,
                isListening = isListening,
                isVoiceCaptureListening = isVoiceCaptureListening,
                isWakeWordListening = isWakeWordListening,
                isSending = isSending,
                errorMessage = errorMessage,
                canRetryError = errorRetryText != null,
                inferenceSource = inferenceSource,
                idleTimeoutSec = idleTimeoutSec,
                onDrag = onDrag,
                onSend = viewModel::sendMessage,
                onMicToggle = viewModel::toggleMic,
                onConfirmAction = viewModel::confirmAction,
                onRejectAction = viewModel::rejectAction,
                onSelectChoice = viewModel::selectChoice,
                onDismissChoice = viewModel::dismissChoice,
                onSpeak = viewModel::speakMessage,
                onDismissError = viewModel::dismissError,
                onRetryError = viewModel::retryLastMessage,
                onClose = viewModel::collapse,
            )
        }

        if (!isExpanded) {
            CollapsedPill(
                isVoiceSessionActive = isVoiceSessionActive,
                isVoiceCaptureListening = isVoiceCaptureListening,
                isWakeWordListening = isWakeWordListening,
                isSpeaking = isSpeaking,
                isSending = isSending,
                pendingCount = pendingActions.size + pendingChoices.size,
                onDrag = onDrag,
                onTap = viewModel::onBubbleTap,
            )
        }
    }
}

@Composable
private fun CollapsedPill(
    isVoiceSessionActive: Boolean,
    isVoiceCaptureListening: Boolean,
    isWakeWordListening: Boolean,
    isSpeaking: Boolean,
    isSending: Boolean,
    pendingCount: Int,
    onDrag: (dx: Float, dy: Float) -> Unit,
    onTap: () -> Unit,
) {
    val pillColor by animateColorAsState(
        targetValue = when {
            pendingCount > 0 -> MaterialTheme.colorScheme.error
            isSending -> MaterialTheme.colorScheme.tertiary
            isSpeaking -> MaterialTheme.colorScheme.secondary
            isVoiceSessionActive || isVoiceCaptureListening -> MaterialTheme.colorScheme.tertiary
            else -> MaterialTheme.colorScheme.primary
        },
        animationSpec = tween(durationMillis = 220),
        label = "orb color",
    )
    val isActive =
        isVoiceSessionActive || isVoiceCaptureListening || isSpeaking || isSending || pendingCount > 0
    val orbScale by animateFloatAsState(
        targetValue = if (isActive) 1.04f else 1f,
        animationSpec = tween(durationMillis = 180),
        label = "orb scale",
    )

    Box(contentAlignment = Alignment.Center, modifier = Modifier.size(72.dp)) {
        if (isActive) {
            val pulseTransition = rememberInfiniteTransition(label = "orb pulse")
            val pulseScale by pulseTransition.animateFloat(
                initialValue = 0.88f,
                targetValue = 1.1f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1_100, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "orb pulse scale",
            )
            val pulseAlpha by pulseTransition.animateFloat(
                initialValue = 0.34f,
                targetValue = 0f,
                animationSpec = infiniteRepeatable(
                    animation = tween(durationMillis = 1_100, easing = FastOutSlowInEasing),
                    repeatMode = RepeatMode.Restart,
                ),
                label = "orb pulse alpha",
            )
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .graphicsLayer {
                        scaleX = pulseScale
                        scaleY = pulseScale
                        alpha = pulseAlpha
                    }
                    .border(1.5.dp, pillColor, CircleShape),
            )
        }

        FloatingActionButton(
            onClick = onTap,
            modifier = Modifier
                .size(60.dp)
                .graphicsLayer {
                    scaleX = orbScale
                    scaleY = orbScale
                }
                .semantics {
                    contentDescription = when {
                        pendingCount > 0 -> "Review pending actions"
                        isSending -> "Copilot is thinking"
                        isVoiceCaptureListening || isVoiceSessionActive -> "Stop voice command"
                        isSpeaking -> "Copilot is speaking"
                        isWakeWordListening -> "Listening for Hey Copilot"
                        else -> "Start voice command"
                    }
                }
                .pointerInput(onDrag) {
                    detectDragGestures { _, dragAmount ->
                        onDrag(dragAmount.x, dragAmount.y)
                    }
                },
            containerColor = Color.Transparent,
            contentColor = Color.White,
            shape = CircleShape,
            elevation = FloatingActionButtonDefaults.elevation(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(
                            listOf(
                                pillColor.copy(alpha = 0.84f),
                                pillColor.copy(alpha = 0.64f),
                                MaterialTheme.colorScheme.tertiary.copy(alpha = 0.76f),
                            ),
                        ),
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.68f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    isSending -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            color = Color.White,
                            strokeWidth = 2.dp,
                        )
                    }
                    isVoiceCaptureListening || isVoiceSessionActive || isSpeaking -> {
                        WaveformAnimation(Modifier.size(28.dp), color = Color.White)
                    }
                    else -> {
                        Surface(
                            modifier = Modifier.size(38.dp),
                            shape = CircleShape,
                            color = Color.White.copy(alpha = 0.82f),
                        ) {
                            Image(
                                painter = painterResource(R.drawable.ic_android_robot),
                                contentDescription = null,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(4.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BottomSheet(
    lastAgentText: String,
    partialTranscript: String,
    pendingActions: List<PendingAction>,
    pendingChoices: List<PendingChoice>,
    planProgress: OverlayViewModel.PlanProgress?,
    isListening: Boolean,
    isVoiceCaptureListening: Boolean,
    isWakeWordListening: Boolean,
    isSending: Boolean,
    errorMessage: String?,
    canRetryError: Boolean,
    inferenceSource: InferenceSource?,
    idleTimeoutSec: Int,
    onDrag: (dx: Float, dy: Float) -> Unit,
    onSend: (String) -> Unit,
    onMicToggle: () -> Unit,
    onConfirmAction: (String) -> Unit,
    onRejectAction: (String) -> Unit,
    onSelectChoice: (String, String) -> Unit,
    onDismissChoice: (String) -> Unit,
    onSpeak: (String) -> Unit,
    onDismissError: () -> Unit,
    onRetryError: () -> Unit,
    onClose: () -> Unit,
) {
    var inputText by remember { mutableStateOf("") }
    val screenWidthDp = LocalConfiguration.current.screenWidthDp

    // Collapse back to the pill after an idle period with nothing pending.
    LaunchedEffect(
        isVoiceCaptureListening, isSending, pendingActions.isEmpty(), pendingChoices.isEmpty(),
        inputText.isEmpty(), idleTimeoutSec,
    ) {
        if (idleTimeoutSec > 0 &&
            !isVoiceCaptureListening &&
            !isSending &&
            pendingActions.isEmpty() &&
            pendingChoices.isEmpty() &&
            inputText.isEmpty()
        ) {
            delay(idleTimeoutSec * 1000L)
            onClose()
        }
    }

    Surface(
        modifier = Modifier
            .width((screenWidthDp - 32).dp)
            .shadow(16.dp, RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
            .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
        ),
        tonalElevation = 8.dp,
    ) {
        Column {
            // Drag handle + header — dragging here moves the overlay window.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp)
                    .pointerInput(Unit) {
                        detectDragGestures { _, dragAmount ->
                            onDrag(dragAmount.x, dragAmount.y)
                        }
                    },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp, 4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)),
                )
                Spacer(Modifier.width(8.dp))
                Surface(
                    modifier = Modifier.size(24.dp),
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface,
                ) {
                    Image(
                        painter = painterResource(R.drawable.ic_android_robot),
                        contentDescription = null,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(3.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Copilot",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                inferenceSource?.let { InferenceSourceBadge(it) }
                IconButton(onClick = onClose, modifier = Modifier.size(32.dp)) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Collapse Copilot",
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            // Status line: listening transcript / thinking / latest reply
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                when {
                    isListening -> {
                        WaveformAnimation(Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = partialTranscript.ifBlank {
                                if (isWakeWordListening) "Listening for Hey Copilot…" else "Listening…"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.tertiary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    isSending -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = "Working…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    else -> {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = lastAgentText.ifBlank { "Say “Hey Copilot” or tap the mic" },
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (lastAgentText.isBlank()) {
                                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (lastAgentText.isNotBlank()) {
                            IconButton(
                                onClick = { onSpeak(lastAgentText) },
                                modifier = Modifier
                                    .size(28.dp)
                                    .semantics { contentDescription = "Read response aloud" },
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.VolumeUp,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                                )
                            }
                        }
                    }
                }
            }

            if (isSending) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // Plan progress ("step x/y — goal")
            if (planProgress != null && planProgress.totalSteps > 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${planProgress.goal} — step ${planProgress.currentStep}/${planProgress.totalSteps}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
                LinearProgressIndicator(
                    progress = {
                        (planProgress.currentStep.toFloat() / planProgress.totalSteps)
                            .coerceIn(0f, 1f)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                )
            }

            // Error banner
            if (errorMessage != null) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    shape = RoundedCornerShape(8.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (canRetryError) {
                            IconButton(onClick = onRetryError, modifier = Modifier.size(24.dp)) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = "Retry last message",
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                        IconButton(onClick = onDismissError, modifier = Modifier.size(24.dp)) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss error",
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }
                }
            }

            // Pending confirmations / choices — the human-in-the-loop surface.
            if (pendingActions.isNotEmpty() || pendingChoices.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    pendingActions.forEach { action ->
                        PendingActionCard(
                            action = action,
                            onConfirm = { onConfirmAction(action.id) },
                            onReject = { onRejectAction(action.id) },
                        )
                    }
                    pendingChoices.forEach { choice ->
                        PendingChoiceCard(
                            choice = choice,
                            enabled = !isSending,
                            onSelect = { optionId -> onSelectChoice(choice.id, optionId) },
                            onDismiss = { onDismissChoice(choice.id) },
                        )
                    }
                }
            }

            HorizontalDivider()

            // Compact input row — commands can be typed, but voice is primary.
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = { inputText = it },
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = "Type a command" },
                    placeholder = {
                        Text(
                            partialTranscript.ifBlank { "Command…" },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    },
                    singleLine = true,
                    enabled = !isSending,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Send,
                    ),
                    keyboardActions = KeyboardActions(onSend = {
                        if (inputText.isNotBlank() && !isSending) {
                            onSend(inputText.trim())
                            inputText = ""
                        }
                    }),
                    shape = RoundedCornerShape(20.dp),
                )
                Spacer(Modifier.width(8.dp))
                IconButton(
                    onClick = onMicToggle,
                    modifier = Modifier
                        .size(40.dp)
                        .semantics {
                            contentDescription = if (isVoiceCaptureListening) "Stop listening" else "Speak"
                        },
                ) {
                    Icon(
                        imageVector = Icons.Default.Mic,
                        contentDescription = null,
                        tint = if (isListening) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.onSurface,
                    )
                }
                if (inputText.isNotBlank()) {
                    IconButton(
                        onClick = {
                            if (!isSending) {
                                onSend(inputText.trim())
                                inputText = ""
                            }
                        },
                        enabled = !isSending,
                        modifier = Modifier
                            .size(40.dp)
                            .semantics { contentDescription = "Send command" },
                    ) {
                        Icon(
                            imageVector = Icons.Default.Send,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PendingActionCard(
    action: PendingAction,
    onConfirm: () -> Unit,
    onReject: () -> Unit,
) {
    val isIrreversible = action.risk == RiskTier.IRREVERSIBLE
    val containerColor = if (isIrreversible) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.tertiaryContainer
    }
    val contentColor = if (isIrreversible) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }

    Surface(
        color = containerColor,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.WarningAmber,
                    contentDescription = null,
                    tint = contentColor,
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = if (isIrreversible) "Confirm irreversible action" else "Confirm action",
                    style = MaterialTheme.typography.labelMedium,
                    color = contentColor,
                )
            }
            Text(
                text = action.title,
                style = MaterialTheme.typography.bodySmall,
                color = contentColor,
            )
            if (action.detail.isNotBlank() && !action.title.contains(action.detail)) {
                Text(
                    text = action.detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.85f),
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                OutlinedButton(
                    onClick = onReject,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text("Cancel")
                }
                Button(
                    onClick = onConfirm,
                    colors = if (isIrreversible) {
                        ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        )
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text("Confirm")
                }
            }
        }
    }
}

@Composable
private fun PendingChoiceCard(
    choice: PendingChoice,
    enabled: Boolean,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = choice.question,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onDismiss, enabled = enabled) {
                    Text("Dismiss", style = MaterialTheme.typography.labelSmall)
                }
            }
            choice.options.forEach { option ->
                OutlinedButton(
                    onClick = { onSelect(option.id) },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.Start,
                    ) {
                        Text(option.label, style = MaterialTheme.typography.bodySmall)
                        if (option.detail.isNotBlank()) {
                            Text(
                                option.detail,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InferenceSourceBadge(source: InferenceSource) {
    val (label, color) = when (source) {
        InferenceSource.CLOUD ->
            "Cloud" to MaterialTheme.colorScheme.secondary
        InferenceSource.UNAVAILABLE ->
            "Offline" to MaterialTheme.colorScheme.error
    }
    Surface(
        color = color.copy(alpha = 0.15f),
        shape = RoundedCornerShape(8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
