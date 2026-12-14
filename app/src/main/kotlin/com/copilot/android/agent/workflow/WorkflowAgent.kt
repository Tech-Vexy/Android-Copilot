package com.copilot.android.agent.workflow

import com.copilot.android.agent.device.ActionResult
import com.copilot.android.agent.device.DeviceActionExecutor
import com.copilot.android.core.RiskTier
import com.copilot.android.core.telemetry.AgentTracing
import com.copilot.android.data.db.WorkflowDao
import com.copilot.android.data.db.WorkflowEntity
import com.copilot.android.data.db.WorkflowRunDao
import com.copilot.android.data.db.WorkflowRunEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Workflow Agent:
 *  - RECORD mode: captures DeviceActionAgent tool invocations into an ordered step list
 *  - PLAN mode: LLM generates a step plan which the user reviews & approves
 *  - REPLAY: executes saved workflow steps sequentially
 *
 * All modes respect the single-confirmation gate (workflow invocation confirms once).
 */
@Singleton
class WorkflowAgent @Inject constructor(
    private val workflowDao: WorkflowDao,
    private val actionExecutor: DeviceActionExecutor,
    private val workflowScheduler: WorkflowScheduler? = null,
    private val workflowRunDao: WorkflowRunDao? = null,
) {
    // -----------------------------------------------------------------------
    // Step model
    // -----------------------------------------------------------------------

    @Serializable
    data class WorkflowStep(
        val toolName: String,
        val args: Map<String, String>,
        val description: String,
    ) {
        fun toCommand(): String = "$toolName(${args.entries.joinToString { "${it.key}=${it.value}" }})"
    }

    @Serializable
    data class WorkflowPlan(
        val name: String,
        val triggerPhrase: String,
        val steps: List<WorkflowStep>,
    )

    // -----------------------------------------------------------------------
    // Recording
    // -----------------------------------------------------------------------

    private var isRecording = false
    private var recordingName: String? = null
    private val recordedSteps = mutableListOf<WorkflowStep>()

    fun startRecording(name: String): Boolean {
        if (isRecording) return false
        isRecording = true
        recordingName = name
        recordedSteps.clear()
        Timber.i("Recording workflow: %s", name)
        return true
    }

    fun recordStep(toolName: String, args: Map<String, String>, description: String) {
        if (isRecording) {
            recordedSteps.add(WorkflowStep(toolName, args, description))
            Timber.d("Recorded step: %s", toolName)
        }
    }

    suspend fun stopRecording(triggerPhrase: String): WorkflowEntity? {
        if (!isRecording) return null
        isRecording = false
        if (recordedSteps.isEmpty()) return null
        val name = recordingName ?: "Unnamed workflow"
        recordingName = null

        val entity = WorkflowEntity(
            id = UUID.randomUUID().toString(),
            name = name,
            triggerPhrase = triggerPhrase,
            stepsJson = Json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(WorkflowStep.serializer()),
                recordedSteps.toList()
            ),
            isLlmPlanned = false,
        )
        workflowDao.insert(entity)
        Timber.i("Saved workflow '%s' with %d steps", name, recordedSteps.size)
        recordedSteps.clear()
        return entity
    }

    // -----------------------------------------------------------------------
    // Plan mode
    // -----------------------------------------------------------------------

    /**
     * Creates a workflow from an LLM-generated plan.
     * The plan is scanned by [WorkflowGuard] before persistence.
     */
    suspend fun savePlannedWorkflow(plan: WorkflowPlan): WorkflowSaveResult {
        val scan = WorkflowGuard.scan(plan) { actionExecutor.isKnownTool(it) }
        if (!scan.isSafe) {
            Timber.w("Workflow '%s' blocked by guard: %s", plan.name, scan.violations)
            return WorkflowSaveResult.Blocked(scan.violations)
        }

        val entity = WorkflowEntity(
            id = UUID.randomUUID().toString(),
            name = plan.name,
            triggerPhrase = plan.triggerPhrase,
            stepsJson = Json.encodeToString(
                kotlinx.serialization.builtins.ListSerializer(WorkflowStep.serializer()),
                plan.steps
            ),
            isLlmPlanned = true,
        )
        workflowDao.insert(entity)
        Timber.i("Saved LLM-planned workflow '%s' with %d steps", plan.name, plan.steps.size)
        return WorkflowSaveResult.Success(entity)
    }

    /**
     * Validates a workflow plan without persisting it.
     * Returns an empty list when safe, or human-readable violation messages.
     */
    fun validateWorkflowSteps(
        name: String,
        triggerPhrase: String,
        stepsJson: String,
    ): List<String> {
        val steps = try {
            Json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(WorkflowStep.serializer()),
                stepsJson,
            )
        } catch (e: Exception) {
            return listOf("Invalid steps JSON: ${e.message}")
        }
        val scan = WorkflowGuard.scan(
            WorkflowPlan(name = name, triggerPhrase = triggerPhrase, steps = steps)
        ) { actionExecutor.isKnownTool(it) }
        return if (scan.isSafe) emptyList() else scan.violations
    }

    /** Saves a workflow from a JSON array of [WorkflowStep] objects. */
    suspend fun saveWorkflowSteps(
        name: String,
        triggerPhrase: String,
        stepsJson: String,
    ): WorkflowSaveResult {
        val steps = try {
            Json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(WorkflowStep.serializer()),
                stepsJson,
            )
        } catch (e: Exception) {
            Timber.w(e, "Failed to decode workflow steps JSON")
            return WorkflowSaveResult.Blocked(listOf("Invalid steps JSON: ${e.message}"))
        }
        return savePlannedWorkflow(
            WorkflowPlan(name = name, triggerPhrase = triggerPhrase, steps = steps)
        )
    }

    /** Parses the LLM's workflow plan JSON into a reviewable plan object. */
    fun parsePlanJson(json: String): WorkflowPlan? = try {
        Json.decodeFromString(WorkflowPlan.serializer(), json)
    } catch (e: Exception) {
        Timber.w(e, "Failed to parse workflow plan JSON")
        null
    }

    // -----------------------------------------------------------------------
    // Replay
    // -----------------------------------------------------------------------

    /**
     * Executes a saved workflow. Returns a Flow of step results.
     * The caller must have already shown the single-confirmation card.
     */
    suspend fun executeWorkflow(
        entity: WorkflowEntity,
        triggerSource: String = TRIGGER_MANUAL,
    ): List<StepResult> {
        return AgentTracing.span(
            name = "workflow.execute",
            operation = "workflow.execute",
            data = mapOf(
                "workflow.id" to entity.id,
                "workflow.name" to entity.name,
                "workflow.trigger" to triggerSource,
                "gen_ai.pipeline.name" to "copilot-workflows",
            ),
        ) { ctx ->
            executeWorkflowInternal(entity, triggerSource).also { results ->
                ctx.span?.setData(
                    "workflow.success",
                    results.none { it is StepResult.Failure },
                )
            }
        }
    }

    private suspend fun executeWorkflowInternal(
        entity: WorkflowEntity,
        triggerSource: String,
    ): List<StepResult> {
        val startedAt = System.currentTimeMillis()
        val steps = try {
            Json.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(WorkflowStep.serializer()),
                entity.stepsJson
            )
        } catch (e: Exception) {
            Timber.e(e, "Failed to decode workflow steps")
            recordRun(entity, triggerSource, startedAt, listOf(StepResult.Failure("Workflow is corrupted: cannot parse steps")))
            return listOf(StepResult.Failure("Workflow is corrupted: cannot parse steps"))
        }

        val scan = WorkflowGuard.scan(
            WorkflowPlan(entity.name, entity.triggerPhrase, steps)
        ) { actionExecutor.isKnownTool(it) }
        if (!scan.isSafe) {
            Timber.w("Workflow '%s' blocked at execution: %s", entity.name, scan.violations)
            val failure = StepResult.Failure("Workflow blocked by security guard: ${scan.message()}")
            recordRun(entity, triggerSource, startedAt, listOf(failure))
            return listOf(failure)
        }

        Timber.i("Executing workflow '%s' — %d steps", entity.name, steps.size)
        val results = mutableListOf<StepResult>()

        for ((index, step) in steps.withIndex()) {
            val result = executeStep(step)
            results.add(result)
            if (result is StepResult.Failure && result.fatal) {
                Timber.w("Workflow aborted at step %d: %s", index, result.message)
                break
            }
            kotlinx.coroutines.delay(STEP_DELAY_MS)
        }

        workflowDao.recordRun(entity.id)
        recordRun(entity, triggerSource, startedAt, results)
        return results
    }

    /** Writes a [WorkflowRunEntity] row summarising this execution. */
    private suspend fun recordRun(
        entity: WorkflowEntity,
        triggerSource: String,
        startedAt: Long,
        results: List<StepResult>,
    ) {
        val dao = workflowRunDao ?: return
        val failures = results.filterIsInstance<StepResult.Failure>()
        val succeeded = results.count { it is StepResult.Success }
        val status = when {
            failures.isEmpty() -> "success"
            failures.any { it.fatal } || results.size == 1 && failures.size == 1 -> "failed"
            else -> "partial"
        }
        dao.insert(
            WorkflowRunEntity(
                workflowId = entity.id,
                startedAt = startedAt,
                finishedAt = System.currentTimeMillis(),
                triggerSource = triggerSource,
                status = status,
                stepsTotal = results.size,
                stepsSucceeded = succeeded,
                errorSummary = failures.firstOrNull()?.message?.take(ERROR_SUMMARY_MAX_CHARS),
            )
        )
    }

    private suspend fun executeStep(step: WorkflowStep): StepResult {
        val result: ActionResult = actionExecutor.execute(step.toolName, step.args)
        return when (result) {
            is ActionResult.Success -> StepResult.Success(step.description)
            is ActionResult.Failure -> StepResult.Failure(
                message = "Step ${step.description} failed: ${result.message}",
                // Failures of irreversible steps abort the workflow — continuing
                // past e.g. a failed SMS send could produce surprising side effects.
                fatal = actionExecutor.riskFor(step.toolName) == RiskTier.IRREVERSIBLE,
            )
        }
    }

    // -----------------------------------------------------------------------
    // Trigger matching
    // -----------------------------------------------------------------------

    /**
     * Returns the best-matching saved workflow for a user utterance, or null.
     * A workflow matches when its trigger phrase appears as a whole-word
     * phrase inside the (normalized) user text; the longest trigger wins.
     * Matches that only occur inside a negated phrase ("don't call mum") are
     * rejected — a trigger must appear at least once without a preceding
     * negation cue.
     */
    suspend fun matchTrigger(userText: String): WorkflowEntity? {
        val normalized = normalizeTriggerText(userText)
        if (normalized.length < 3) return null
        val padded = " $normalized "
        return workflowDao.getAllWorkflows().first()
            .filter { entity ->
                val trigger = normalizeTriggerText(entity.triggerPhrase)
                trigger.length >= 3 && " $trigger " in padded &&
                    hasNonNegatedOccurrence(padded, trigger)
            }
            .maxByOrNull { normalizeTriggerText(it.triggerPhrase).length }
    }

    private fun normalizeTriggerText(text: String): String =
        text.trim().lowercase().replace(Regex("\\s+"), " ")

    /**
     * True when [trigger] occurs in the space-padded [paddedText] at least once
     * without a negation cue in the [NEGATION_WINDOW] words before it.
     */
    private fun hasNonNegatedOccurrence(paddedText: String, trigger: String): Boolean {
        val needle = " $trigger "
        var index = paddedText.indexOf(needle)
        while (index >= 0) {
            val precedingText = paddedText.substring(0, index).trim()
            val preceding = precedingText.split(' ').filter { it.isNotEmpty() }
            val hasCue = preceding.takeLast(NEGATION_WINDOW).any { it in NEGATION_CUES } ||
                NEGATION_BIGRAMS.any { it in precedingText.takeLast(24) }
            if (!hasCue) {
                return true
            }
            index = paddedText.indexOf(needle, index + 1)
        }
        return false
    }

    // -----------------------------------------------------------------------
    // Queries
    // -----------------------------------------------------------------------

    fun getAllWorkflows(): Flow<List<WorkflowEntity>> = workflowDao.getAllWorkflows()

    suspend fun findWorkflowByName(name: String): WorkflowEntity? = workflowDao.findByName(name)

    suspend fun deleteWorkflow(entity: WorkflowEntity) {
        workflowScheduler?.cancel(entity.id)
        workflowRunDao?.deleteForWorkflow(entity.id)
        workflowDao.delete(entity)
    }

    suspend fun deleteWorkflowByName(name: String): Boolean {
        val entity = workflowDao.findByName(name) ?: return false
        workflowScheduler?.cancel(entity.id)
        workflowRunDao?.deleteForWorkflow(entity.id)
        workflowDao.delete(entity)
        return true
    }

    /**
     * Sets or clears ([scheduleTime] null) the daily "HH:mm" run schedule for
     * [entity], persisting it and (re)arming the WorkManager request.
     */
    suspend fun setSchedule(entity: WorkflowEntity, scheduleTime: String?): Boolean {
        val normalized = scheduleTime?.trim()?.takeIf { it.matches(SCHEDULE_REGEX) }
        if (scheduleTime != null && normalized == null) return false
        val updated = entity.copy(scheduleTime = normalized)
        workflowDao.update(updated)
        if (normalized == null) workflowScheduler?.cancel(entity.id)
        else workflowScheduler?.schedule(updated)
        return true
    }

    suspend fun runWorkflowByName(
        name: String,
        triggerSource: String = TRIGGER_ASSISTANT,
    ): WorkflowRunResult {
        val entity = workflowDao.findByName(name)
            ?: return WorkflowRunResult.NotFound(name)
        val results = executeWorkflow(entity, triggerSource)
        return WorkflowRunResult.Completed(entity, results)
    }

    companion object {
        const val TRIGGER_MANUAL = "manual"
        const val TRIGGER_SCHEDULED = "scheduled"
        const val TRIGGER_ASSISTANT = "assistant"

        private const val STEP_DELAY_MS = 800L // brief pause between steps for UI settle
        private const val ERROR_SUMMARY_MAX_CHARS = 200
        private const val NEGATION_WINDOW = 3
        val SCHEDULE_REGEX = Regex("""([01]\d|2[0-3]):[0-5]\d""")
        val NEGATION_CUES = setOf(
            "don't", "doesn't", "didn't", "never", "stop", "cancel",
            "without", "can't", "cannot", "won't", "isn't", "aren't",
            "dont", "doesnt", "didnt", "wont", "cant",
        )
        val NEGATION_BIGRAMS = setOf("do not", "does not", "did not")
    }
}

sealed interface StepResult {
    data class Success(val message: String) : StepResult
    data class Failure(
        val message: String,
        val fatal: Boolean = true,
    ) : StepResult
}

sealed interface WorkflowSaveResult {
    data class Success(val entity: WorkflowEntity) : WorkflowSaveResult
    data class Blocked(val violations: List<String>) : WorkflowSaveResult
}

sealed interface WorkflowRunResult {
    data class NotFound(val name: String) : WorkflowRunResult
    data class Completed(
        val entity: WorkflowEntity,
        val results: List<StepResult>,
    ) : WorkflowRunResult
}
