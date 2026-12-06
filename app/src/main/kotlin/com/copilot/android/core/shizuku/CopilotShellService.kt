package com.copilot.android.core.shizuku

import android.app.Service
import android.content.Intent
import android.os.IBinder
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * Privileged execution service bound by Shizuku (shell uid 2000 in ADB mode,
 * root in root mode). Runs fixed-shape commands on behalf of the app process;
 * callers must only send structured, reviewed commands — never raw LLM text.
 */
class CopilotShellService : Service() {

    private val binder = object : ICopilotShellService.Stub() {
        override fun exec(command: String): String =
            this@CopilotShellService.exec(command)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    /** Runs [command] via `sh -c` as the Shizuku user. */
    fun exec(command: String): String {
        if (command.isBlank() || command.length > MAX_COMMAND_CHARS) {
            return "error: command rejected"
        }
        if (!ShellCommandPolicy.isAllowed(command)) {
            Timber.w("CopilotShellService rejected non-allowlisted command: %s", command)
            return "error: command rejected by allowlist"
        }
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = StringBuilder()
            val reader = Thread {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        if (output.length < MAX_OUTPUT_CHARS) {
                            output.append(line).append('\n')
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val finished = process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            reader.join(2_000)
            if (!finished) {
                runCatching { process.destroy() }
                "(timed out after ${TIMEOUT_MS}ms)\n$output"
            } else {
                output.toString().trim().ifBlank { "(no output, exit=${process.exitValue()})" }
            }
        } catch (e: Exception) {
            Timber.w(e, "CopilotShellService exec failed")
            "error: ${e.message}"
        }
    }

    private companion object {
        const val TIMEOUT_MS = 15_000L
        const val MAX_COMMAND_CHARS = 500
        const val MAX_OUTPUT_CHARS = 8_000
    }
}
