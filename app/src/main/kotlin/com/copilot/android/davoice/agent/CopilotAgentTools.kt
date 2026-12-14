package com.copilot.android.davoice.agent

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterType
import com.copilot.android.agent.device.ActionResult
import com.copilot.android.agent.device.DeviceActionExecutor
import com.copilot.android.agent.device.DeviceCapabilityRegistry
import com.copilot.android.agent.device.Disambiguation
import com.copilot.android.agent.memory.MemoryAgent
import com.copilot.android.agent.workflow.StepResult
import com.copilot.android.agent.workflow.WorkflowAgent
import com.copilot.android.agent.workflow.WorkflowRunResult
import com.copilot.android.agent.workflow.WorkflowSaveResult
import com.copilot.android.core.RiskTier
import com.copilot.android.core.inference.AgentToolDeclarations
import com.copilot.android.davoice.util.Obj
import com.copilot.android.davoice.util.asObj
import com.copilot.android.davoice.util.str
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.util.UUID

/**
 * Bridges Copilot's device tools to the DaVoice agent core.
 *
 * Every tool declared in [AgentToolDeclarations] becomes a DaVoice
 * [ToolDefinition] with a JSON-schema input. Handlers run on the agent's event
 * thread, so suspending work is wrapped in [runBlocking] with a timeout —
 * device actions are fast; anything slower should not block the voice loop.
 *
 * Tools whose [DeviceActionExecutor.riskFor] is CONFIRM or IRREVERSIBLE get an
 * `execution.confirmation` marker: the agent core then sends a `confirmTool`
 * request to the app before running the handler (wired to the on-screen
 * confirmation dialog in [com.copilot.android.davoice.DavoiceVoiceManager]).
 */
object CopilotAgentTools {

    /** Tools the DaVoice handler dispatches itself instead of DeviceActionExecutor. */
    private val META_TOOLS = AgentToolDeclarations.AGENT_ONLY_TOOLS

    /** Tools that need a spoken/tapped confirmation before they run. */
    private val CONFIRM_TOOLS: Set<String> = buildSet {
        AgentToolDeclarations.declarations.forEach { d ->
            if (d.name !in META_TOOLS && riskForStatic(d.name) != RiskTier.SAFE) add(d.name)
        }
        // Workflow mutations always confirm, matching AgentRunner's risk tiers.
        addAll(
            setOf(
                "saveWorkflow", "runWorkflow", "deleteWorkflow",
                "setWorkflowSchedule", "stopWorkflowRecording",
            ),
        )
    }

    private fun riskForStatic(name: String): RiskTier =
        DeviceActionExecutor.TOOL_RISKS[name] ?: RiskTier.IRREVERSIBLE

    fun build(
        capabilityRegistry: DeviceCapabilityRegistry,
        actionExecutor: DeviceActionExecutor,
        memoryAgent: MemoryAgent,
        workflowAgent: WorkflowAgent,
        onProgress: (goal: String, step: Int, total: Int) -> Unit,
    ): List<ToolDefinition> = AgentToolDeclarations.declarations.map { desc ->
        ToolDefinition(
            name = desc.name,
            description = desc.description,
            inputSchema = inputSchema(desc),
            execution = if (desc.name in CONFIRM_TOOLS) {
                mapOf("confirmation" to mapOf("message" to "Run \"${desc.name}\"?"))
            } else {
                null
            },
            handler = { args, _ ->
                dispatch(desc.name, args, capabilityRegistry, actionExecutor, memoryAgent, workflowAgent, onProgress)
            },
        )
    }

    private fun inputSchema(desc: ToolDescriptor): Obj {
        val properties = LinkedHashMap<String, Any?>()
        val required = mutableListOf<String>()
        (desc.requiredParameters + desc.optionalParameters).forEach { p ->
            properties[p.name] = mapOf(
                "type" to jsonType(p.type),
                "description" to (p.description ?: p.name),
            )
            if (desc.requiredParameters.any { it.name == p.name }) required += p.name
        }
        return mapOf(
            "type" to "object",
            "properties" to properties,
            "required" to required,
        )
    }

    private fun jsonType(type: ToolParameterType): String = when (type) {
        is ToolParameterType.Integer -> "integer"
        is ToolParameterType.Boolean -> "boolean"
        else -> "string"
    }

