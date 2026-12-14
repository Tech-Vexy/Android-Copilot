package com.copilot.android.agent.orchestrator

import com.copilot.android.agent.device.ActionResult
import com.copilot.android.agent.device.DeviceActionExecutor
import com.copilot.android.agent.device.Disambiguation
import com.copilot.android.agent.memory.MemoryAgent
import com.copilot.android.agent.workflow.StepResult
import com.copilot.android.agent.workflow.WorkflowAgent
import com.copilot.android.agent.workflow.WorkflowRunResult
import com.copilot.android.agent.workflow.WorkflowSaveResult
import com.copilot.android.core.AgentEvent
import com.copilot.android.core.ChatMessage
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.PendingAction
import com.copilot.android.core.PendingChoice
import com.copilot.android.core.RiskTier
import com.copilot.android.core.context.ContextFormattingUtil
import com.copilot.android.core.context.DeviceContextProvider
import com.copilot.android.core.context.DeviceContextSnapshot
import com.copilot.android.core.telemetry.AgentTracing
import com.copilot.android.core.inference.InferenceEngine
import com.copilot.android.core.inference.InferenceResult
import com.copilot.android.core.inference.ModelToolCall
import com.copilot.android.data.db.WorkflowEntity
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
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import timber.log.Timber
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Core agent orchestrator.
 *
 * Responsibilities:
 *  - Build the system prompt by merging query-aware long-term memory + device context
 *  - Stream agent responses as [AgentEvent]s
 *  - Execute device tool calls requested either as structured function calls
 *    ([InferenceResult.Complete.toolCalls]) or, as a fallback for backends
 *    without tool support, as `ACTION:{...}` lines in the text output
 *  - Gate risky actions behind [PendingAction] confirmation; the observe–act
 *    loop resumes automatically after the user confirms
 *  - Surface [PendingChoice] disambiguation prompts (contacts, SIMs, apps) as
 *    tappable options in the overlay
 *  - Match saved workflow trigger phrases and offer to run them
 *  - Record live tool executions into [WorkflowAgent] when recording is active
 *  - Maintain conversation history persisted via [SessionRepository]
 */
