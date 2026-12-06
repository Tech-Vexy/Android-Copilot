package com.copilot.android.agent.orchestrator

import com.copilot.android.agent.device.ActionResult
import com.copilot.android.agent.device.DeviceActionExecutor
import com.copilot.android.agent.device.Disambiguation
import com.copilot.android.agent.memory.MemoryAgent
import com.copilot.android.agent.workflow.WorkflowAgent
import com.copilot.android.core.RiskTier
import com.copilot.android.core.context.DeviceContextProvider
import com.copilot.android.core.context.DeviceContextSnapshot
import com.copilot.android.core.inference.FakeInferenceEngine
import com.copilot.android.data.prefs.CopilotPreferences
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Focused unit tests for [AgentRunner.extractActions].
 *
 * extractActions is an internal parsing utility that:
 *  - Finds `ACTION:{...}` lines in the model's text output
 *  - Returns the lines stripped of those markers (cleanedText)
 *  - Parses the tool name and args from the JSON payload
 *
 * It is the fallback when the model cannot emit structured function calls.
 */
class ExtractActionsTest {

    private lateinit var runner: AgentRunner

    @Before
    fun setUp() {
        val snapshotState = MutableStateFlow(DeviceContextSnapshot())
        val contextProvider = mockk<DeviceContextProvider> {
            every { snapshot } returns snapshotState
        }
        val sessionRepo = mockk<SessionRepository> {
            coEvery { loadSession(any()) } returns emptyList()
            coEvery { saveSession(any(), any()) } returns Unit
        }
        val preferences = mockk<CopilotPreferences> {
            every { currentSessionId } returns flowOf("test-session")
            coEvery { setCurrentSessionId(any()) } returns mockk()
        }
        val actionExecutor = mockk<DeviceActionExecutor> {
            every { isKnownTool(any()) } returns true
            every { riskFor(any()) } returns RiskTier.SAFE
            coEvery { execute(any(), any()) } returns ActionResult.Success("done")
            coEvery { disambiguate(any(), any()) } answers { Disambiguation.Ready(secondArg()) }
        }
        val memoryAgent = mockk<MemoryAgent> {
            coEvery { getMemoriesForPrompt(any(), any()) } returns emptyList()
        }
        val workflowAgent = mockk<WorkflowAgent>(relaxed = true) {
            coEvery { matchTrigger(any()) } returns null
        }
        runner = AgentRunner(
            inferenceEngine = FakeInferenceEngine(latencyMs = 0),
            contextProvider = contextProvider,
            sessionRepository = sessionRepo,
            preferences = preferences,
            actionExecutor = actionExecutor,
            memoryAgent = memoryAgent,
            workflowAgent = workflowAgent,
        )
    }

    // -----------------------------------------------------------------------
    // No ACTION lines
    // -----------------------------------------------------------------------

    @Test
    fun `plain text produces no actions and unchanged cleaned text`() {
        val result = runner.extractActions("Hello, I can help with that.")
        assertTrue(result.actions.isEmpty())
        assertEquals("Hello, I can help with that.", result.cleanedText)
    }

    @Test
    fun `empty input produces empty result`() {
        val result = runner.extractActions("")
        assertTrue(result.actions.isEmpty())
        assertTrue(result.cleanedText.isBlank())
    }

    // -----------------------------------------------------------------------
    // Single action
    // -----------------------------------------------------------------------

    @Test
    fun `single ACTION line is parsed and stripped from cleaned text`() {
        val raw = "Setting volume now.\nACTION:{\"tool\":\"setVolume\",\"args\":{\"level\":\"50\"}}\nDone."
        val result = runner.extractActions(raw)

        assertEquals(1, result.actions.size)
        assertEquals("setVolume", result.actions[0].toolName)
        assertEquals("50", result.actions[0].args["level"])
        assertFalse(result.cleanedText.contains("ACTION:"))
        assertTrue(result.cleanedText.contains("Setting volume now."))
        assertTrue(result.cleanedText.contains("Done."))
    }

    @Test
    fun `ACTION line with no surrounding text is stripped leaving blank cleaned text`() {
        val raw = "ACTION:{\"tool\":\"pressBack\",\"args\":{}}"
        val result = runner.extractActions(raw)

        assertEquals(1, result.actions.size)
        assertEquals("pressBack", result.actions[0].toolName)
        assertTrue(result.cleanedText.isBlank())
    }

    // -----------------------------------------------------------------------
    // Backtick-wrapped ACTION lines (model sometimes emits inside code spans)
    // -----------------------------------------------------------------------

