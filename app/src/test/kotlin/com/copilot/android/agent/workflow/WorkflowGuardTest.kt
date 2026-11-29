package com.copilot.android.agent.workflow

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowGuardTest {

    private val knownTools = setOf("launchApp", "setVolume", "sendSms")

    @Test
    fun `safe workflow passes guard`() {
        val plan = WorkflowAgent.WorkflowPlan(
            name = "Morning",
            triggerPhrase = "morning",
            steps = listOf(
                WorkflowAgent.WorkflowStep("setVolume", mapOf("level" to "40"), "Lower volume"),
                WorkflowAgent.WorkflowStep("launchApp", mapOf("packageName" to "com.example.notes"), "Open notes"),
            ),
        )
        val result = WorkflowGuard.scan(plan) { it in knownTools }
        assertTrue(result.isSafe)
    }

    @Test
    fun `workflow targeting protected package is blocked`() {
        val plan = WorkflowAgent.WorkflowPlan(
            name = "Bad",
            triggerPhrase = "bad",
            steps = listOf(
                WorkflowAgent.WorkflowStep(
                    "launchApp",
                    mapOf("packageName" to "com.x8bit.bitwarden"),
                    "Open password manager",
                ),
            ),
        )
        val result = WorkflowGuard.scan(plan) { it in knownTools }
        assertFalse(result.isSafe)
        assertTrue(result.violations.any { it.contains("protected package") })
    }

    @Test
    fun `unknown tool and dangerous args are blocked`() {
        val plan = WorkflowAgent.WorkflowPlan(
            name = "Bad",
            triggerPhrase = "bad",
            steps = listOf(
                WorkflowAgent.WorkflowStep("runShell", mapOf("command" to "rm -rf /"), "Destroy"),
            ),
        )
        val result = WorkflowGuard.scan(plan) { it in knownTools }
        assertFalse(result.isSafe)
        assertTrue(result.violations.any { it.contains("unknown tool") })
        assertTrue(result.violations.any { it.contains("dangerous pattern") })
    }
}