    private fun dispatch(
        name: String,
        args: Obj,
        capabilityRegistry: DeviceCapabilityRegistry,
        actionExecutor: DeviceActionExecutor,
        memoryAgent: MemoryAgent,
        workflowAgent: WorkflowAgent,
        onProgress: (String, Int, Int) -> Unit,
    ): Any? {
        val strArgs = args.mapNotNull { (k, v) ->
            v?.let { k to it.toString() }
        }.toMap()

        if (name in META_TOOLS) {
            return runBlocking { dispatchMeta(name, strArgs, memoryAgent, workflowAgent, onProgress) }
        }

        // Resolve ambiguous contacts/SIMs/apps first, same as AgentRunner.
        val resolved = runBlocking {
            withTimeoutOrNull(15_000) { actionExecutor.disambiguate(name, strArgs) }
        }
        val finalArgs = when (resolved) {
            is Disambiguation.Ready -> resolved.args
            is Disambiguation.Invalid ->
                return mapOf("ok" to false, "error" to resolved.message)
            is Disambiguation.ChoiceNeeded ->
                return mapOf(
                    "ok" to false,
                    "error" to "Ambiguous request. Options: " +
                        resolved.options.joinToString("; ") { it.label } +
                        ". Ask the user which one they mean, then call again.",
                )
            null -> strArgs
        }

        if (!capabilityRegistry.isToolAvailable(name)) {
            return mapOf("ok" to false, "error" to "Tool '$name' is not available right now (missing permission or privilege).")
        }

        val result = runBlocking {
            withTimeoutOrNull(60_000) { capabilityRegistry.execute(name, finalArgs) }
        } ?: return mapOf("ok" to false, "error" to "Tool '$name' timed out.")

        return when (result) {
            is ActionResult.Success -> mapOf("ok" to true, "message" to result.message)
            is ActionResult.Failure -> mapOf("ok" to false, "error" to result.message)
        }
    }

    private suspend fun dispatchMeta(
        name: String,
        args: Map<String, String>,
        memoryAgent: MemoryAgent,
        workflowAgent: WorkflowAgent,
        onProgress: (String, Int, Int) -> Unit,
    ): Any {
        return try {
            when (name) {
                "reportProgress" -> {
                    onProgress(
                        args["goal"].orEmpty().ifBlank { "Current task" },
                        args["step"]?.toIntOrNull() ?: 0,
                        args["total"]?.toIntOrNull() ?: 0,
                    )
                    mapOf("ok" to true)
                }
                "rememberFact" -> mapOf("ok" to true, "message" to memoryAgent.rememberFact(args["fact"].orEmpty()))
                "forgetFact" -> mapOf("ok" to true, "message" to memoryAgent.forgetFacts(args["query"].orEmpty()))
                "listWorkflows" -> {
                    val list = workflowAgent.getAllWorkflows().first()
                    val text = if (list.isEmpty()) "No saved workflows."
                    else list.joinToString("\n") { "- ${it.name} (say \"${it.triggerPhrase}\")" }
                    mapOf("ok" to true, "message" to text)
                }
                "saveWorkflow" -> {
                    val name = args["name"].orEmpty()
                    val trigger = args["triggerPhrase"].orEmpty()
                    val steps = args["stepsJson"].orEmpty()
                    when (val r = workflowAgent.saveWorkflowSteps(name, trigger, steps)) {
                        is WorkflowSaveResult.Success ->
                            mapOf("ok" to true, "message" to "Workflow '${r.entity.name}' saved")
                        is WorkflowSaveResult.Blocked ->
                            mapOf("ok" to false, "error" to "Blocked: ${r.violations.joinToString("; ")}")
                    }
                }
                "runWorkflow" -> {
                    when (val r = workflowAgent.runWorkflowByName(args["name"].orEmpty())) {
                        is WorkflowRunResult.NotFound ->
                            mapOf("ok" to false, "error" to "Workflow '${args["name"]}' not found")
                        is WorkflowRunResult.Completed -> {
                            val failures = r.results.filterIsInstance<StepResult.Failure>()
                            mapOf(
                                "ok" to failures.isEmpty(),
                                "message" to "Workflow '${r.entity.name}': ${r.results.size - failures.size}/${r.results.size} steps succeeded",
                            )
                        }
                    }
                }
                "deleteWorkflow" -> mapOf(
                    "ok" to workflowAgent.deleteWorkflowByName(args["name"].orEmpty()),
                    "message" to "Workflow '${args["name"]}' deleted",
                )
                "setWorkflowSchedule" -> {
                    val entity = workflowAgent.findWorkflowByName(args["name"].orEmpty())
                        ?: return mapOf("ok" to false, "error" to "Workflow '${args["name"]}' not found")
                    val raw = args["time"].orEmpty().trim()
                    val cleared = raw.equals("none", true) || raw.equals("clear", true) || raw.isBlank()
                    val time = if (cleared) null else raw
                    if (workflowAgent.setSchedule(entity, time)) {
                        mapOf("ok" to true, "message" to if (time == null) "Schedule cleared" else "Runs daily at $time")
                    } else {
                        mapOf("ok" to false, "error" to "Invalid time '$raw' — use HH:mm or 'none'")
                    }
                }
                "startWorkflowRecording" -> mapOf(
                    "ok" to workflowAgent.startRecording(args["name"].orEmpty()),
                    "message" to "Recording workflow '${args["name"]}'",
                )
                "stopWorkflowRecording" -> {
                    val entity = workflowAgent.stopRecording(args["triggerPhrase"].orEmpty())
                    if (entity != null) mapOf("ok" to true, "message" to "Workflow '${entity.name}' saved")
                    else mapOf("ok" to false, "error" to "No workflow was being recorded")
                }
                else -> mapOf("ok" to false, "error" to "Unknown tool '$name'")
            }
        } catch (t: Throwable) {
            Timber.w(t, "Meta tool $name failed")
            mapOf("ok" to false, "error" to (t.message ?: t.toString()))
        }
    }
}
