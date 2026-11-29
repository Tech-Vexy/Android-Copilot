package com.copilot.android.agent.workflow

import com.copilot.android.core.security.SensitiveAppGuard

/**
 * Static security scanner for saved workflows.
 *
 * Ported from PC Assistant's `WorkflowGuard`: rejects workflows that target
 * protected apps, exceed sane limits, or carry dangerous command/secret patterns
 * in step arguments.
 */
object WorkflowGuard {

    private const val MAX_WORKFLOW_STEPS = 50

    private val dangerousPatterns = listOf(
        Regex("""\brm\s+-rf\s+[/~]""", RegexOption.IGNORE_CASE),
        Regex("""\bmkfs(\.[a-z0-9]+)?\b""", RegexOption.IGNORE_CASE),
        Regex("""\bdd\s+if=.*of=/dev/""", RegexOption.IGNORE_CASE),
        Regex(""":\(\)\s*\{\s*:\s*\|\s*:\s*&\s*\}\s*;\s*:""", RegexOption.IGNORE_CASE),
        Regex("""\b(curl|wget)\s+.*\|\s*(sh|bash|zsh)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(sudo\s+)?chmod\s+-R\s+777\s+/""", RegexOption.IGNORE_CASE),
        Regex(""">\s*/dev/sd[a-z]""", RegexOption.IGNORE_CASE),
        Regex("""\b(export|set)\s+AWS_SECRET|AZURE_SECRET|GOOGLE_CREDENTIALS\b""", RegexOption.IGNORE_CASE),
    )

    data class Result(
        val isSafe: Boolean,
        val violations: List<String> = emptyList(),
    ) {
        fun message(): String = if (isSafe) "Workflow passed security checks" else violations.joinToString("\n")
    }

    fun scan(
        plan: WorkflowAgent.WorkflowPlan,
        isKnownTool: (String) -> Boolean,
    ): Result {
        val violations = mutableListOf<String>()

        if (plan.name.isBlank()) violations += "Workflow name cannot be blank"
        if (plan.triggerPhrase.isBlank()) violations += "Trigger phrase cannot be blank"
        if (plan.steps.isEmpty()) violations += "Workflow must contain at least one step"
        if (plan.steps.size > MAX_WORKFLOW_STEPS) {
            violations += "Workflow exceeds maximum of $MAX_WORKFLOW_STEPS steps"
        }

        val protectedPackages = SensitiveAppGuard.defaultProtectedPackages + SensitiveAppGuard.customPackages()

        plan.steps.forEachIndexed { index, step ->
            val stepLabel = "Step ${index + 1} (${step.toolName})"
            if (!isKnownTool(step.toolName)) {
                violations += "$stepLabel uses unknown tool '${step.toolName}'"
            }

            val argsText = step.args.entries.joinToString(" ") { "${it.key}=${it.value}" }
            dangerousPatterns.forEach { pattern ->
                if (pattern.containsMatchIn(argsText)) {
                    violations += "$stepLabel contains dangerous pattern: ${pattern.pattern}"
                }
            }

            protectedPackages.forEach { packageName ->
                if (argsText.contains(packageName, ignoreCase = true)) {
                    violations += "$stepLabel targets protected package: $packageName"
                }
            }
        }

        return Result(isSafe = violations.isEmpty(), violations = violations)
    }
}
