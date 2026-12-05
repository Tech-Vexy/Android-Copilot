package com.copilot.android.agent.device

import com.copilot.android.core.shizuku.ShizukuManager
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Structured privileged tools executed through the Shizuku bridge.
 *
 * Deliberately NOT a raw shell: each tool runs a fixed, read-only command
 * set and returns sanitized, bounded output. The LLM never gets arbitrary
 * command execution — it gets typed diagnostics it can reason about.
 *
 * All tools degrade gracefully: when Shizuku is absent, denied, or dead they
 * return [ActionResult.Failure] with a clear reason so the agent falls back
 * to standard APIs.
 */
@Singleton
class ShellTools @Inject constructor(
    private val shizuku: ShizukuManager,
) {

    private fun unavailable(): ActionResult? = when (shizuku.state.value) {
        ShizukuManager.State.READY -> null
        ShizukuManager.State.DENIED ->
            ActionResult.Failure("Shizuku permission denied — grant it in the Shizuku app")
        ShizukuManager.State.STARTING, ShizukuManager.State.UNINITIALISED ->
            ActionResult.Failure("Shizuku is starting — try again shortly")
        ShizukuManager.State.UNAVAILABLE ->
            ActionResult.Failure("Shizuku is not running (needs wireless debugging or root)")
    }

    /** Reports Shizuku's live state — useful for the agent to plan around. */
    fun shizukuStatus(): ActionResult {
        val uid = shizuku.shellUid()
        return ActionResult.Success(
            "Shizuku: ${shizuku.state.value}" +
                (uid?.let { " (shell uid=$it)" } ?: ""),
        )
    }

    /**
     * Deep privileged diagnostics: kernel properties, memory pressure,
     * battery state and package counts — all via shell commands ordinary
     * apps cannot run. Read-only; output is bounded by the executor.
     */
    fun deepDiagnostics(): ActionResult {
        unavailable()?.let { return it }
        val sections = linkedMapOf(
            "Device" to listOf("getprop ro.product.model", "getprop ro.build.version.release"),
            "Memory" to listOf("cat /proc/meminfo | head -n 4"),
            "Packages" to listOf("pm list packages | wc -l"),
            "Battery" to listOf("dumpsys battery | head -n 12"),
        )
        val out = buildString {
            append("=== SHIZUKU DIAGNOSTICS ===\n")
            sections.forEach { (name, commands) ->
                appendLine("--- $name ---")
                commands.forEach { cmd ->
                    shizuku.execToString("sh", "-c", cmd)?.let { append(it).append('\n') }
                        ?: append("(unavailable)\n")
                }
            }
        }
        return ActionResult.Success(out.trimEnd())
    }

    /** Lists third-party packages with their install state (pm dump subset). */
    fun listUserPackages(): ActionResult {
        unavailable()?.let { return it }
        val out = shizuku.execToString("pm", "list", "packages", "-3")
            ?: return ActionResult.Failure("Shizuku command failed")
        val count = out.lines().count { it.startsWith("package:") }
        return ActionResult.Success("$count third-party packages installed")
    }
}
