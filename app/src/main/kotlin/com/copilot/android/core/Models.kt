package com.copilot.android.core

/**
 * Central model definitions shared across the app.
 * This file contains value objects that are small enough not to warrant
 * dedicated files.
 */

/** A contact match result used by the Device Action Agent. */
data class Contact(
    val id: String,
    val displayName: String,
    val phoneNumbers: List<PhoneEntry>,
    val photoUri: String? = null,
) {
    val primaryNumber: String? get() = phoneNumbers.firstOrNull()?.number
}

data class PhoneEntry(
    val number: String,
    val label: String, // "mobile", "work", "home", "other"
    val isPrimary: Boolean = false,
)

/** Summary of a live notification for the agent context. */
data class NotificationSummary(
    val key: String,
    val appLabel: String,
    val packageName: String,
    val title: String,
    val content: String,
    val timestamp: Long,
    val isClearable: Boolean,
    val hasRemoteInput: Boolean = false,
    /** Titles of tappable action buttons (e.g. "Archive", "Reply", "Delete"). */
    val actionLabels: List<String> = emptyList(),
)

/** Where the inference for a response came from. */
enum class InferenceSource { ON_DEVICE, CLOUD, UNAVAILABLE }

/** Streamed agent response events. */
sealed interface AgentEvent {
    data class Token(val text: String) : AgentEvent
    data class ResponseComplete(
        val fullText: String,
        val source: InferenceSource,
    ) : AgentEvent
    data class ToolCall(val toolName: String, val args: Map<String, String>) : AgentEvent
    data class NeedsChoice(val question: String, val options: List<ChoiceOption>) : AgentEvent
    /** Model-reported plan progress, e.g. "step 2 of 5". */
    data class ProgressUpdate(
        val goal: String,
        val currentStep: Int,
        val totalSteps: Int,
    ) : AgentEvent
    data class NeedsConfirmation(
        val actionId: String,
        val title: String,
        val detail: String,
        val irreversible: Boolean,
    ) : AgentEvent
    data class Error(val userMessage: String, val cause: Throwable? = null) : AgentEvent
}

data class ChoiceOption(val id: String, val label: String, val detail: String = "")

/** A disambiguation prompt parked by the agent — rendered as tappable options. */
data class PendingChoice(
    val id: String,
    val question: String,
    val options: List<ChoiceOption>,
    val createdAt: Long = System.currentTimeMillis(),
)

/** Risk tier used by the confirmation gate. */
enum class RiskTier { SAFE, CONFIRM, IRREVERSIBLE }

/** An action that the agent wants to execute, subject to confirmation. */
data class PendingAction(
    val id: String,
    val toolName: String,
    val title: String,
    val detail: String,
    val risk: RiskTier,
    val args: Map<String, String>,
    val createdAt: Long = System.currentTimeMillis(),
) {
    fun requiresConfirmation(): Boolean = risk != RiskTier.SAFE
}

/** Chat message model for the overlay UI. */
data class ChatMessage(
    val id: String = java.util.UUID.randomUUID().toString(),
    val text: String,
    val fromUser: Boolean,
    val timestamp: Long = System.currentTimeMillis(),
)
