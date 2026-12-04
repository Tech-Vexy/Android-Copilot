package com.copilot.android.overlay.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.outlined.AddComment
import androidx.compose.material.icons.outlined.VolumeUp
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.copilot.android.R
import com.copilot.android.core.ChatMessage
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.PendingAction
import com.copilot.android.core.PendingChoice
import com.copilot.android.core.RiskTier
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Root Compose entry point for the overlay.
 * Manages the collapsed/expanded state.
 *
 * @param onDrag called with (dx, dy) to let [OverlayManager] move the window.
 * @param onExpandedChanged notifies [OverlayManager] to toggle focusability for IME input.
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
    val isSending by viewModel.isSending.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()
    val inferenceSource by viewModel.inferenceSource.collectAsState()
    val idleTimeoutSec by viewModel.idleTimeoutSec.collectAsState(initial = 30)
    // Fix #6: show live partial transcript hint in the input field while listening.
    val partialTranscript by viewModel.partialTranscript.collectAsState()

    LaunchedEffect(isExpanded) {
        onExpandedChanged(isExpanded)
    }

    // Auto-open the panel when the agent is working or needs a decision, so
    // wake-word and voice-initiated flows are visible without a manual tap.
    LaunchedEffect(isSending, pendingActions.isNotEmpty(), pendingChoices.isNotEmpty()) {
        if (isSending || pendingActions.isNotEmpty() || pendingChoices.isNotEmpty()) {
            viewModel.expand()
        }
    }

    Box(contentAlignment = Alignment.BottomEnd) {
        AnimatedVisibility(
            visible = isExpanded,
            enter = expandVertically(expandFrom = Alignment.Bottom),
            exit = shrinkVertically(shrinkTowards = Alignment.Bottom),
        ) {
            ExpandedPanel(
                messages = messages,
                pendingActions = pendingActions,
                pendingChoices = pendingChoices,
                planProgress = planProgress,
                isListening = isListening,
                isSending = isSending,
                errorMessage = errorMessage,
                inferenceSource = inferenceSource,
                idleTimeoutSec = idleTimeoutSec,
                partialTranscript = partialTranscript,
                onSend = viewModel::sendMessage,
                onMicToggle = viewModel::toggleMic,
                onConfirmAction = viewModel::confirmAction,
                onRejectAction = viewModel::rejectAction,
                onSelectChoice = viewModel::selectChoice,
                onDismissChoice = viewModel::dismissChoice,
                onNewSession = viewModel::startNewSession,
                onSpeak = viewModel::speakMessage,
                onDismissError = viewModel::dismissError,
                onClose = viewModel::collapse,
            )
        }

        if (!isExpanded) {
            CollapsedFab(
                isListening = isListening,
                pendingCount = pendingActions.size,
                onDrag = onDrag,
                onTap = {
                    viewModel.expand()
                    // Voice-first: start listening on tap, but don't interrupt
                    // an in-progress wake-word capture.
                    if (!isListening) viewModel.toggleMic()
                },
            )
        }
    }
}