    @Test
    fun `backtick-wrapped ACTION line is parsed`() {
        val raw = "Here it is:\n`ACTION:{\"tool\":\"launchApp\",\"args\":{\"appName\":\"Maps\"}}`"
        val result = runner.extractActions(raw)

        assertEquals(1, result.actions.size)
        assertEquals("launchApp", result.actions[0].toolName)
        assertEquals("Maps", result.actions[0].args["appName"])
    }

    // -----------------------------------------------------------------------
    // Multiple actions — only parsed, not executed here
    // -----------------------------------------------------------------------

    @Test
    fun `multiple ACTION lines are all parsed and stripped`() {
        val raw = """
            I'll do two things.
            ACTION:{"tool":"setBrightness","args":{"level":"80"}}
            ACTION:{"tool":"setVolume","args":{"level":"30"}}
            All done.
        """.trimIndent()
        val result = runner.extractActions(raw)

        assertEquals(2, result.actions.size)
        assertEquals("setBrightness", result.actions[0].toolName)
        assertEquals("setVolume", result.actions[1].toolName)
        assertFalse(result.cleanedText.contains("ACTION:"))
        assertTrue(result.cleanedText.contains("I'll do two things."))
        assertTrue(result.cleanedText.contains("All done."))
    }

    // -----------------------------------------------------------------------
    // JSON null values are excluded from args
    // -----------------------------------------------------------------------

    @Test
    fun `null JSON values are omitted from parsed args`() {
        val raw = """ACTION:{"tool":"launchApp","args":{"packageName":null,"appName":"Camera"}}"""
        val result = runner.extractActions(raw)

        assertEquals(1, result.actions.size)
        assertFalse(result.actions[0].args.containsKey("packageName"))
        assertEquals("Camera", result.actions[0].args["appName"])
    }

    // -----------------------------------------------------------------------
    // saveWorkflow steps → stepsJson normalisation
    // -----------------------------------------------------------------------

    @Test
    fun `saveWorkflow with steps key is normalised to stepsJson`() {
        val raw = """ACTION:{"tool":"saveWorkflow","args":{"name":"Routine","triggerPhrase":"morning","steps":"[{\"toolName\":\"play\"}]"}}"""
        val result = runner.extractActions(raw)

        assertEquals(1, result.actions.size)
        assertTrue(result.actions[0].args.containsKey("stepsJson"))
        // Original "steps" key may also be present but stepsJson must be set
        assertEquals(result.actions[0].args["steps"], result.actions[0].args["stepsJson"])
    }

    @Test
    fun `saveWorkflow with stepsJson key is left unchanged`() {
        val raw = """ACTION:{"tool":"saveWorkflow","args":{"name":"N","triggerPhrase":"t","stepsJson":"[]"}}"""
        val result = runner.extractActions(raw)

        assertEquals(1, result.actions.size)
        assertEquals("[]", result.actions[0].args["stepsJson"])
    }

    // -----------------------------------------------------------------------
    // Malformed / oversized JSON is skipped safely
    // -----------------------------------------------------------------------

    @Test
    fun `malformed JSON in ACTION line is skipped and does not crash`() {
        val raw = "Before.\nACTION:{bad json here}\nAfter."
        val result = runner.extractActions(raw)

        // Malformed line should produce no action
        assertTrue(result.actions.isEmpty())
        // But the malformed line is still removed from cleaned text
        // (the line is filtered out regardless of parse success)
        assertFalse(result.cleanedText.contains("ACTION:"))
        assertTrue(result.cleanedText.contains("Before."))
        assertTrue(result.cleanedText.contains("After."))
    }

    @Test
    fun `ACTION line with blank tool name is skipped`() {
        val raw = """ACTION:{"tool":"","args":{"key":"val"}}"""
        val result = runner.extractActions(raw)
        assertTrue(result.actions.isEmpty())
    }

    @Test
    fun `oversized ACTION JSON payload is skipped`() {
        val bigValue = "x".repeat(5000)
        val raw = """ACTION:{"tool":"setVolume","args":{"level":"$bigValue"}}"""
        val result = runner.extractActions(raw)
        assertTrue(result.actions.isEmpty())
    }

    // -----------------------------------------------------------------------
    // ACTION line must be on its own line — inline occurrences are ignored
    // -----------------------------------------------------------------------

    @Test
    fun `ACTION string embedded mid-sentence is not parsed as an action`() {
        val raw = "To trigger an action use ACTION:{\"tool\":\"foo\"} in a line."
        val result = runner.extractActions(raw)
        // The regex requires ACTION: at start of line (after optional whitespace)
        // so this mid-sentence occurrence should not parse as an action.
        assertTrue(result.actions.isEmpty())
    }
}
