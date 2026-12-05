package com.copilot.android.core.shizuku

import android.content.pm.PackageManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import timber.log.Timber
import java.io.BufferedReader
import java.io.InputStreamReader
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lifecycle manager for the Shizuku privileged-execution bridge.
 *
 * Shizuku runs a service with shell (uid 2000, ADB mode) or root privileges
 * and exposes a Binder API ordinary apps can use — no root required for the
 * ADB/wireless-debugging deployment. This manager owns the binder listeners,
 * the app-op permission handshake and a small typed shell executor used by
 * [com.copilot.android.agent.device.ShellTools].
 *
 * States degrade gracefully: Shizuku absent, binder dead, or permission
 * denied all surface as [State.UNAVAILABLE]/[State.DENIED] and callers must
 * fall back to standard APIs.
 */
@Singleton
class ShizukuManager @Inject constructor() {

    enum class State { UNINITIALISED, STARTING, READY, DENIED, UNAVAILABLE }

    private val _state = MutableStateFlow(State.UNINITIALISED)
    val state: StateFlow<State> = _state.asStateFlow()

    private var initialised = false

    /** Registers binder listeners. Idempotent; call once from Application.onCreate. */
    fun initialise() {
        if (initialised) return
        initialised = true
        try {
            Shizuku.addBinderReceivedListener { onBinderReceived() }
            Shizuku.addBinderDeadListener { onBinderDead() }
            if (Shizuku.pingBinder()) onBinderReceived()
        } catch (e: Exception) {
            Timber.w(e, "Shizuku binder listeners unavailable")
            _state.value = State.UNAVAILABLE
        }
    }

    private fun onBinderReceived() {
        _state.value = State.STARTING
        when {
            !Shizuku.pingBinder() -> _state.value = State.UNAVAILABLE
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> {
                _state.value = State.READY
                Timber.i("Shizuku ready (uid=%d)", Shizuku.getUid())
            }
            else -> {
                _state.value = State.DENIED
                runCatching { Shizuku.requestPermission(REQUEST_CODE) }
                    .onFailure { Timber.w(it, "Shizuku permission request failed") }
            }
        }
    }

    private fun onBinderDead() {
        _state.value = State.UNAVAILABLE
        Timber.i("Shizuku binder died")
    }

    /** True when shell-level execution is currently possible. */
    fun isReady(): Boolean = _state.value == State.READY

    /** Shell UID when ready (2000 for ADB mode, 0 for root). */
    fun shellUid(): Int? = if (isReady()) runCatching { Shizuku.getUid() }.getOrNull() else null

    /**
     * Runs [cmd] through `Shizuku.newProcess` as the shell/root user.
     * Returns combined stdout, or null when Shizuku isn't ready or the process
     * fails to start. Output is capped at [MAX_OUTPUT_CHARS].
     */
    fun execToString(vararg cmd: String, timeoutMs: Long = 15_000): String? {
        if (!isReady()) return null
        return try {
            val process = Shizuku.newProcess(cmd, null, null) ?: return null
            val output = StringBuilder()
            Thread {
                BufferedReader(InputStreamReader(process.inputStream)).useLines { lines ->
                    lines.forEach { line ->
                        if (output.length < MAX_OUTPUT_CHARS) {
                            output.append(line).append('\n')
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val finished = process.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                runCatching { process.destroy() }
                return "(command timed out after ${timeoutMs}ms)"
            }
            process.errorStream.bufferedReader().use { err ->
                val errText = err.readText().take(500)
                if (errText.isNotBlank()) output.append("[stderr] ").append(errText)
            }
            output.toString().trim().ifBlank { "(no output, exit=${process.exitValue()})" }
        } catch (e: Exception) {
            Timber.w(e, "Shizuku exec failed: %s", cmd.joinToString(" "))
            null
        }
    }

    private companion object {
        const val REQUEST_CODE = 1001
        const val MAX_OUTPUT_CHARS = 8_000
    }
}