@Composable
private fun CollapsedFab(
    isListening: Boolean,
    pendingCount: Int,
    onDrag: (Float, Float) -> Unit,
    onTap: () -> Unit,
) {
    val fabColor = when {
        pendingCount > 0 -> MaterialTheme.colorScheme.error
        isListening -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }

    FloatingActionButton(
        onClick = onTap,
        modifier = Modifier
            .size(56.dp)
            .semantics {
                contentDescription = if (isListening) "Stop voice chat" else "Start voice chat"
            }
            .pointerInput(Unit) {
                detectDragGestures { _, dragAmount ->
                    onDrag(dragAmount.x, dragAmount.y)
                }
            },
        containerColor = fabColor,
        contentColor = Color.White,
        shape = CircleShape,
        elevation = FloatingActionButtonDefaults.elevation(8.dp),
    ) {
        if (isListening) {
            WaveformAnimation(Modifier.size(28.dp))
        } else {
            Surface(
                modifier = Modifier.size(40.dp),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surface,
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

@Composable
private fun ExpandedPanel(
    messages: List<ChatMessage>,
    pendingActions: List<PendingAction>,
    pendingChoices: List<PendingChoice>,
    planProgress: OverlayViewModel.PlanProgress?,
    isListening: Boolean,
    isSending: Boolean,
    errorMessage: String?,
    inferenceSource: InferenceSource?,
    idleTimeoutSec: Int,
    partialTranscript: String,
    onSend: (String) -> Unit,
    onMicToggle: () -> Unit,
    onConfirmAction: (String) -> Unit,
    onRejectAction: (String) -> Unit,
    onSelectChoice: (String, String) -> Unit,
    onDismissChoice: (String) -> Unit,
    onNewSession: () -> Unit,
    onSpeak: (String) -> Unit,
    onDismissError: () -> Unit,
    onClose: () -> Unit,
) {
    var inputText by remember { mutableStateOf("") }
    var interactionTick by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    LaunchedEffect(messages.size, pendingActions.size) {
        if (messages.isNotEmpty()) {
            scope.launch { listState.animateScrollToItem(messages.size - 1) }
        }
        interactionTick++
    }

    LaunchedEffect(
        interactionTick,
        isListening,
        isSending,
        pendingActions.isEmpty(),
        pendingChoices.isEmpty(),
        inputText.isEmpty(),
        idleTimeoutSec,
    ) {
        if (idleTimeoutSec > 0 &&
            !isListening &&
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
            .width(340.dp)
            .heightIn(max = 520.dp)
            .shadow(16.dp, RoundedCornerShape(20.dp))
            .clip(RoundedCornerShape(20.dp)),
        // Frosted glass: translucent fill lets the blurred backdrop show
        // through; the hairline border acts as the glass edge highlight.
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.74f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        tonalElevation = 8.dp,
    ) {
        Column {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        modifier = Modifier.size(28.dp),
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
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    inferenceSource?.let { source ->
                        Spacer(Modifier.width(8.dp))
                        InferenceSourceBadge(source)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = {
                            interactionTick++
                            onNewSession()
                        },
                        modifier = Modifier.semantics { contentDescription = "New conversation" },
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AddComment,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.semantics { contentDescription = "Close Copilot panel" },
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
            }

            if (isSending) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            // Model-reported plan progress ("step x/y — goal")
            if (planProgress != null && planProgress.totalSteps > 0) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = planProgress.goal,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                            maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "step ${planProgress.currentStep}/${planProgress.totalSteps}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    Spacer(Modifier.height(2.dp))
                    LinearProgressIndicator(
                        progress = {
                            (planProgress.currentStep.toFloat() / planProgress.totalSteps)
                                .coerceIn(0f, 1f)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // Error banner
            if (errorMessage != null) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f),
                        )
                        IconButton(
                            onClick = onDismissError,
                            modifier = Modifier.size(24.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Dismiss error",
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }

            // Conversation
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (messages.isEmpty() && !isListening) {
                    item {
                        EmptyChatSuggestions(
                            onSuggestionClick = { suggestion ->
                                interactionTick++
                                onSend(suggestion)
                            }
                        )
                    }
                }
                items(messages, key = { it.id }) { msg ->
                    ChatBubble(
                        message = msg,
                        onSpeak = {
                            interactionTick++
                            onSpeak(msg.text)
                        },
                    )
                }
                if (isListening) {
                    item { ListeningIndicator() }
                }
            }

            // Disambiguation choice cards (contacts / SIMs / apps)
            if (pendingChoices.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    pendingChoices.forEach { choice ->
                        PendingChoiceCard(
                            choice = choice,
                            enabled = !isSending,
                            onSelect = { optionId ->
                                interactionTick++
                                onSelectChoice(choice.id, optionId)
                            },
                            onDismiss = {
                                interactionTick++
                                onDismissChoice(choice.id)
                            },
                        )
                    }
                }
            }

            // Pending action confirmation cards
            if (pendingActions.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    pendingActions.forEach { action ->
                        PendingActionCard(
                            action = action,
                            onConfirm = {
                                interactionTick++
                                onConfirmAction(action.id)
                            },
                            onReject = {
                                interactionTick++
                                onRejectAction(action.id)
                            },
                        )
                    }
                }
            }

            HorizontalDivider()

            // Input row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = {
                        inputText = it
                        interactionTick++
                    },
                    modifier = Modifier
                        .weight(1f)
                        .semantics { contentDescription = "Type a message" },
                    placeholder = { Text(partialTranscript.ifBlank { "Ask anything…" }) },
                    maxLines = 3,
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
                    shape = RoundedCornerShape(24.dp),
                )
                Spacer(Modifier.width(8.dp))
                IconButton(
                    onClick = {
                        interactionTick++
                        onMicToggle()
                    },
                    modifier = Modifier
                        .size(44.dp)
                        .semantics { contentDescription = if (isListening) "Stop listening" else "Speak" },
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
                            .size(44.dp)
                            .semantics { contentDescription = "Send message" },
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
private fun EmptyChatSuggestions(onSuggestionClick: (String) -> Unit) {
    val suggestions = listOf(
        "What's on my screen?",
        "Read notifications",
        "Check battery & WiFi",
    )
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "Try asking Copilot:",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
        )
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            suggestions.forEach { prompt ->
                SuggestionChip(
                    onClick = { onSuggestionClick(prompt) },
                    label = { Text(prompt, style = MaterialTheme.typography.labelSmall) },
                )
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
private fun ChatBubble(
    message: ChatMessage,
    onSpeak: () -> Unit,
) {
    val alignment = if (message.fromUser) Alignment.End else Alignment.Start
    val bubbleColor = if (message.fromUser)
        MaterialTheme.colorScheme.primary.copy(alpha = 0.92f)
    else
        MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.8f)

    val textColor = if (message.fromUser)
        MaterialTheme.colorScheme.onPrimary
    else
        MaterialTheme.colorScheme.onSecondaryContainer

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = alignment,
    ) {
        Surface(
            color = bubbleColor,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
            shape = RoundedCornerShape(
                topStart = if (message.fromUser) 16.dp else 4.dp,
                topEnd = if (message.fromUser) 4.dp else 16.dp,
                bottomStart = 16.dp,
                bottomEnd = 16.dp,
            ),
            modifier = Modifier.widthIn(max = 270.dp),
        ) {
            Row(
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            ) {
                Text(
                    text = message.text.ifBlank { "…" },
                    color = textColor,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!message.fromUser && message.text.isNotBlank()) {
                    Spacer(Modifier.width(4.dp))
                    IconButton(
                        onClick = onSpeak,
                        modifier = Modifier
                            .size(20.dp)
                            .semantics { contentDescription = "Read response aloud" },
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.VolumeUp,
                            contentDescription = null,
                            tint = textColor.copy(alpha = 0.7f),
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InferenceSourceBadge(source: InferenceSource) {
    val (label, color) = when (source) {
        InferenceSource.ON_DEVICE ->
            "On-device" to MaterialTheme.colorScheme.tertiary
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

@Composable
private fun ListeningIndicator() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(vertical = 4.dp),
    ) {
        WaveformAnimation(Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(
            text = "Listening…",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.tertiary,
        )
    }
}
