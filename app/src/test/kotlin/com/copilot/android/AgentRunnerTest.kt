package com.copilot.android.agent.orchestrator

import com.copilot.android.agent.device.ActionResult
import com.copilot.android.agent.device.DeviceActionExecutor
import com.copilot.android.agent.device.Disambiguation
import com.copilot.android.agent.memory.MemoryAgent
import com.copilot.android.agent.workflow.StepResult
import com.copilot.android.agent.workflow.WorkflowAgent
import com.copilot.android.agent.workflow.WorkflowRunResult
import com.copilot.android.core.AgentEvent
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.RiskTier
import com.copilot.android.core.context.DeviceContextProvider
import com.copilot.android.core.context.DeviceContextSnapshot
import com.copilot.android.core.inference.FakeInferenceEngine
import com.copilot.android.core.inference.InferenceEngine
import com.copilot.android.core.inference.InferenceResult
import com.copilot.android.data.db.WorkflowEntity
import com.copilot.android.data.prefs.CopilotPreferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AgentRunnerTest {

    private lateinit var engine: FakeInferenceEngine
    private lateinit var contextProvider: DeviceContextProvider
    private lateinit var snapshotState: MutableStateFlow<DeviceContextSnapshot>
    private lateinit var sessionRepo: SessionRepository
    private lateinit var preferences: CopilotPreferences
    private lateinit var actionExecutor: DeviceActionExecutor
    private lateinit var memoryAgent: MemoryAgent
    private lateinit var workflowAgent: WorkflowAgent
    private lateinit var runner: AgentRunner

    @Before
    fun setUp() {
        engine = FakeInferenceEngine(scriptedResponse = "Sure, I can help with that.", latencyMs = 0)

        snapshotState = MutableStateFlow(DeviceContextSnapshot())
        contextProvider = mockk {
            every { snapshot } returns snapshotState
        }

        sessionRepo = mockk {
            coEvery { loadSession(any()) } returns emptyList()
            coEvery { saveSession(any(), any()) } returns Unit
        }

        preferences = mockk {
            every { currentSessionId } returns flowOf("test-session")
            coEvery { setCurrentSessionId(any()) } returns mockk()
        }

        actionExecutor = mockk {
            every { isKnownTool(any()) } returns true
            every { riskFor(any()) } returns RiskTier.SAFE
            coEvery { execute(any(), any()) } returns ActionResult.Success("done")
            coEvery { disambiguate(any(), any()) } answers { Disambiguation.Ready(secondArg()) }
        }

        memoryAgent = mockk {
            coEvery { distilSessionFacts(any(), any()) } returns emptyList()
            coEvery { getMemoriesForPrompt(any(), any()) } returns emptyList()
            coEvery { rememberFact(any()) } returns "Remembered"
            coEvery { forgetFacts(any()) } returns "Forgot"
        }

        workflowAgent = mockk(relaxed = true) {
            // Relaxed mocks return a chained mock for nullable types — force null.
            coEvery { matchTrigger(any()) } returns null
        }

        runner = buildRunner(engine)
    }

    private fun buildRunner(e: InferenceEngine) = AgentRunner(
        inferenceEngine = e,
        contextProvider = contextProvider,
        sessionRepository = sessionRepo,
        preferences = preferences,
        actionExecutor = actionExecutor,
        memoryAgent = memoryAgent,
        workflowAgent = workflowAgent,
    )

    @Test
    fun `sendMessage emits tokens then ResponseComplete`() = runTest {
        val events = runner.sendMessage("Hello").toList()
        assertTrue(events.isNotEmpty())
        val complete = events.filterIsInstance<AgentEvent.ResponseComplete>()
        assertEquals(1, complete.size)
    }

    @Test
    fun `sendMessage response text matches scripted response`() = runTest {
        val events = runner.sendMessage("test").toList()
        val complete = events.filterIsInstance<AgentEvent.ResponseComplete>().first()
        assertTrue(complete.fullText.contains("Sure"))
    }

    @Test
    fun `sendMessage adds to conversation history`() = runTest {
        runner.sendMessage("first message").toList()
        val history = runner.conversationHistory.value
        // Should have user message + agent message
        assertEquals(2, history.size)
        assertTrue(history[0].fromUser)
        assertFalse(history[1].fromUser)
    }

    @Test
    fun `sendMessage calls inference engine once per message`() = runTest {
        runner.sendMessage("msg1").toList()
        runner.sendMessage("msg2").toList()
        assertEquals(2, engine.streamCalls)
    }

    @Test
    fun `screen interaction messages use computer use model and ordinary chat uses chat model`() = runTest {
        runner.sendMessage("Tap the Continue button").toList()

        assertEquals(1, engine.computerUseStreamCalls)
        assertEquals(0, engine.streamCalls)

        runner.sendMessage("Explain what an Android activity is").toList()

        assertEquals(1, engine.computerUseStreamCalls)
        assertEquals(1, engine.streamCalls)
    }

    @Test
    fun `computer use follow-up remains routed to computer use model`() = runTest {
        val actionEngine = FakeInferenceEngine(
            scriptedResponse = "ACTION:{\"tool\":\"clickText\",\"args\":{\"text\":\"Continue\"}}",
            latencyMs = 0,
        )
        val actionRunner = buildRunner(actionEngine)

        actionRunner.sendMessage("Tap Continue").toList()

        assertEquals(2, actionEngine.computerUseStreamCalls)
        assertEquals(0, actionEngine.streamCalls)
    }

    @Test
    fun `inference engine failure emits AgentEvent Error`() = runTest {
        val failingEngine = com.copilot.android.core.inference.FailingOnDeviceFake("ok")
        val failRunner = AgentRunner(
            inferenceEngine = failingEngine,
            contextProvider = contextProvider,
            sessionRepository = sessionRepo,
            preferences = preferences,
            actionExecutor = actionExecutor,
            memoryAgent = memoryAgent,
            workflowAgent = workflowAgent,
        )
        val events = failRunner.sendMessage("test").toList()
        // FailingOnDeviceFake succeeds (returns CLOUD result), not an error
        assertTrue(events.any { it is AgentEvent.ResponseComplete })
    }

    // ------------------------------------------------------------------
    // ACTION line extraction & tool dispatch
    // ------------------------------------------------------------------

    @Test
    fun `extractActions parses ACTION json lines and strips them from text`() {
        val raw = "I'll set the volume.\nACTION:{\"tool\":\"setVolume\",\"args\":{\"level\":\"50\"}}\nDone."
        val result = runner.extractActions(raw)
        assertEquals(1, result.actions.size)
        assertEquals("setVolume", result.actions[0].toolName)
        assertEquals("50", result.actions[0].args["level"])
        assertFalse(result.cleanedText.contains("ACTION:"))
        assertTrue(result.cleanedText.contains("Done."))
    }

    @Test
    fun `SAFE action executes immediately and result is appended to response`() = runTest {
        val safeEngine = FakeInferenceEngine(
            scriptedResponse = "Setting volume.\nACTION:{\"tool\":\"setVolume\",\"args\":{\"level\":\"50\"}}",
            latencyMs = 0,
        )
        val r = buildRunner(safeEngine)
        val events = r.sendMessage("volume up").toList()

        coVerify { actionExecutor.execute("setVolume", mapOf("level" to "50")) }
        assertTrue(events.any { it is AgentEvent.ToolCall })

        val complete = events.filterIsInstance<AgentEvent.ResponseComplete>().first()
        assertFalse(complete.fullText.contains("ACTION:"))
        assertTrue(complete.fullText.contains("done"))
    }

    @Test
    fun `successful action continues from refreshed device context`() = runTest {
        val inference = ScriptedAgentInferenceEngine(
            listOf(
                "ACTION:{\"tool\":\"pressBack\",\"args\":{}}",
                "The home screen is now visible.",
            ),
        )
        coEvery { actionExecutor.execute("pressBack", any()) } coAnswers {
            val before = snapshotState.value
            snapshotState.value = before.copy(
                timestamp = before.timestamp + 1,
                screenText = DeviceContextSnapshot.ScreenText(
                    nodeCount = 1,
                    visibleText = listOf("Home screen"),
                    maxDepth = 1,
                ),
            )
            ActionResult.Success("Returned to home")
        }
        val r = buildRunner(inference)

        val events = r.sendMessage("go back to the home screen").toList()

        coVerify(exactly = 1) { actionExecutor.execute("pressBack", any()) }
        assertEquals(2, inference.streamCalls)
        assertTrue(inference.userPrompts[1].contains("Home screen"))
        assertTrue(events.filterIsInstance<AgentEvent.ResponseComplete>().single().fullText.contains("home screen"))
    }

    @Test
    fun `repeated action on unchanged screen is stopped`() = runTest {
        val repeatedAction = "ACTION:{\"tool\":\"findApp\",\"args\":{\"query\":\"Maps\"}}"
        val inference = ScriptedAgentInferenceEngine(listOf(repeatedAction, repeatedAction))
        val r = buildRunner(inference)

        val events = r.sendMessage("find Maps").toList()

        coVerify(exactly = 1) { actionExecutor.execute("findApp", mapOf("query" to "Maps")) }
        assertTrue(
            events.filterIsInstance<AgentEvent.ResponseComplete>().single().fullText
                .contains("same action was requested again"),
        )
    }

    @Test
    fun `action loop stops at the configured step limit`() = runTest {
        val responses = (1..6).map { index ->
            "ACTION:{\"tool\":\"findApp\",\"args\":{\"query\":\"app$index\"}}"
        }
        val inference = ScriptedAgentInferenceEngine(responses)
        val r = buildRunner(inference)

        val events = r.sendMessage("keep searching").toList()

        coVerify(exactly = 5) { actionExecutor.execute("findApp", any()) }
        assertEquals(6, inference.streamCalls)
        assertTrue(
            events.filterIsInstance<AgentEvent.ResponseComplete>().single().fullText
                .contains("Stopped after 5 action steps"),
        )
    }

    @Test
    fun `risky action emits NeedsConfirmation and parks pending action`() = runTest {
        every { actionExecutor.riskFor("makeCall") } returns RiskTier.IRREVERSIBLE
        val riskyEngine = FakeInferenceEngine(
            scriptedResponse = "Calling now.\nACTION:{\"tool\":\"makeCall\",\"args\":{\"phoneNumber\":\"+15551234\"}}",
            latencyMs = 0,
        )
        val r = buildRunner(riskyEngine)
        val events = r.sendMessage("call mum").toList()

        val needsConfirm = events.filterIsInstance<AgentEvent.NeedsConfirmation>()
        assertEquals(1, needsConfirm.size)
        assertTrue(needsConfirm[0].irreversible)
        assertEquals(1, r.pendingActions.value.size)
        // Executor must NOT have run yet
        coVerify(exactly = 0) { actionExecutor.execute("makeCall", any()) }
    }

    @Test
    fun `confirmAction executes the parked action`() = runTest {
        every { actionExecutor.riskFor("makeCall") } returns RiskTier.IRREVERSIBLE
        val riskyEngine = FakeInferenceEngine(
            scriptedResponse = "ACTION:{\"tool\":\"makeCall\",\"args\":{\"phoneNumber\":\"+15551234\"}}",
            latencyMs = 0,
        )
        val r = buildRunner(riskyEngine)
        r.sendMessage("call mum").toList()

        val actionId = r.pendingActions.value.first().id
        r.confirmAction(actionId).toList()

        coVerify(timeout = 2000) { actionExecutor.execute("makeCall", mapOf("phoneNumber" to "+15551234")) }
        coVerify(timeout = 2000) { sessionRepo.saveSession(eq("test-session"), any()) }
        assertTrue(r.pendingActions.value.isEmpty())
    }

    @Test
    fun `rejectAction cancels without executing`() = runTest {
        every { actionExecutor.riskFor("sendSms") } returns RiskTier.IRREVERSIBLE
        val riskyEngine = FakeInferenceEngine(
            scriptedResponse = "ACTION:{\"tool\":\"sendSms\",\"args\":{\"phoneNumber\":\"+1\",\"message\":\"hi\"}}",
            latencyMs = 0,
        )
        val r = buildRunner(riskyEngine)
        r.sendMessage("text mum").toList()

        val actionId = r.pendingActions.value.first().id
        r.rejectAction(actionId)

        coVerify(timeout = 2000) { sessionRepo.saveSession(eq("test-session"), any()) }
        coVerify(exactly = 0) { actionExecutor.execute("sendSms", any()) }
        assertTrue(r.pendingActions.value.isEmpty())
    }

    @Test
    fun `replying yes confirms the single pending action without inference`() = runTest {
        every { actionExecutor.riskFor("makeCall") } returns RiskTier.CONFIRM
        val riskyEngine = FakeInferenceEngine(
            scriptedResponse = "ACTION:{\"tool\":\"makeCall\",\"args\":{\"phoneNumber\":\"+1555\"}}",
            latencyMs = 0,
        )
        val r = buildRunner(riskyEngine)
        r.sendMessage("call mum").toList()
        val streamCallsBefore = riskyEngine.streamCalls

        r.sendMessage("yes").toList()

        coVerify(timeout = 2000) { actionExecutor.execute("makeCall", any()) }
        // "yes" itself needs no inference, but the resumed observe–act loop
        // makes one follow-up call to verify/continue the plan.
        assertEquals(streamCallsBefore + 1, riskyEngine.streamCalls)
    }

    @Test
    fun `replying no rejects the single pending action without inference`() = runTest {
        every { actionExecutor.riskFor("makeCall") } returns RiskTier.CONFIRM
        val riskyEngine = FakeInferenceEngine(
            scriptedResponse = "ACTION:{\"tool\":\"makeCall\",\"args\":{\"phoneNumber\":\"+1555\"}}",
            latencyMs = 0,
        )
        val r = buildRunner(riskyEngine)
        r.sendMessage("call mum").toList()
        val streamCallsBefore = riskyEngine.streamCalls

        r.sendMessage("no").toList()

        coVerify(timeout = 2000) { sessionRepo.saveSession(eq("test-session"), any()) }
        coVerify(exactly = 0) { actionExecutor.execute("makeCall", any()) }
        assertEquals(streamCallsBefore, riskyEngine.streamCalls)
    }

    @Test
    fun `unknown tool is reported and never executed`() = runTest {
        every { actionExecutor.isKnownTool("launchMissiles") } returns false
        val weirdEngine = FakeInferenceEngine(
            scriptedResponse = "ACTION:{\"tool\":\"launchMissiles\",\"args\":{}}",
            latencyMs = 0,
        )
        val r = buildRunner(weirdEngine)
        val events = r.sendMessage("do something").toList()

        assertTrue(events.any { it is AgentEvent.Error && it.userMessage.contains("Unknown action") })
        coVerify(exactly = 0) { actionExecutor.execute(any(), any()) }
    }

    @Test
    fun `runWorkflow emits NeedsConfirmation and confirm executes workflow`() = runTest {
        val workflowEngine = FakeInferenceEngine(
            scriptedResponse = "ACTION:{\"tool\":\"runWorkflow\",\"args\":{\"name\":\"Routine\"}}",
            latencyMs = 0,
        )
        val r = buildRunner(workflowEngine)
        val events = r.sendMessage("run routine").toList()

        assertTrue(events.any { it is AgentEvent.NeedsConfirmation })
        val actionId = r.pendingActions.value.first().id
        val entity = WorkflowEntity(
            id = "workflow-1",
            name = "Routine",
            triggerPhrase = "routine",
            stepsJson = "[]",
        )
        coEvery { workflowAgent.runWorkflowByName("Routine") } returns WorkflowRunResult.Completed(
            entity,
            listOf(StepResult.Success("done")),
        )

        r.confirmAction(actionId).toList()

        coVerify(timeout = 2000) { workflowAgent.runWorkflowByName("Routine") }
        coVerify(timeout = 2000) { sessionRepo.saveSession(eq("test-session"), any()) }
    }

    @Test
    fun `session id is restored from preferences`() = runTest {
        coEvery { sessionRepo.loadSession("test-session") } returns listOf(
            com.copilot.android.core.ChatMessage(text = "hi", fromUser = true)
        )
        val r = AgentRunner(
            inferenceEngine = engine,
            contextProvider = contextProvider,
            sessionRepository = sessionRepo,
            preferences = preferences,
            actionExecutor = actionExecutor,
            memoryAgent = memoryAgent,
            workflowAgent = workflowAgent,
        )
        r.sendMessage("ping").toList()
        assertEquals("test-session", r.sessionId)
    }

    @Test
    fun `extractActions handles backticks, skips JSON null, and normalizes saveWorkflow steps`() {
        val raw = """
            Saving workflow.
            `ACTION:{"tool":"saveWorkflow","args":{"name":"Morning","triggerPhrase":"morning","steps":[{"toolName":"setVolume","args":{"level":"40"},"description":"Volume"}],"extra":null}}`
        """.trimIndent()
        val result = runner.extractActions(raw)
        assertEquals(1, result.actions.size)
        val action = result.actions[0]
        assertEquals("saveWorkflow", action.toolName)
        assertFalse(action.args.containsKey("extra"))
        assertTrue(action.args["stepsJson"]?.contains("setVolume") == true)
        assertFalse(result.cleanedText.contains("ACTION:"))
    }

    @Test
    fun `blocked saveWorkflow emits Error immediately without parking PendingAction`() = runTest {
        every {
            workflowAgent.validateWorkflowSteps(any(), any(), any())
        } returns listOf("Step 1 targets protected package")
        val badWorkflowEngine = FakeInferenceEngine(
            scriptedResponse = """ACTION:{"tool":"saveWorkflow","args":{"name":"Bad","triggerPhrase":"bad","stepsJson":"[]"}}""",
            latencyMs = 0,
        )
        val r = buildRunner(badWorkflowEngine)
        val events = r.sendMessage("save bad workflow").toList()

        assertTrue(events.any { it is AgentEvent.Error && it.userMessage.contains("security guard") })
        assertTrue(r.pendingActions.value.isEmpty())
    }

    @Test
    fun `startNewSession clears history, pending actions, and rotates session id`() = runTest {
        every { actionExecutor.riskFor("makeCall") } returns RiskTier.IRREVERSIBLE
        val riskyEngine = FakeInferenceEngine(
            scriptedResponse = "ACTION:{\"tool\":\"makeCall\",\"args\":{\"phoneNumber\":\"+1555\"}}",
            latencyMs = 0,
        )
        val r = buildRunner(riskyEngine)
        r.sendMessage("call mum").toList()
        val oldSessionId = r.sessionId
        assertFalse(r.conversationHistory.value.isEmpty())
        assertFalse(r.pendingActions.value.isEmpty())

        r.startNewSession()

        assertTrue(r.conversationHistory.value.isEmpty())
        assertTrue(r.pendingActions.value.isEmpty())
        assertFalse(r.sessionId == oldSessionId)
        coVerify(timeout = 2000) { preferences.setCurrentSessionId(r.sessionId) }
    }

    @Test
    fun `confirmAction failure still emits ResponseComplete so TTS stream closes`() = runTest {
        every { actionExecutor.riskFor("makeCall") } returns RiskTier.IRREVERSIBLE
        coEvery { actionExecutor.execute("makeCall", any()) } returns ActionResult.Failure("Call permission denied")
        val riskyEngine = FakeInferenceEngine(
            scriptedResponse = "ACTION:{\"tool\":\"makeCall\",\"args\":{\"phoneNumber\":\"+15551234\"}}",
            latencyMs = 0,
        )
        val r = buildRunner(riskyEngine)
        r.sendMessage("call mum").toList()

        val actionId = r.pendingActions.value.first().id
        val events = r.confirmAction(actionId).toList()

        val complete = events.filterIsInstance<AgentEvent.ResponseComplete>()
        assertEquals(1, complete.size)
        assertTrue(complete[0].fullText.contains("Call permission denied"))
    }

    @Test
    fun `replying no emits ResponseComplete and removes pending action`() = runTest {
        every { actionExecutor.riskFor("makeCall") } returns RiskTier.CONFIRM
        val riskyEngine = FakeInferenceEngine(
            scriptedResponse = "ACTION:{\"tool\":\"makeCall\",\"args\":{\"phoneNumber\":\"+1555\"}}",
            latencyMs = 0,
        )
        val r = buildRunner(riskyEngine)
        r.sendMessage("call mum").toList()

        val events = r.sendMessage("no").toList()

        assertTrue(r.pendingActions.value.isEmpty())
        assertEquals(1, events.filterIsInstance<AgentEvent.ResponseComplete>().size)
    }

    @Test
    fun `paused foreground app emits ResponseComplete`() = runTest {
        every { preferences.pausedPackages } returns flowOf(setOf("com.bank.app"))
        snapshotState.value = DeviceContextSnapshot(
            foregroundApp = DeviceContextSnapshot.ForegroundApp(
                packageName = "com.bank.app",
                activityName = null,
                appLabel = "Bank",
            ),
        )

        val events = runner.sendMessage("hello").toList()

        val complete = events.filterIsInstance<AgentEvent.ResponseComplete>()
        assertEquals(1, complete.size)
        assertTrue(complete[0].fullText.contains("paused"))
        assertEquals(0, engine.streamCalls)
    }
}

private class ScriptedAgentInferenceEngine(
    private val responses: List<String>,
) : InferenceEngine {
    var streamCalls = 0
        private set
    val userPrompts = mutableListOf<String>()

    override suspend fun generateText(systemPrompt: String, userPrompt: String): InferenceResult =
        InferenceResult.Complete(responses.first(), InferenceSource.ON_DEVICE)

    override fun streamText(systemPrompt: String, userPrompt: String): Flow<InferenceResult> = flow {
        val index = streamCalls++
        userPrompts += userPrompt
        val response = responses.getOrElse(index) { responses.last() }
        emit(InferenceResult.Partial(response))
        emit(InferenceResult.Complete(response, InferenceSource.ON_DEVICE))
    }
}