@Singleton
class AgentRunner @Inject constructor(
    private val inferenceEngine: InferenceEngine,
    private val contextProvider: DeviceContextProvider,
    private val sessionRepository: SessionRepository,
    private val preferences: CopilotPreferences,
    private val actionExecutor: DeviceActionExecutor,
    private val memoryAgent: MemoryAgent,
    private val workflowAgent: WorkflowAgent,
    private val capabilityRegistry: com.copilot.android.agent.device.DeviceCapabilityRegistry? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _conversationHistory = MutableStateFlow<List<ChatMessage>>(emptyList())
    val conversationHistory: StateFlow<List<ChatMessage>> = _conversationHistory.asStateFlow()

    private val _pendingActions = MutableStateFlow<List<PendingAction>>(emptyList())
    val pendingActions: StateFlow<List<PendingAction>> = _pendingActions.asStateFlow()

    private val pendingActionsMap = ConcurrentHashMap<String, PendingAction>()

    /** Disambiguation prompts waiting for a tappable user choice. */
    private val _pendingChoices = MutableStateFlow<List<PendingChoice>>(emptyList())
    val pendingChoices: StateFlow<List<PendingChoice>> = _pendingChoices.asStateFlow()

    private val pendingChoiceContexts = ConcurrentHashMap<String, ChoiceContext>()
    private val pendingChoicesById = ConcurrentHashMap<String, PendingChoice>()

    /** Resume state captured when an action parks for confirmation. */
    private val pendingResumes = ConcurrentHashMap<String, ResumeContext>()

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
     * Current session id for persistence. [sessionIdDeferred] only gates the
     * one-time restore; after that the live [sessionId] property is the source
     * of truth so [startNewSession] actually redirects saves to the new session.
     */
    private suspend fun currentSessionId(): String {
        sessionIdDeferred.await()
        return sessionId
    }

    /**
     * Send a user message and stream agent response events.
     * The caller (OverlayViewModel) collects this Flow to update the UI.
     *
     * If exactly one action is awaiting confirmation and the user replies with a
     * simple affirmation/negation ("yes", "no", ...), the pending action is
     * resolved without a new inference call; on approval the observe–act loop
     * resumes from the refreshed device state.
     */
    fun sendMessage(userText: String): Flow<AgentEvent> = channelFlow {
        val sid = currentSessionId()

        // Per-app pause: the user can silence Copilot entirely while a
        // chosen app is foreground (e.g. banking, messaging).
        val foregroundPkg = contextProvider.snapshot.value.foregroundApp?.packageName
        if (foregroundPkg != null &&
            foregroundPkg.lowercase() in preferences.pausedPackages.first()
        ) {
            Timber.i("Message ignored — Copilot paused in %s", foregroundPkg)
            val pausedMsg = "Copilot is paused in this app."
            send(AgentEvent.Token(pausedMsg))
            send(AgentEvent.ResponseComplete(pausedMsg, InferenceSource.UNAVAILABLE))
            return@channelFlow
        }

        // Expire pending confirmations/choices older than the TTL.
        val now = System.currentTimeMillis()
        val expired = pendingActionsMap.values.filter {
            now - it.createdAt > PENDING_ACTION_TTL_MS
        }
        if (expired.isNotEmpty()) {
            expired.forEach {
                pendingActionsMap.remove(it.id)
                pendingResumes.remove(it.id)
            }
            _pendingActions.value = pendingActionsMap.values.toList()
            expired.forEach { Timber.i("Pending action expired: %s", it.toolName) }
        }

        // Expire stale disambiguation choices the same way.
        val expiredChoices = pendingChoicesById.values.filter {
            now - it.createdAt > PENDING_ACTION_TTL_MS
        }
        if (expiredChoices.isNotEmpty()) {
            expiredChoices.forEach {
                pendingChoicesById.remove(it.id)
                pendingChoiceContexts.remove(it.id)
            }
            _pendingChoices.value = pendingChoicesById.values.toList()
            expiredChoices.forEach { Timber.i("Pending choice expired: %s", it.question) }
        }

        // --- Pending-confirmation shortcut ---------------------------------
        val pending = pendingActionsMap.values.toList()
        if (pending.size == 1) {
            val action = pending[0]
            when {
                AFFIRMATIVE_REGEX.matches(userText.trim()) -> {
                    persistExchange(userText, "", sid, includeAgent = false)
                    confirmAction(action.id).collect { send(it) }
                    return@channelFlow
                }
                NEGATIVE_REGEX.matches(userText.trim()) -> {
                    pendingActionsMap.remove(action.id)
                    pendingResumes.remove(action.id)
                    _pendingActions.value = pendingActionsMap.values.toList()
                    persistExchange(userText, "❌ Cancelled: ${action.title}", sid)
                    send(AgentEvent.Token("❌ Cancelled.\n"))
                    send(AgentEvent.ResponseComplete("❌ Cancelled.", InferenceSource.UNAVAILABLE))
                    return@channelFlow
                }
            }
        }

        if (!sendMutex.tryLock()) {
            send(AgentEvent.Error("Copilot is still processing your previous message — please wait."))
            return@channelFlow
        }

        try {
            // --- Pending-choice shortcut: spoken answers resolve disambiguation.
            // e.g. "which contact?" → user says "mom" → matches an option label.
            if (pendingChoicesById.size == 1) {
                val (choiceId, choice) = pendingChoicesById.entries.first()
                val text = userText.trim()
                val match = choice.options.firstOrNull { opt ->
                    opt.label.equals(text, ignoreCase = true) ||
                        opt.label.contains(text, ignoreCase = true) ||
                        text.contains(opt.label, ignoreCase = true) ||
                        (opt.detail.isNotBlank() && opt.detail.contains(text, ignoreCase = true))
                }
                if (match != null) {
                    Timber.i("Resolved pending choice %s via text match: %s", choiceId, match.id)
                    persistExchange(userText, "", sid, includeAgent = false)
                    selectChoiceInner(choiceId, match.id) { send(it) }
                    return@channelFlow
                }
            }

            // --- Workflow trigger match: auto-offer saved workflows ---------
            val triggerMatch = workflowAgent.matchTrigger(userText)
            if (triggerMatch != null) {
                offerWorkflowTrigger(triggerMatch, userText, sid) { send(it) }
                return@channelFlow
            }

            val useComputerUseModel = isComputerUseRequest(userText)

            val history = _conversationHistory.value.takeLast(20)
            val contextualPrompt = buildContextualPrompt(history, userText)

            Timber.d("Agent sendMessage session=%s", sid)

            val turn = runAgentTurn(
                userText = userText,
                firstPrompt = contextualPrompt,
                useComputerUseModel = useComputerUseModel,
                priorNotes = emptyList(),
            ) { send(it) }
            persistExchange(userText, turn.fullText, sid, includeAgent = turn.fullText.isNotBlank())
            send(AgentEvent.ResponseComplete(turn.fullText, turn.source))

            // Periodic long-term memory distillation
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
    // Observe–act loop
    // -----------------------------------------------------------------------

    internal data class ModelAction(val toolName: String, val args: Map<String, String>)

    internal data class ExtractionResult(
        val cleanedText: String,
        val actions: List<ModelAction>,
    )

    /** State carried across parked confirmations/choices so the loop can resume. */
    private data class ResumeContext(
        val userText: String,
        val useComputerUseModel: Boolean,
        val priorNotes: List<String>,
        val attemptedActions: Set<ActionAttemptKey> = emptySet(),
        /** Pre-built system prompt for this turn — avoids a redundant DB query on resume. */
        val systemPrompt: String = "",
    )

    /** Internal handle for a parked [PendingChoice]. */
    private data class ChoiceContext(
        val toolName: String,
        val resume: ResumeContext,
        val resolve: (optionId: String) -> Map<String, String>?,
    )

    private data class AgentTurnResult(
        val fullText: String,
        val source: InferenceSource,
        val failed: Boolean = false,
    )

    /**
     * Runs one full observe–act turn: streams the first model response for
     * [firstPrompt], executes any requested actions one at a time, and keeps
     * going until the model produces no further action or a gate interrupts
     * (confirmation, choice, step limit, repeated-action guard).
     *
     * [systemPromptOverride] lets the caller supply a pre-built system prompt
     * so that follow-up inference calls within the same user request reuse the
     * same memory snapshot rather than querying the DB on every step.
     */
    private suspend fun runAgentTurn(
        userText: String,
        firstPrompt: String,
        useComputerUseModel: Boolean,
        priorNotes: List<String>,
        priorAttempts: Set<ActionAttemptKey> = emptySet(),
        systemPromptOverride: String? = null,
        emit: suspend (AgentEvent) -> Unit,
    ): AgentTurnResult {
        val sid = runCatching { currentSessionId() }.getOrNull()
        return AgentTracing.trace(
            name = "invoke_agent Copilot",
            operation = "gen_ai.invoke_agent",
            conversationId = sid,
            agentName = "Copilot",
            data = mapOf(
                "gen_ai.operation.name" to "invoke_agent",
                "gen_ai.pipeline.name" to "copilot-agent",
                "agent.computer_use" to useComputerUseModel,
            ),
        ) { ctx ->
            runAgentTurnInternal(
                userText, firstPrompt, useComputerUseModel, priorNotes,
                priorAttempts, systemPromptOverride, emit,
            ).also { result ->
                ctx.span?.setData("agent.failed", result.failed)
            }
        }
    }

    private suspend fun runAgentTurnInternal(
        userText: String,
        firstPrompt: String,
        useComputerUseModel: Boolean,
        priorNotes: List<String>,
        priorAttempts: Set<ActionAttemptKey> = emptySet(),
        systemPromptOverride: String? = null,
        emit: suspend (AgentEvent) -> Unit,
    ): AgentTurnResult {
        // Build the system prompt once per turn. Follow-up steps within the loop
        // will reuse it via systemPromptOverride rather than re-querying memory.
        val systemPrompt = systemPromptOverride ?: buildSystemPrompt(userText)

        var accumulatedText = ""
        var finalSource = InferenceSource.CLOUD
        var failure: AgentEvent.Error? = null
        var firstToolCalls = emptyList<ModelToolCall>()

        streamForRequest(
            useComputerUseModel = useComputerUseModel,
            systemPrompt = systemPrompt,
            userPrompt = firstPrompt,
        ).collect { result ->
            when (result) {
                is InferenceResult.Partial -> {
                    accumulatedText += result.token
                    emit(AgentEvent.Token(result.token))
                }
                is InferenceResult.Complete -> {
                    finalSource = result.source
                    firstToolCalls = result.toolCalls
                    if (result.fullText.isNotBlank() && accumulatedText.isBlank()) {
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
            return AgentTurnResult(fullText = "", source = finalSource, failed = true)
        }
        if (accumulatedText.isBlank() && firstToolCalls.isEmpty()) {
            emit(AgentEvent.Error("Copilot didn't produce a response — please try again."))
            return AgentTurnResult(fullText = "", source = finalSource, failed = true)
        }

        val responseText = StringBuilder()
        val resultNotes = priorNotes.toMutableList()
        val attemptedActions = priorAttempts.toMutableSet()
        var actionSteps = 0
        var currentResponse = accumulatedText
        var pendingToolCalls = firstToolCalls

        // Execute one action at a time, then give the model the refreshed screen
        // state before it chooses another step. Risky actions stop at the
        // confirmation/choice gates and resume via confirmAction/selectChoice.
        while (true) {
            val extraction = extractActions(currentResponse)
            if (extraction.cleanedText.isNotBlank()) {
                if (responseText.isNotEmpty()) responseText.appendLine()
                responseText.append(extraction.cleanedText)
            }

            val toolActions = pendingToolCalls.map { ModelAction(it.name, it.args) }
            pendingToolCalls = emptyList()
            val actions = toolActions.ifEmpty { extraction.actions }
            val action = actions.firstOrNull() ?: break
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
            val outcome = handleModelAction(
                action,
                ResumeContext(
                    userText = userText,
                    useComputerUseModel = useComputerUseModel,
                    priorNotes = resultNotes.toList(),
                    attemptedActions = attemptedActions.toSet(),
                    systemPrompt = systemPrompt,
                ),
            )
            outcome.event?.let { emit(it) }
            outcome.note?.let(resultNotes::add)
            if (actions.size > 1) {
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
            var followUpToolCalls = emptyList<ModelToolCall>()
            streamForRequest(
                useComputerUseModel = useComputerUseModel,
                // Reuse the same system prompt for all follow-up steps in this turn.
                systemPrompt = systemPrompt,
                userPrompt = followUpPrompt,
            ).collect { result ->
                when (result) {
                    is InferenceResult.Partial -> {
                        followUpText += result.token
                        emit(AgentEvent.Token(result.token))
                    }
                    is InferenceResult.Complete -> {
                        finalSource = result.source
                        followUpToolCalls = result.toolCalls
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
                emit(followUpFailure!!)
                break
            }
            if (followUpText.isBlank() && followUpToolCalls.isEmpty()) {
                emit(AgentEvent.Error("Copilot couldn't verify the last action — please check the screen."))
                break
            }
            currentResponse = followUpText
            pendingToolCalls = followUpToolCalls
        }

        val finalText = buildString {
            append(responseText)
            if (resultNotes.isNotEmpty()) {
                if (isNotEmpty()) append("\n")
                append(resultNotes.joinToString("\n"))
            }
        }.trim()
        return AgentTurnResult(fullText = finalText, source = finalSource)
    }

    /**
     * Finds `ACTION:{"tool":"...","args":{...}}` lines in the model output.
     * Fallback path for backends that cannot emit structured function calls.
     * Returns the text with those lines removed plus the parsed actions.
     */
    internal fun extractActions(rawText: String): ExtractionResult {
        val actions = mutableListOf<ModelAction>()
        val cleaned = StringBuilder()

        rawText.lines().forEach { line ->
            val candidate = line.trim().removeSurrounding("`").trim()
            val match = ACTION_LINE_REGEX.find(candidate)
            if (match != null) {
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

    /**
     * Waits for the on-screen UI to actually change after an action before the
     * model is asked to verify/plan the next step. Compares semantic UI state
     * (foreground app + visible text), not just timestamps, so the follow-up
     * sees a refreshed screen. Falls back to the latest snapshot on timeout.
     */
    private suspend fun awaitActionSnapshot(
        action: ModelAction,
        previous: DeviceContextSnapshot,
    ): DeviceContextSnapshot {
        if (action.toolName !in UI_REFRESH_TOOLS) return contextProvider.snapshot.value
        val beforeKey = uiStateKey(previous)
        return withTimeoutOrNull(UI_REFRESH_TIMEOUT_MS) {
            contextProvider.snapshot.first { uiStateKey(it) != beforeKey }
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
        appendLine("If complete, answer briefly without an action. Otherwise, request at most one next action.")
        append("Do not repeat an action unless the updated state shows it did not take effect.")
    }

    // -----------------------------------------------------------------------
    // Action dispatch
    // -----------------------------------------------------------------------

    /**
     * Routes a model-requested action:
     *  - agent meta-tools (progress, memory, workflows) handled internally
     *  - argument disambiguation may park a [PendingChoice]
     *  - SAFE → execute immediately; CONFIRM/IRREVERSIBLE → park [PendingAction]
     */
    private suspend fun handleModelAction(action: ModelAction, ctx: ResumeContext): ActionOutcome {
        when (action.toolName) {
            "reportProgress" -> return handleReportProgress(action)
            "rememberFact" -> return handleMemoryTool(action, remember = true)
            "forgetFact" -> return handleMemoryTool(action, remember = false)
        }
        if (action.toolName in WORKFLOW_TOOLS) {
            return handleWorkflowAction(action, ctx)
        }
        if (!actionExecutor.isKnownTool(action.toolName)) {
            return ActionOutcome(AgentEvent.Error("Unknown action '${action.toolName}' — ignored."))
        }

        // Resolve ambiguous targets (contacts, SIMs, apps) before the risk gate.
        var resolvedAction = action
        when (val disambiguation = actionExecutor.disambiguate(action.toolName, action.args)) {
            is Disambiguation.Invalid ->
                return ActionOutcome(null, "⚠️ ${disambiguation.message}", continueAgent = true)
            is Disambiguation.ChoiceNeeded -> {
                val options = disambiguation.options.take(MAX_CHOICE_OPTIONS)
                val pending = PendingChoice(
                    id = UUID.randomUUID().toString(),
                    question = disambiguation.question,
                    options = options,
                )
                pendingChoiceContexts[pending.id] = ChoiceContext(
                    toolName = action.toolName,
                    resume = ctx,
                    resolve = disambiguation.resolve,
                )
                pendingChoicesById[pending.id] = pending
                _pendingChoices.value = pendingChoicesById.values.toList()
                return ActionOutcome(AgentEvent.NeedsChoice(pending.question, pending.options))
            }
            is Disambiguation.Ready -> resolvedAction = action.copy(args = disambiguation.args)
        }

        return when (actionExecutor.riskFor(resolvedAction.toolName)) {
            RiskTier.SAFE -> {
                val result = executeTool(resolvedAction.toolName, resolvedAction.args)
                Timber.i("SAFE tool executed: %s → %s", resolvedAction.toolName, result)
                if (result is ActionResult.Success) {
                    workflowAgent.recordStep(
                        resolvedAction.toolName,
                        resolvedAction.args,
                        describeAction(resolvedAction.toolName, resolvedAction.args),
                    )
                }
                val note = when (result) {
                    is ActionResult.Success -> "→ ${result.message}"
                    is ActionResult.Failure -> "⚠️ ${result.message}"
                }
                ActionOutcome(
                    AgentEvent.ToolCall(resolvedAction.toolName, resolvedAction.args),
                    note,
                    continueAgent = result is ActionResult.Success,
                )
            }
            else -> {
                val pending = PendingAction(
                    id = UUID.randomUUID().toString(),
                    toolName = resolvedAction.toolName,
                    title = describeAction(resolvedAction.toolName, resolvedAction.args),
                    detail = summarizeArgs(resolvedAction.args),
                    risk = actionExecutor.riskFor(resolvedAction.toolName),
                    args = resolvedAction.args,
                )
                pendingActionsMap[pending.id] = pending
                pendingResumes[pending.id] = ctx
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

    private fun handleReportProgress(action: ModelAction): ActionOutcome {
        val goal = action.args["goal"].orEmpty().ifBlank { "Current task" }
        val step = action.args["step"]?.toIntOrNull() ?: 0
        val total = action.args["total"]?.toIntOrNull() ?: 0
        return ActionOutcome(
            event = AgentEvent.ProgressUpdate(goal = goal, currentStep = step, totalSteps = total),
            note = "Progress reported: step $step/$total — $goal",
            continueAgent = true,
        )
    }

    private suspend fun handleMemoryTool(action: ModelAction, remember: Boolean): ActionOutcome {
        val query = (if (remember) action.args["fact"] else action.args["query"]).orEmpty()
        val message = if (remember) memoryAgent.rememberFact(query) else memoryAgent.forgetFacts(query)
        return ActionOutcome(
            event = AgentEvent.ToolCall(action.toolName, action.args),
            note = "→ $message",
            continueAgent = true,
        )
    }

    private suspend fun handleWorkflowAction(action: ModelAction, ctx: ResumeContext): ActionOutcome {
        when (action.toolName) {
            "listWorkflows" -> {
                val workflows = workflowAgent.getAllWorkflows().first()
                val note = if (workflows.isEmpty()) {
                    "No saved workflows"
                } else {
                    "Saved workflows: " + workflows.take(8).joinToString("; ") {
                        buildString {
                            append("${it.name} (trigger: ${it.triggerPhrase})")
                            it.scheduleTime?.let { t -> append(", daily at $t") }
                        }
                    }
                }
                return ActionOutcome(AgentEvent.ToolCall(action.toolName, action.args), note)
            }
            "startWorkflowRecording" -> {
                val name = action.args["name"].orEmpty().ifBlank { "Unnamed workflow" }
                val started = workflowAgent.startRecording(name)
                val note = if (started) {
                    "Recording workflow '$name' — perform the actions, then ask me to stop and save it."
                } else {
                    "⚠️ Already recording a workflow"
                }
                return ActionOutcome(
                    AgentEvent.ToolCall(action.toolName, action.args),
                    note,
                    continueAgent = true,
                )
            }
            "saveWorkflow" -> {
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
        pendingResumes[pending.id] = ctx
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
        "saveWorkflow", "runWorkflow", "deleteWorkflow", "stopWorkflowRecording",
        "setWorkflowSchedule" -> RiskTier.CONFIRM
        else -> RiskTier.SAFE
    }

    // -----------------------------------------------------------------------
    // Workflow trigger offers
    // -----------------------------------------------------------------------

    /** Parks a runWorkflow confirmation when a saved trigger phrase matches. */
    private suspend fun offerWorkflowTrigger(
        entity: WorkflowEntity,
        userText: String,
        sid: String,
        emit: suspend (AgentEvent) -> Unit,
    ) {
        val pending = PendingAction(
            id = UUID.randomUUID().toString(),
            toolName = "runWorkflow",
            title = "Run workflow '${entity.name}'?",
            detail = "Trigger: \"${entity.triggerPhrase}\"",
            risk = RiskTier.CONFIRM,
            args = mapOf("name" to entity.name),
        )
        pendingActionsMap[pending.id] = pending
        pendingResumes[pending.id] = ResumeContext(
            userText = userText,
            useComputerUseModel = isComputerUseRequest(userText),
            priorNotes = emptyList(),
        )
        _pendingActions.value = pendingActionsMap.values.toList()
        val note = "I found a matching workflow: '${entity.name}'. Confirm below to run it."
        persistExchange(userText, note, sid)
        emit(
            AgentEvent.NeedsConfirmation(
                actionId = pending.id,
                title = pending.title,
                detail = pending.detail,
                irreversible = false,
            )
        )
    }

    // -----------------------------------------------------------------------
    // Confirmation & choice gates
    // -----------------------------------------------------------------------

    /** Called by the UI when the user approves a pending action. Returns a cold Flow. */
    fun confirmAction(actionId: String): Flow<AgentEvent> = channelFlow {
        if (!sendMutex.tryLock()) {
            send(AgentEvent.Error("Copilot is still processing your previous message — please wait."))
            return@channelFlow
        }
        try {
            confirmActionInner(actionId) { send(it) }
        } finally {
            sendMutex.unlock()
        }
    }

    /** Shared confirmation path — caller must hold [sendMutex]. */
    private suspend fun confirmActionInner(
        actionId: String,
        emit: suspend (AgentEvent) -> Unit,
    ) {
        val action = pendingActionsMap.remove(actionId) ?: run {
            Timber.w("confirmAction: unknown actionId %s", actionId)
            emit(AgentEvent.Error("That action is no longer pending."))
            return
        }
        _pendingActions.value = pendingActionsMap.values.toList()

        val sid = currentSessionId()
        val resume = pendingResumes.remove(actionId)
        val beforeSnapshot = contextProvider.snapshot.value
        val result = executeConfirmedAction(action)
        val launchNote = if (result.success && action.toolName == "launchApp") {
            verifyAppLaunched(action.args)
        } else null
        val text = buildString {
            append(if (result.success) "✅ " else "⚠️ ")
            append(result.message)
            launchNote?.let { append("\n").append(it) }
        }
        appendAgentMessageNow("${action.title}\n$text", sid)
        emit(AgentEvent.Token("$text\n"))

        // Resume the observe–act loop so multi-step plans continue after confirm.
        if (result.success && resume != null) {
            val modelAction = ModelAction(action.toolName, action.args)
            val updatedSnapshot = awaitActionSnapshot(modelAction, beforeSnapshot)
            val followUpPrompt = buildActionContinuationPrompt(
                userText = resume.userText,
                action = modelAction,
                result = result.message,
                snapshot = updatedSnapshot,
            )
            val turn = runAgentTurn(
                userText = resume.userText,
                firstPrompt = followUpPrompt,
                useComputerUseModel = resume.useComputerUseModel,
                priorNotes = resume.priorNotes,
                priorAttempts = resume.attemptedActions,
                systemPromptOverride = resume.systemPrompt.ifBlank { null },
            ) { emit(it) }
            if (turn.fullText.isNotBlank()) {
                appendAgentMessageNow(turn.fullText, sid)
            }
            emit(AgentEvent.ResponseComplete(turn.fullText, turn.source))
        } else {
            emit(AgentEvent.ResponseComplete(text, InferenceSource.CLOUD))
        }
    }

    /** Called by the UI when the user picks a disambiguation option. Returns a cold Flow. */
    fun selectChoice(choiceId: String, optionId: String): Flow<AgentEvent> = channelFlow {
        if (!sendMutex.tryLock()) {
            send(AgentEvent.Error("Copilot is still processing your previous message — please wait."))
            return@channelFlow
        }
        try {
            selectChoiceInner(choiceId, optionId) { send(it) }
        } finally {
            sendMutex.unlock()
        }
    }

    private suspend fun selectChoiceInner(
        choiceId: String,
        optionId: String,
        emit: suspend (AgentEvent) -> Unit,
    ) {
        val context = pendingChoiceContexts.remove(choiceId)
        pendingChoicesById.remove(choiceId)
        _pendingChoices.value = pendingChoicesById.values.toList()
        if (context == null) {
            emit(AgentEvent.Error("That choice is no longer pending."))
            return
        }

        val resolvedArgs = context.resolve(optionId)
        if (resolvedArgs == null) {
            emit(AgentEvent.Error("Could not apply that selection — please try again."))
            return
        }

        val sid = currentSessionId()
        val action = ModelAction(context.toolName, resolvedArgs)
        val beforeSnapshot = contextProvider.snapshot.value
        val outcome = handleModelAction(action, context.resume)
        outcome.event?.let { emit(it) }

        if (outcome.continueAgent) {
            val updatedSnapshot = awaitActionSnapshot(action, beforeSnapshot)
            val followUpPrompt = buildActionContinuationPrompt(
                userText = context.resume.userText,
                action = action,
                result = outcome.note,
                snapshot = updatedSnapshot,
            )
            val turn = runAgentTurn(
                userText = context.resume.userText,
                firstPrompt = followUpPrompt,
                useComputerUseModel = context.resume.useComputerUseModel,
                priorNotes = context.resume.priorNotes,
                priorAttempts = context.resume.attemptedActions,
                systemPromptOverride = context.resume.systemPrompt.ifBlank { null },
            ) { emit(it) }
            if (turn.fullText.isNotBlank()) {
                appendAgentMessageNow(turn.fullText, sid)
            }
            emit(AgentEvent.ResponseComplete(turn.fullText, turn.source))
        } else if (outcome.event == null || outcome.event is AgentEvent.ToolCall) {
            val message = outcome.note.orEmpty()
            if (message.isNotBlank()) {
                appendAgentMessageNow(message, sid)
            }
            emit(AgentEvent.ResponseComplete(message, InferenceSource.CLOUD))
        }
    }

    private data class ConfirmedResult(val success: Boolean, val message: String)

    /** Routes tool execution through the capability registry's privilege gate when present. */
    private suspend fun executeTool(toolName: String, args: Map<String, String>): ActionResult =
        capabilityRegistry?.execute(toolName, args) ?: actionExecutor.execute(toolName, args)

    private suspend fun executeConfirmedAction(action: PendingAction): ConfirmedResult = when (action.toolName) {
        "runWorkflow" -> runWorkflowConfirmed(action.args["name"])
        "saveWorkflow" -> saveWorkflowConfirmed(action.args)
        "deleteWorkflow" -> deleteWorkflowConfirmed(action.args["name"])
        "setWorkflowSchedule" -> setWorkflowScheduleConfirmed(action.args)
        "stopWorkflowRecording" -> stopWorkflowRecordingConfirmed(action.args["triggerPhrase"])
        else -> when (val result = executeTool(action.toolName, action.args)) {
            is ActionResult.Success -> {
                workflowAgent.recordStep(
                    action.toolName,
                    action.args,
                    describeAction(action.toolName, action.args),
                )
                ConfirmedResult(true, result.message)
            }
            is ActionResult.Failure -> ConfirmedResult(false, result.message)
        }
    }

    /**
     * Post-launch verification: gives the activity manager a moment to bring
     * the target forward, then checks the accessibility-reported foreground
     * package against the requested target.
     */
    private suspend fun verifyAppLaunched(args: Map<String, String>): String? {
        val target = (args["packageName"] ?: args["appName"])?.trim()
            ?.takeIf { it.isNotBlank() } ?: return null
        kotlinx.coroutines.delay(LAUNCH_VERIFY_DELAY_MS)
        val fg = contextProvider.snapshot.value.foregroundApp ?: return null
        val matches = fg.packageName == target ||
            fg.packageName.startsWith("$target.") ||
            fg.appLabel.equals(target, ignoreCase = true)
        return if (matches) {
            "✓ verified — ${fg.appLabel} is in the foreground"
        } else {
            "⚠ could not confirm '$target' reached the foreground (current: ${fg.appLabel})"
        }
    }

    private suspend fun stopWorkflowRecordingConfirmed(triggerPhrase: String?): ConfirmedResult {
        val entity = workflowAgent.stopRecording(triggerPhrase.orEmpty())
            ?: return ConfirmedResult(false, "No active workflow recording")
        return ConfirmedResult(true, "Workflow '${entity.name}' saved")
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

    private suspend fun setWorkflowScheduleConfirmed(args: Map<String, String>): ConfirmedResult {
        val name = args["name"]?.takeIf { it.isNotBlank() }
            ?: return ConfirmedResult(false, "Missing workflow name")
        val entity = workflowAgent.findWorkflowByName(name)
            ?: return ConfirmedResult(false, "Workflow '$name' not found")
        val raw = args["time"]?.trim().orEmpty()
        val cleared = raw.equals("none", true) || raw.equals("clear", true) || raw.isBlank()
        val time = if (cleared) null else raw
        return if (workflowAgent.setSchedule(entity, time)) {
            ConfirmedResult(
                true,
                if (time == null) "Schedule cleared for '${entity.name}'"
                else "'${entity.name}' will run daily at $time",
            )
        } else {
            ConfirmedResult(false, "Invalid time '$raw' — use HH:mm (24h) or 'none'")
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
        pendingResumes.clear()
        pendingChoiceContexts.clear()
        pendingChoicesById.clear()
        _pendingActions.value = emptyList()
        _pendingChoices.value = emptyList()
        _conversationHistory.value = emptyList()
        exchangesSinceDistill = 0
        scope.launch {
            runCatching { preferences.setCurrentSessionId(newId) }
        }
        Timber.i("Started new Copilot session %s", newId)
    }

    /**
     * Wipes all persisted chat history and starts a fresh session.
     * Privacy action — there is no undo.
     */
    fun clearHistory() {
        startNewSession()
        scope.launch {
            runCatching { sessionRepository.deleteAllSessions() }
                .onFailure { Timber.w(it, "Failed to delete chat history") }
        }
        Timber.i("Chat history cleared")
    }

    /** Called by the UI when the user rejects a pending action. */
    fun rejectAction(actionId: String) {
        val action = pendingActionsMap.remove(actionId) ?: run {
            Timber.w("rejectAction: unknown actionId %s", actionId)
            return
        }
        pendingResumes.remove(actionId)
        _pendingActions.value = pendingActionsMap.values.toList()
        scope.launch {
            appendAgentMessageNow("❌ Cancelled: ${action.title}", currentSessionId())
        }
    }

    /** Dismisses a pending choice without executing anything. */
    fun dismissChoice(choiceId: String) {
        pendingChoiceContexts.remove(choiceId)
        pendingChoicesById.remove(choiceId)
        _pendingChoices.value = pendingChoicesById.values.toList()
    }

    private suspend fun appendAgentMessageNow(text: String, sid: String) {
        val updated = _conversationHistory.value + ChatMessage(text = text, fromUser = false)
        _conversationHistory.value = updated
        sessionRepository.saveSession(sid, updated)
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

    private suspend fun buildSystemPrompt(userText: String): String {
        val context = ContextFormattingUtil.format(contextProvider.snapshot.value)
        // Query-aware memory: prefer facts relevant to this request, fall back
        // to the most recent memories when nothing matches.
        val memories = memoryAgent.getMemoriesForPrompt(userText.ifBlank { null }, 20)
            .joinToString("\n") { "- ${it.summary}" }
        return buildString {
            appendLine(COPILOT_PERSONA)
            appendLine()
            appendLine("=== WHAT I KNOW ABOUT YOU ===")
            if (memories.isNotBlank()) appendLine(memories) else appendLine("No prior preferences stored yet.")
            appendLine()
            capabilityRegistry?.let { append(it.describeForPrompt()); appendLine() }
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

    private fun isComputerUseRequest(userText: String): Boolean {
        if (COMPUTER_USE_INTENT_REGEX.containsMatchIn(userText)) return true
        // Deictic references ("this app", "the screen") only make sense when a
        // third-party app is actually foregrounded with readable UI content.
        val snapshot = contextProvider.snapshot.value
        val hasScreenContent = (snapshot.screenText?.visibleText?.size ?: 0) >= 3
        val foregroundPackage = snapshot.foregroundApp?.packageName
        val thirdPartyForeground = foregroundPackage != null &&
            !foregroundPackage.startsWith("com.android.") &&
            foregroundPackage != "com.copilot.android"
        return hasScreenContent && thirdPartyForeground &&
            COMPUTER_USE_CONTEXT_REGEX.containsMatchIn(userText)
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

    companion object {
        private const val DISTILL_EVERY_N_MESSAGES = 10

        /** Pending confirmations/choices expire after this long to avoid stale approvals. */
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
        private const val MAX_CHOICE_OPTIONS = 8
        private const val UI_REFRESH_TIMEOUT_MS = 1_200L
        private const val LAUNCH_VERIFY_DELAY_MS = 900L
        private val COMPUTER_USE_INTENT_REGEX = Regex(
            "(?i)\\b(tap|click|type|scroll|swipe|select|fill in|open|launch|navigate|press back|press home|press recents|" +
                "on[- ]screen|screen element|interact with (?:the )?screen)\\b"
        )
        private val COMPUTER_USE_CONTEXT_REGEX = Regex(
            "(?i)\\b(this app|the app|on (?:my )?screen|navigate to|go back to|bring up|menu|page)\\b"
        )
        private val UI_REFRESH_TOOLS = setOf(
            "pressBack", "pressHome", "pressRecents", "scrollDown", "scrollUp",
            "clickText", "clickElement", "typeText", "launchApp",
            "makeCall", "sendSms",
        )

        /** Matches a whole `ACTION:{...}` JSON payload on its own line. */
        private val ACTION_LINE_REGEX = Regex("""^ACTION:(\s*\{.*\})\s*$""", RegexOption.MULTILINE)
        private val WORKFLOW_TOOLS = setOf(
            "listWorkflows",
            "saveWorkflow",
            "runWorkflow",
            "deleteWorkflow",
            "setWorkflowSchedule",
            "startWorkflowRecording",
            "stopWorkflowRecording",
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
- Save, record and replay named device workflows
- Remember user preferences and habits (explicit rememberFact/forgetFact tools)
- Search and read files inside the user's indexed folder (searchFiles/readIndexedFile)
- Manage Google Calendar, Gmail, Docs, Sheets and Slides, and search YouTube
  when a Google account is connected in Settings
- Report device vitals: battery, storage, memory, network, date/time
- Get the device's current location, copy text to clipboard
- Lock the screen, and reboot/shutdown/wipe when device-admin or
  device-owner privileges (or the Shizuku bridge) allow it — check
  getDeviceAdminStatus first when unsure

To perform a device action, call the matching function tool that is provided to
you (preferred). Only if function calling is unavailable, emit a line in
EXACTLY this format as a fallback:
ACTION:{"tool":"<toolName>","args":{"<arg>":"<value>"}}
Args are strings; booleans are "true"/"false". Only request actions when the
user actually asked for them — never speculatively.

Behaviour rules:
- Always confirm BEFORE launching an app, changing a setting, starting/stopping
  Copilot's background service, making calls, sending messages, or taking
  irreversible actions (the system handles confirmation automatically)
- For multi-step plans, call reportProgress with the goal and step x/y so the
  user can see progress
- When a request is ambiguous (multiple contacts, SIMs or apps match), the
  system will present tappable choices — do not guess
- Android only permits Copilot to start or stop its own service, not services
  owned by other apps; never claim otherwise
- If multiple contacts match, the system asks the user to pick one
- If multiple SIM cards exist, the system asks which one to use
- For saved workflow replay, ask for a single confirmation covering all steps;
  saved trigger phrases auto-offer the workflow when spoken
- Use startWorkflowRecording/stopWorkflowRecording when the user asks to
  record what they do; use saveWorkflow for LLM-planned workflows
- Use rememberFact when the user explicitly asks you to remember something;
  use forgetFact to remove memories
- Use undoLast when the user asks to undo or revert the last reversible change
- Do not claim to search the live web or run code; those tools are not configured
- For questions about the user's files, use searchFiles then readIndexedFile;
  if no folder is indexed, tell the user to pick one in Settings
- Google Workspace tools (googleCalendar*, gmail*, googleDocs*, googleSheets*,
  googleSlides*, youtubeSearch) need a connected account — if they report not
  connected, ask the user to connect Google in Settings → Integrations
- Calendar event times must be ISO 8601 datetimes; compute them from the
  current date/time context before calling googleCalendarCreate
- saveWorkflow args: name, triggerPhrase, stepsJson — stepsJson is a JSON
  array of {"toolName":"...","args":{...},"description":"..."} using only the
  device tools above
- Never inspect, screenshot, or automate an app while the Privacy Shield is active
- Prefer clickElement with a visible text label, contentDescription, or viewId
  when interacting with UI
- Be concise — this is a device assistant, not a conversational chatbot
- When context from the device is provided, use it to give relevant answers

Always be direct, helpful and trustworthy.
""".trimIndent()
    }
}
