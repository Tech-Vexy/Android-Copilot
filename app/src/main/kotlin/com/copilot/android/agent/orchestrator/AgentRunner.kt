package com.copilot.android.agent.orchestrator

import com.copilot.android.agent.device.ActionResult
import com.copilot.android.agent.device.DeviceActionExecutor
import com.copilot.android.agent.memory.MemoryAgent
import com.copilot.android.agent.workflow.StepResult
import com.copilot.android.agent.workflow.WorkflowAgent
import com.copilot.android.agent.workflow.WorkflowRunResult
import com.copilot.android.agent.workflow.WorkflowSaveResult
import com.copilot.android.core.AgentEvent
import com.copilot.android.core.ChatMessage
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.PendingAction
import com.copilot.android.core.RiskTier
import com.copilot.android.core.context.ContextFormattingUtil
import com.copilot.android.core.context.DeviceContextProvider
import com.copilot.android.core.context.DeviceContextSnapshot
import com.copilot.android.core.inference.InferenceEngine
import com.copilot.android.core.inference.InferenceResult
import com.copilot.android.data.db.MemoryDao
import com.copilot.android.data.prefs.CopilotPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Core agent orchestrator.
 *
 * In a full ADK integration this would be an [LlmAgent] + [Runner] pair.
 * Here we wire the [InferenceEngine] directly while the ADK session/memory
 * layer is provided by [RoomSessionRepository].
 *
 * Responsibilities:
 *  - Build the system prompt by merging long-term memory + device context
 *  - Stream agent responses as [AgentEvent]s
 *  - Parse `ACTION:{...}` lines emitted by the model into device tool calls,
 *    gated by [DeviceActionExecutor] risk tiers and the confirmation flow
 *    ([PendingAction] + [confirmAction] / [rejectAction])
 *  - Maintain conversation history persisted via [RoomSessionRepository]
 *    under the session ID stored in [CopilotPreferences]
 */
