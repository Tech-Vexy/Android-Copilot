package com.copilot.android.agent.workflow

import com.copilot.android.agent.device.ActionResult
import com.copilot.android.agent.device.ContactsCallsSmsTools
import com.copilot.android.agent.device.DeviceActionExecutor
import com.copilot.android.agent.device.MediaNotificationTools
import com.copilot.android.agent.device.SystemSettingsTools
import com.copilot.android.data.db.WorkflowDao
import com.copilot.android.data.db.WorkflowEntity
import com.copilot.android.data.db.WorkflowRunDao
import com.copilot.android.data.db.WorkflowRunEntity
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class WorkflowAgentTest {

    private lateinit var workflowDao: WorkflowDao
    private lateinit var systemSettingsTools: SystemSettingsTools
    private lateinit var mediaTools: MediaNotificationTools
    private lateinit var contactsTools: ContactsCallsSmsTools
    private lateinit var agent: WorkflowAgent

    @Before
    fun setUp() {
        workflowDao = mockk {
            coEvery { insert(any()) } returns Unit
            coEvery { getAllWorkflows() } returns flowOf(emptyList())
            coEvery { findByName(any()) } returns null
            coEvery { recordRun(any(), any()) } returns Unit
        }
        systemSettingsTools = mockk {
            every { launchApp(any()) } returns ActionResult.Success("launched")
            every { setVolume(any(), any()) } returns ActionResult.Success("volume set")
            every { pressHome() } returns ActionResult.Success("home")
        }
        mediaTools = mockk {
            every { readNotifications() } returns emptyList()
            every { play() } returns ActionResult.Success("playing")
        }
        contactsTools = mockk()
        agent = WorkflowAgent(
            workflowDao,
            DeviceActionExecutor(systemSettingsTools, contactsTools, mediaTools),
        )
    }

    @Test
    fun `startRecording returns true and recordStep captures steps`() {
        assertTrue(agent.startRecording("My Routine"))
        agent.recordStep("launchApp", mapOf("packageName" to "com.test"), "Open test app")
        agent.recordStep("setVolume", mapOf("level" to "80"), "Set volume to 80%")
    }

    @Test
    fun `startRecording returns false when already recording`() {
        agent.startRecording("First")
        assertFalse(agent.startRecording("Second"))
    }

    @Test
    fun `stopRecording saves workflow with recorded steps`() = runTest {
        agent.startRecording("Morning Routine")
        agent.recordStep("launchApp", mapOf("packageName" to "com.test"), "Open app")
        agent.recordStep("setVolume", mapOf("level" to "60"), "Set volume")

        val entity = agent.stopRecording("morning routine")
        assertNotNull(entity)
        assertEquals("Morning Routine", entity!!.name)
        assertEquals("morning routine", entity.triggerPhrase)
        assertFalse(entity.isLlmPlanned)

        // Verify persisted steps are parseable
        val steps = Json.decodeFromString(
            ListSerializer(WorkflowAgent.WorkflowStep.serializer()),
            entity.stepsJson
        )
        assertEquals(2, steps.size)
        assertEquals("launchApp", steps[0].toolName)
        assertEquals("setVolume", steps[1].toolName)

        coVerify { workflowDao.insert(any()) }
    }

    @Test
    fun `stopRecording returns null when nothing was recorded`() = runTest {
        agent.startRecording("Empty")
        val entity = agent.stopRecording("empty")
        assertNull(entity)
    }

    @Test
    fun `executeWorkflow runs all steps and returns success results`() = runTest {
        val steps = listOf(
            WorkflowAgent.WorkflowStep("launchApp", mapOf("packageName" to "com.test"), "Open app"),
            WorkflowAgent.WorkflowStep("mediaPlay", emptyMap(), "Play music"),
        )
        val entity = WorkflowEntity(
            id = "test-id",
            name = "Test Workflow",
            triggerPhrase = "test",
            stepsJson = Json.encodeToString(
                ListSerializer(WorkflowAgent.WorkflowStep.serializer()), steps
            ),
        )

        val results = agent.executeWorkflow(entity)
        assertEquals(2, results.size)
        assertTrue(results.all { it is StepResult.Success })
        coVerify { workflowDao.recordRun("test-id", any()) }
    }

    @Test
    fun `executeWorkflow records a workflow_runs row with trigger source`() = runTest {
        val runDao = mockk<WorkflowRunDao> {
            coEvery { insert(any()) } returns Unit
        }
        val agentWithRuns = WorkflowAgent(
            workflowDao,
            DeviceActionExecutor(systemSettingsTools, contactsTools, mediaTools),
            workflowRunDao = runDao,
        )
        val steps = listOf(
            WorkflowAgent.WorkflowStep("mediaPlay", emptyMap(), "Play music"),
        )
        val entity = WorkflowEntity(
            id = "run-id",
            name = "Tracked",
            triggerPhrase = "tracked",
            stepsJson = Json.encodeToString(
                ListSerializer(WorkflowAgent.WorkflowStep.serializer()), steps
            ),
        )

        agentWithRuns.executeWorkflow(entity, WorkflowAgent.TRIGGER_SCHEDULED)

        coVerify {
            runDao.insert(match<WorkflowRunEntity> {
                it.workflowId == "run-id" &&
                    it.triggerSource == "scheduled" &&
                    it.status == "success" &&
                    it.stepsTotal == 1 &&
                    it.stepsSucceeded == 1
            })
        }
    }

    @Test
    fun `executeWorkflow returns single Failure on corrupted stepsJson`() = runTest {
        val entity = WorkflowEntity(
            id = "bad",
            name = "Bad",
            triggerPhrase = "bad",
            stepsJson = "not valid json!!",
        )
        val results = agent.executeWorkflow(entity)
        assertEquals(1, results.size)
        assertTrue(results[0] is StepResult.Failure)
    }

    @Test
    fun `parsePlanJson correctly deserialises a valid plan`() {
        val planJson = """
        {
          "name": "Evening Wind-Down",
          "triggerPhrase": "wind down",
          "steps": [
            {"toolName": "setVolume", "args": {"level": "30"}, "description": "Lower volume"},
            {"toolName": "setDoNotDisturb", "args": {"enabled": "true"}, "description": "Enable DND"}
          ]
        }
        """.trimIndent()
        val plan = agent.parsePlanJson(planJson)
        assertNotNull(plan)
        assertEquals("Evening Wind-Down", plan!!.name)
        assertEquals(2, plan.steps.size)
    }

    @Test
    fun `validateWorkflowSteps returns empty list for safe steps and violations for blocked steps`() {
        val safeSteps = """[{"toolName":"setVolume","args":{"level":"30"},"description":"Lower volume"}]"""
        assertTrue(agent.validateWorkflowSteps("Calm", "calm", safeSteps).isEmpty())

        val badSteps = """[{"toolName":"launchApp","args":{"packageName":"com.x8bit.bitwarden"},"description":"Vault"}]"""
        val violations = agent.validateWorkflowSteps("Bad", "bad", badSteps)
        assertFalse(violations.isEmpty())
        assertTrue(violations.any { it.contains("protected package") })

        val malformed = agent.validateWorkflowSteps("Bad", "bad", "not json")
        assertFalse(malformed.isEmpty())
    }
}