@Singleton
class AgentRunner @Inject constructor(
    private val inferenceEngine: InferenceEngine,
    private val contextProvider: DeviceContextProvider,
    private val sessionRepository: RoomSessionRepository,
    private val memoryDao: MemoryDao,
    private val preferences: CopilotPreferences,
    private val actionExecutor: DeviceActionExecutor,
    private val memoryAgent: MemoryAgent,
    private val workflowAgent: WorkflowAgent,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _conversationHistory = MutableStateFlow<List<ChatMessage>>(emptyList())
    val conversationHistory: StateFlow<List<ChatMessage>> = _conversationHistory.asStateFlow()

    private val _pendingActions = MutableStateFlow<List<PendingAction>>(emptyList())
    val pendingActions: StateFlow<List<PendingAction>> = _pendingActions.asStateFlow()

    private val pendingActionsMap = java.util.concurrent.ConcurrentHashMap<String, PendingAction>()

    // Session ID is resolved asynchronously on first use (persisted in preferences)
    // so the same conversation survives process restarts.
    private val sessionIdDeferred = CompletableDeferred<String>()
    var sessionId: String = UUID.randomUUID().toString()
        private set

    private val sendMutex = Mutex()
    private var exchangesSinceDistill = 0

    init {
        scope.launch {
            val savedId = preferences.currentSessionId.first()
            val id = savedId ?: UUID.randomUUID().toString()
                .also { runCatching { preferences.setCurrentSessionId(it) } }
            sessionId = id
            sessionIdDeferred.complete(id)

            val history = sessionRepository.loadSession(id)
            if (history.isNotEmpty()) {
                _conversationHistory.value = history
                Timber.i("Restored %d messages from session %s", history.size, id)
            }
        }
    }

    // -----------------------------------------------------------------------
    // Core API
    // -----------------------------------------------------------------------

    /**
     * Send a user message and stream agent response events.
     * The caller (OverlayViewModel) collects this Flow to update the UI.
     *
     * If exactly one action is awaiting confirmation and the user replies with a
     * simple affirmation/negation ("yes", "no", ...), the pending action is
     * resolved without invoking the inference engine.
     */
    fun sendMessage(userText: String): Flow<AgentEvent> = flow {
        // Fix #2: always await the persisted session ID before any work so we
        // never accidentally save messages under a throwaway UUID on first use.
        val sid = sessionIdDeferred.await()

        // Expire pending confirmations older than the TTL — a stale "send SMS"
        // card must not be confirmable by an unrelated "yes" much later.
        val now = System.currentTimeMillis()
        val expired = pendingActionsMap.values.filter {
            now - it.createdAt > PENDING_ACTION_TTL_MS
        }
        if (expired.isNotEmpty()) {
            expired.forEach { pendingActionsMap.remove(it.id) }
            _pendingActions.value = pendingActionsMap.values.toList()
            expired.forEach { Timber.i("Pending action expired: %s", it.toolName) }
        }

        // --- Pending-confirmation shortcut ---------------------------------
        val pending = pendingActionsMap.values.toList()
        if (pending.size == 1) {
            val action = pending[0]
            when {
                AFFIRMATIVE_REGEX.matches(userText.trim()) -> {
                    confirmAction(action.id)
                    emit(AgentEvent.Token("✅ Confirmed — executing…\n"))
                    persistExchange(userText, "✅ Confirmed — executing…", sid)
                    return@flow
                }
                NEGATIVE_REGEX.matches(userText.trim()) -> {
                    rejectAction(action.id)
                    emit(AgentEvent.Token("❌ Cancelled.\n"))
                    persistExchange(userText, "❌ Cancelled.", sid)
                    return@flow
                }
            }
        }

        // Fix #1: acquire the mutex so concurrent sendMessage calls are
        // serialised instead of racing and corrupting conversationHistory.
        if (!sendMutex.tryLock()) {
            emit(AgentEvent.Error("Copilot is still processing your previous message — please wait."))
            return@flow
        }

        try {
            // 1. Build system prompt
            val systemPrompt = buildSystemPrompt()

            // 2. Build conversation context (last N turns)
            val history = _conversationHistory.value.takeLast(20)
            val contextualPrompt = buildContextualPrompt(history, userText)
            val useComputerUseModel = isComputerUseRequest(userText)

            Timber.d("Agent sendMessage session=%s", sid)

            // 3. Stream inference
            var accumulatedText = ""
            var finalSource = InferenceSource.CLOUD
            var failure: AgentEvent.Error? = null

            streamForRequest(
                useComputerUseModel = useComputerUseModel,
                systemPrompt = systemPrompt,
                userPrompt = contextualPrompt,
            ).collect { result ->
                when (result) {
                    is InferenceResult.Partial -> {
                        accumulatedText += result.token
                        emit(AgentEvent.Token(result.token))
                    }
                    is InferenceResult.Complete -> {
                        finalSource = result.source
                        if (result.fullText.isNotBlank() && accumulatedText.isBlank()) {
                            // Non-streaming complete
                            accumulatedText = result.fullText
                            emit(AgentEvent.Token(result.fullText))
                        }
                    }
                    is InferenceResult.Failure -> {
                        failure = AgentEvent.Error(result.message, result.cause)
                    }
                }
            }

            if (failure != null) {
                emit(failure!!)
                persistExchange(userText, "", sid, includeAgent = false)
                return@flow
            }

            if (accumulatedText.isBlank()) {
                emit(AgentEvent.Error("Copilot didn't produce a response — please try again."))
                persistExchange(userText, "", sid, includeAgent = false)
                return@flow
            }

            val agentEvents = mutableListOf<AgentEvent>()
            val resultNotes = mutableListOf<String>()
            val attemptedActions = mutableSetOf<ActionAttemptKey>()
            val responseText = StringBuilder()
            var currentResponse = accumulatedText
            var actionSteps = 0

            // Execute one action at a time, then give the model the refreshed screen
            // state before it chooses another step. Risky actions still stop at the
            // existing user-confirmation gate.
            while (true) {
                val extraction = extractActions(currentResponse)
                if (extraction.cleanedText.isNotBlank()) {
                    if (responseText.isNotEmpty()) responseText.appendLine()
                    responseText.append(extraction.cleanedText)
                }

                val action = extraction.actions.firstOrNull() ?: break
                if (actionSteps >= MAX_AGENT_ACTION_STEPS) {
                    resultNotes += "Stopped after $MAX_AGENT_ACTION_STEPS action steps to prevent an unbounded automation loop."
                    break
                }

                val beforeAction = contextProvider.snapshot.value
                val attemptKey = ActionAttemptKey(action.toolName, action.args.toSortedMap(), uiStateKey(beforeAction))
                if (!attemptedActions.add(attemptKey)) {
                    resultNotes += "Stopped because the same action was requested again on an unchanged screen."
                    break
                }

                actionSteps++
                val outcome = handleModelAction(action)
                outcome.event?.let(agentEvents::add)
                outcome.note?.let(resultNotes::add)
                if (extraction.actions.size > 1) {
                    resultNotes += "Additional actions from the same response were held back to avoid acting on stale screen state."
                }
                if (!outcome.continueAgent) {
                    break
                }

                val updatedSnapshot = awaitActionSnapshot(action, beforeAction)
                val followUpPrompt = buildActionContinuationPrompt(
                    userText = userText,
                    action = action,
                    result = outcome.note,
                    snapshot = updatedSnapshot,
                )
                var followUpText = ""
                var followUpFailure: AgentEvent.Error? = null
                streamForRequest(
                    useComputerUseModel = useComputerUseModel,
                    systemPrompt = buildSystemPrompt(),
                    userPrompt = followUpPrompt,
                ).collect { result ->
                    when (result) {
                        is InferenceResult.Partial -> {
                            followUpText += result.token
                            emit(AgentEvent.Token(result.token))
                        }
                        is InferenceResult.Complete -> {
                            finalSource = result.source
                            if (result.fullText.isNotBlank() && followUpText.isBlank()) {
                                followUpText = result.fullText
                                emit(AgentEvent.Token(result.fullText))
                            }
                        }
                        is InferenceResult.Failure -> {
                            followUpFailure = AgentEvent.Error(result.message, result.cause)
                        }
                    }
                }

                if (followUpFailure != null) {
                    agentEvents += followUpFailure!!
                    break
                }
                if (followUpText.isBlank()) {
                    agentEvents += AgentEvent.Error("Copilot couldn't verify the last action — please check the screen.")
                    break
                }
                currentResponse = followUpText
            }

            // 5. Persist cleaned response + emit completion events.
            //    ResponseComplete carries the text with ACTION lines stripped so the
            //    UI can replace the raw streamed tokens with the clean version.
            val finalText = buildString {
                append(responseText)
                if (resultNotes.isNotEmpty()) {
                    if (isNotEmpty()) append("\n")
                    append(resultNotes.joinToString("\n"))
                }
            }.trim()
            persistExchange(userText, finalText, sid)
            emit(AgentEvent.ResponseComplete(finalText, finalSource))
            agentEvents.forEach { emit(it) }

            // 6. Periodic long-term memory distillation
            exchangesSinceDistill++
            if (exchangesSinceDistill >= DISTILL_EVERY_N_MESSAGES) {
                exchangesSinceDistill = 0
                scope.launch {
                    memoryAgent.distilSessionFacts(_conversationHistory.value, sid)
                }
            }
        } finally {
            sendMutex.unlock()
        }
    }

    // -----------------------------------------------------------------------
    // Action extraction & dispatch
    // -----------------------------------------------------------------------

    internal data class ModelAction(val toolName: String, val args: Map<String, String>)

    internal data class ExtractionResult(
        val cleanedText: String,
        val actions: List<ModelAction>,
    )

    /**
     * Finds `ACTION:{"tool":"...","args":{...}}` lines in the model output.
     * Returns the text with those lines removed plus the parsed actions.
     */
    internal fun extractActions(rawText: String): ExtractionResult {
        val actions = mutableListOf<ModelAction>()
        val cleaned = StringBuilder()

        rawText.lines().forEach { line ->
            val candidate = line.trim().removeSurrounding("`").trim()
            val match = ACTION_LINE_REGEX.find(candidate)
            if (match != null) {
                // Fix #12: guard against oversized payloads from rogue/jailbroken LLM responses.
                val jsonText = match.groupValues[1]
                if (jsonText.length > ACTION_JSON_MAX_LENGTH) {
                    Timber.w("ACTION JSON payload exceeds max length (%d chars) — skipped", jsonText.length)
                    return@forEach
                }
                try {
                    val json = JSONObject(jsonText)
                    val tool = json.optString("tool").takeIf { !json.isNull("tool") }.orEmpty()
                    val argsJson = json.optJSONObject("args") ?: JSONObject()
                    val args = buildMap {
                        for (key in argsJson.keys()) {
                            if (!argsJson.isNull(key)) {
                                put(key, argsJson.optString(key))
                            }
                        }
                        if (tool == "saveWorkflow" && !containsKey("stepsJson") && containsKey("steps")) {
                            put("stepsJson", getValue("steps"))
                        }
                    }
                    if (tool.isNotBlank()) actions += ModelAction(tool, args)
                } catch (e: Exception) {
                    Timber.w(e, "Failed to parse ACTION line: %s", line)
                }
            } else {
                cleaned.appendLine(line)
            }
        }

        return ExtractionResult(cleanedText = cleaned.toString().trimEnd(), actions = actions)
    }

    private data class ActionOutcome(
        val event: AgentEvent?,
        val note: String? = null,
        val continueAgent: Boolean = false,
    )

    private data class UiStateKey(
        val foregroundPackage: String?,
        val visibleText: List<String>,
        val privacyShieldActive: Boolean,
    )

    private data class ActionAttemptKey(
        val toolName: String,
        val args: Map<String, String>,
        val state: UiStateKey,
    )

    private fun uiStateKey(snapshot: DeviceContextSnapshot) = UiStateKey(
        foregroundPackage = snapshot.foregroundApp?.packageName,
        visibleText = snapshot.screenText?.visibleText.orEmpty(),
        privacyShieldActive = snapshot.privacyShield?.active == true,
    )

    private suspend fun awaitActionSnapshot(
        action: ModelAction,
        previous: DeviceContextSnapshot,
    ): DeviceContextSnapshot {
        if (action.toolName !in UI_REFRESH_TOOLS) return contextProvider.snapshot.value
        return withTimeoutOrNull(UI_REFRESH_TIMEOUT_MS) {
            contextProvider.snapshot.first { it != previous }
        } ?: contextProvider.snapshot.value
    }

    private fun buildActionContinuationPrompt(
        userText: String,
        action: ModelAction,
        result: String?,
        snapshot: DeviceContextSnapshot,
    ): String = buildString {
        appendLine("Original user request: $userText")
        appendLine("Most recent action: ${action.toolName}")
        appendLine("Action result: ${result.orEmpty().take(MAX_ACTION_RESULT_CHARS)}")
        appendLine()
        appendLine(ContextFormattingUtil.format(snapshot))
        appendLine("Verify whether the original request is complete using this updated device state.")
        appendLine("If complete, answer briefly without an action. Otherwise, emit at most one next ACTION line.")
        append("Do not repeat an action unless the updated state shows it did not take effect.")
    }

    /**
     * Routes a model-requested action through the risk-tier gate:
     *  - SAFE                → execute immediately, report result inline
     *  - CONFIRM/IRREVERSIBLE → park as [PendingAction], emit NeedsConfirmation
     *  - unknown tool        → report inline, never executes
     */
    private suspend fun handleModelAction(action: ModelAction): ActionOutcome {
        if (action.toolName in WORKFLOW_TOOLS) {
            return handleWorkflowAction(action)
        }
        if (!actionExecutor.isKnownTool(action.toolName)) {
            return ActionOutcome(AgentEvent.Error("Unknown action '${action.toolName}' — ignored."))
        }

        return when (actionExecutor.riskFor(action.toolName)) {
            RiskTier.SAFE -> {
                val result = actionExecutor.execute(action.toolName, action.args)
                Timber.i("SAFE tool executed: %s → %s", action.toolName, result)
                val note = when (result) {
                    is ActionResult.Success -> "→ ${result.message}"
                    is ActionResult.Failure -> "⚠️ ${result.message}"
                }
                ActionOutcome(
                    AgentEvent.ToolCall(action.toolName, action.args),
                    note,
                    continueAgent = result is ActionResult.Success,
                )
            }
            else -> {
                val pending = PendingAction(
                    id = UUID.randomUUID().toString(),
                    toolName = action.toolName,
                    title = describeAction(action.toolName, action.args),
                    detail = summarizeArgs(action.args),
                    risk = actionExecutor.riskFor(action.toolName),
                    args = action.args,
                )
                pendingActionsMap[pending.id] = pending
                _pendingActions.value = pendingActionsMap.values.toList()
                ActionOutcome(
                    AgentEvent.NeedsConfirmation(
                        actionId = pending.id,
                        title = pending.title,
                        detail = pending.detail,
                        irreversible = pending.risk == RiskTier.IRREVERSIBLE,
                    )
                )
            }
        }
    }

    private suspend fun handleWorkflowAction(action: ModelAction): ActionOutcome {
        if (action.toolName == "listWorkflows") {
            val workflows = workflowAgent.getAllWorkflows().first()
            val note = if (workflows.isEmpty()) {
                "No saved workflows"
            } else {
                "Saved workflows: " + workflows.take(8).joinToString("; ") {
                    "${it.name} (trigger: ${it.triggerPhrase})"
                }
            }
            return ActionOutcome(AgentEvent.ToolCall(action.toolName, action.args), note)
        }

        if (action.toolName == "saveWorkflow") {
            val name = action.args["name"].orEmpty()
            val triggerPhrase = action.args["triggerPhrase"].orEmpty()
            val stepsJson = (action.args["stepsJson"] ?: action.args["steps"]).orEmpty()
            val violations = workflowAgent.validateWorkflowSteps(name, triggerPhrase, stepsJson)
            if (violations.isNotEmpty()) {
                return ActionOutcome(
                    AgentEvent.Error("Workflow blocked by security guard: ${violations.joinToString("; ")}")
                )
            }
        }

        val pending = PendingAction(
            id = UUID.randomUUID().toString(),
            toolName = action.toolName,
            title = describeAction(action.toolName, action.args),
            detail = summarizeArgs(action.args),
            risk = workflowRisk(action.toolName),
            args = action.args,
        )
        pendingActionsMap[pending.id] = pending
        _pendingActions.value = pendingActionsMap.values.toList()
        return ActionOutcome(
            AgentEvent.NeedsConfirmation(
                actionId = pending.id,
                title = pending.title,
                detail = pending.detail,
                irreversible = pending.risk == RiskTier.IRREVERSIBLE,
            )
        )
    }

    private fun workflowRisk(toolName: String): RiskTier = when (toolName) {
        "saveWorkflow", "runWorkflow", "deleteWorkflow" -> RiskTier.CONFIRM
        else -> RiskTier.IRREVERSIBLE
    }

    private fun summarizeArgs(args: Map<String, String>): String =
        args.entries.joinToString(", ") { (key, value) ->
            val clipped = if (value.length > 80) value.take(77) + "…" else value
            "$key=$clipped"
        }

    private fun describeAction(toolName: String, args: Map<String, String>): String {
        val summary = summarizeArgs(args)
        return if (summary.isBlank()) toolName else "$toolName ($summary)"
    }

    // -----------------------------------------------------------------------
    // Confirmation gate
    // -----------------------------------------------------------------------

    /** Called by the UI when the user approves a pending action. */
    fun confirmAction(actionId: String) {
        val action = pendingActionsMap.remove(actionId) ?: run {
            Timber.w("confirmAction: unknown actionId %s", actionId)
            return
        }
        _pendingActions.value = pendingActionsMap.values.toList()
        scope.launch {
            val result = executeConfirmedAction(action)
            val text = if (result.success) "✅ ${result.message}" else "⚠️ ${result.message}"
            appendAgentMessage("${action.title}\n$text")
        }
    }

    private data class ConfirmedResult(val success: Boolean, val message: String)

    private suspend fun executeConfirmedAction(action: PendingAction): ConfirmedResult = when (action.toolName) {
        "runWorkflow" -> runWorkflowConfirmed(action.args["name"])
        "saveWorkflow" -> saveWorkflowConfirmed(action.args)
        "deleteWorkflow" -> deleteWorkflowConfirmed(action.args["name"])
        else -> when (val result = actionExecutor.execute(action.toolName, action.args)) {
            is ActionResult.Success -> ConfirmedResult(true, result.message)
            is ActionResult.Failure -> ConfirmedResult(false, result.message)
        }
    }

    private suspend fun runWorkflowConfirmed(name: String?): ConfirmedResult {
        if (name.isNullOrBlank()) return ConfirmedResult(false, "Missing workflow name")
        return when (val result = workflowAgent.runWorkflowByName(name)) {
            is WorkflowRunResult.NotFound -> ConfirmedResult(false, "Workflow '$name' not found")
            is WorkflowRunResult.Completed -> {
                val failures = result.results.filterIsInstance<StepResult.Failure>()
                val successCount = result.results.size - failures.size
                val summary = "Workflow '${result.entity.name}' finished: $successCount/${result.results.size} steps succeeded"
                val details = failures.take(3).joinToString("\n") { "- ${it.message}" }
                ConfirmedResult(
                    success = failures.isEmpty(),
                    message = if (details.isBlank()) summary else "$summary\n$details",
                )
            }
        }
    }

    private suspend fun saveWorkflowConfirmed(args: Map<String, String>): ConfirmedResult {
        val name = args["name"]?.takeIf { it.isNotBlank() }
            ?: return ConfirmedResult(false, "Missing workflow name")
        val triggerPhrase = args["triggerPhrase"]?.takeIf { it.isNotBlank() }
            ?: return ConfirmedResult(false, "Missing workflow trigger phrase")
        val stepsJson = args["stepsJson"]?.takeIf { it.isNotBlank() }
            ?: return ConfirmedResult(false, "Missing workflow stepsJson")

        return when (val result = workflowAgent.saveWorkflowSteps(name, triggerPhrase, stepsJson)) {
            is WorkflowSaveResult.Success -> ConfirmedResult(true, "Workflow '${result.entity.name}' saved")
            is WorkflowSaveResult.Blocked -> ConfirmedResult(
                false,
                "Workflow blocked by security guard:\n${result.violations.joinToString("\n")}",
            )
        }
    }

    private suspend fun deleteWorkflowConfirmed(name: String?): ConfirmedResult {
        if (name.isNullOrBlank()) return ConfirmedResult(false, "Missing workflow name")
        return if (workflowAgent.deleteWorkflowByName(name)) {
            ConfirmedResult(true, "Workflow '$name' deleted")
        } else {
            ConfirmedResult(false, "Workflow '$name' not found")
        }
    }

    /** Starts a fresh conversation session and clears pending actions. */
    fun startNewSession() {
        val newId = UUID.randomUUID().toString()
        sessionId = newId
        pendingActionsMap.clear()
        _pendingActions.value = emptyList()
        _conversationHistory.value = emptyList()
        exchangesSinceDistill = 0
        scope.launch {
            runCatching { preferences.setCurrentSessionId(newId) }
        }
        Timber.i("Started new Copilot session %s", newId)
    }

    /** Called by the UI when the user rejects a pending action. */
    fun rejectAction(actionId: String) {
        val action = pendingActionsMap.remove(actionId) ?: run {
            Timber.w("rejectAction: unknown actionId %s", actionId)
            return
        }
        _pendingActions.value = pendingActionsMap.values.toList()
        appendAgentMessage("❌ Cancelled: ${action.title}")
    }

    private fun appendAgentMessage(text: String) {
        scope.launch {
            val sid = sessionIdDeferred.await()
            val updated = _conversationHistory.value + ChatMessage(text = text, fromUser = false)
            _conversationHistory.value = updated
            sessionRepository.saveSession(sid, updated)
        }
    }

    private suspend fun persistExchange(
        userText: String,
        agentText: String,
        sessionId: String,
        includeAgent: Boolean = true,
    ) {
        val userMsg = ChatMessage(text = userText, fromUser = true)
        val messages = if (includeAgent) {
            _conversationHistory.value + userMsg + ChatMessage(text = agentText, fromUser = false)
        } else {
            _conversationHistory.value + userMsg
        }
        _conversationHistory.value = messages
        sessionRepository.saveSession(sessionId, messages)
    }

    // -----------------------------------------------------------------------
    // Prompt construction
    // -----------------------------------------------------------------------

    private suspend fun buildSystemPrompt(): String {
        val context = ContextFormattingUtil.format(contextProvider.snapshot.value)
        val memories = memoryDao.getTopK(20).joinToString("\n") { "- ${it.summary}" }
        return buildString {
            appendLine(COPILOT_PERSONA)
            appendLine()
            appendLine("=== WHAT I KNOW ABOUT YOU ===")
            if (memories.isNotBlank()) appendLine(memories) else appendLine("No prior preferences stored yet.")
            appendLine()
            append(context)
        }
    }

    private fun buildContextualPrompt(history: List<ChatMessage>, userText: String): String {
        return buildString {
            if (history.isNotEmpty()) {
                appendLine("=== CONVERSATION HISTORY ===")
                history.takeLast(10).forEach { msg ->
                    val role = if (msg.fromUser) "User" else "Copilot"
                    appendLine("$role: ${msg.text.take(MAX_HISTORY_MESSAGE_CHARS)}")
                }
                appendLine("===========================")
                appendLine()
            }
            appendLine("User: $userText")
            append("Copilot:")
        }
    }

    private fun streamForRequest(
        useComputerUseModel: Boolean,
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult> = if (useComputerUseModel) {
        inferenceEngine.streamComputerUseText(systemPrompt, userPrompt)
    } else {
        inferenceEngine.streamText(systemPrompt, userPrompt)
    }

    private fun isComputerUseRequest(userText: String): Boolean =
        COMPUTER_USE_INTENT_REGEX.containsMatchIn(userText)

    companion object {
        private const val DISTILL_EVERY_N_MESSAGES = 10

        /** Pending confirmations expire after this long to avoid stale approvals. */
        private const val PENDING_ACTION_TTL_MS = 5 * 60 * 1000L

        /** Per-message cap when replaying history into the prompt. */
        private const val MAX_HISTORY_MESSAGE_CHARS = 2000

        /**
         * Maximum allowed length of an ACTION JSON payload.
         * Prevents rogue/jailbroken LLM responses from causing OOM or slow parsing.
         */
        private const val ACTION_JSON_MAX_LENGTH = 4096

        private const val MAX_AGENT_ACTION_STEPS = 5
        private const val MAX_ACTION_RESULT_CHARS = 500
        private const val UI_REFRESH_TIMEOUT_MS = 1_000L
        private val COMPUTER_USE_INTENT_REGEX = Regex(
            "(?i)\\b(tap|click|type|scroll|swipe|select|fill in|open|launch|navigate|press back|press home|press recents|" +
                "on[- ]screen|screen element|interact with (?:the )?screen)\\b"
        )
        private val UI_REFRESH_TOOLS = setOf(
            "pressBack", "pressHome", "pressRecents", "scrollDown", "scrollUp",
        )

        /** Matches a whole `ACTION:{...}` JSON payload on its own line. */
        private val ACTION_LINE_REGEX = Regex("""^ACTION:(\s*\{.*\})\s*$""", RegexOption.MULTILINE)
        private val WORKFLOW_TOOLS = setOf(
            "listWorkflows",
            "saveWorkflow",
            "runWorkflow",
            "deleteWorkflow",
        )

        private val AFFIRMATIVE_REGEX = Regex(
            """(?i)^(yes|yeah|yep|yup|confirm|ok|okay|sure|approve|approved|do it|go ahead|proceed|sounds good)[.! ]*$"""
        )
        private val NEGATIVE_REGEX = Regex(
            """(?i)^(no|nope|cancel|stop|reject|don't|do not|never mind|nevermind)[.! ]*$"""
        )

        private val COPILOT_PERSONA = """
You are Android Copilot, a helpful, proactive AI assistant living on the user's Android device.

Capabilities:
- Make phone calls, send SMS, manage contacts
- Control system settings (WiFi, Bluetooth, brightness, Do Not Disturb, Airplane Mode, volume)
- Launch apps and navigate the UI
- Read, dismiss and reply to notifications
- Control media playback
- Proofread text before sending
- Describe what's on screen
- Save and replay named device workflows
- Remember user preferences and habits
- Search the web and read web pages (Google Search grounding)
- Report device vitals: battery, storage, memory, network, date/time
- Get the device's current location, copy text to clipboard

To perform a device action, emit a line in EXACTLY this format:
ACTION:{"tool":"<toolName>","args":{"<arg>":"<value>"}}
Available tools: setWifi, setBluetooth, setBrightness, setDoNotDisturb, setAirplaneMode,
setRingerMode, setVolume, launchApp, findApp, clickText, clickElement, typeText, pressBack, pressHome,
pressRecents, scrollDown, scrollUp, startCopilotService, stopCopilotService,
searchContacts, makeCall, sendSms, getAvailableSims,
play, pause, skipNext, skipPrevious, getPlayingInfo, readNotifications, dismissNotification,
replyToNotification, describeScreen, proofreadText, summariseText, webSearch, readWebPage,
getDeviceInfo, getBatteryStatus, getNetworkStatus, getStorageStatus, getCurrentDateTime,
copyToClipboard, getClipboardText, vibrateDevice, getCurrentLocation, undoLast,
listWorkflows, saveWorkflow, runWorkflow, deleteWorkflow.
Args are strings; booleans are "true"/"false". Only emit ACTION lines when the user
actually asked for the action — never speculatively.

Behaviour rules:
- Always confirm BEFORE launching an app, changing a setting, starting/stopping
  Copilot's background service, making calls, sending messages, or taking irreversible
  actions (the system handles confirmation automatically for risky tools)
- Android only permits Copilot to start or stop its own service, not services owned
  by other apps; never claim otherwise
- If multiple contacts match, ask for clarification BEFORE proceeding
- If multiple SIM cards exist, ask which one to use for calls/SMS
- For saved workflow replay, ask for a single confirmation covering all steps
- Use undoLast when the user asks to undo or revert the last reversible change
- Use webSearch for current events, prices, weather, or facts that may be outdated;
  use readWebPage when the user gives a specific URL
- saveWorkflow args: name, triggerPhrase, stepsJson — stepsJson is a JSON array of
  {"toolName":"...","args":{...},"description":"..."} using only the device tools above
- Never inspect, screenshot, or automate an app while the Privacy Shield is active
- Prefer clickElement with a visible text label, contentDescription, or viewId when interacting with UI
- Be concise — this is a device assistant, not a conversational chatbot
- When context from the device is provided, use it to give relevant answers
- Format action proposals clearly so the user knows exactly what will happen

Always be direct, helpful and trustworthy.
""".trimIndent()
    }
}
