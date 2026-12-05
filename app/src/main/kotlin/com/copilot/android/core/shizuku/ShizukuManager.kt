package com.copilot.android.core.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import com.copilot.android.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import rikka.shizuku.Shizuku
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Lifecycle manager for the Shizuku privileged-execution bridge.
 *
 * Shizuku runs a service with shell (uid 2000, ADB mode) or root privileges
 * and exposes a Binder API ordinary apps can use — no root required for the
 * ADB/wireless-debugging deployment. This manager owns the binder listeners,
 * the app-op permission handshake and the [CopilotShellService] UserService
 * binding used by [com.copilot.android.agent.device.ShellTools].
 *
 * States degrade gracefully: Shizuku absent, binder dead, permission denied
 * or service unbound all surface through [state] and callers must fall back
 * to standard APIs.
 */
@Singleton
class ShizukuManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    enum class State { UNINITIALISED, STARTING, READY, DENIED, UNAVAILABLE }

    private val _state = MutableStateFlow(State.UNINITIALISED)
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile
    private var shellService: ICopilotShellService? = null

    private var serviceArgs: Shizuku.UserServiceArgs? = null
    private var initialised = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            shellService = ICopilotShellService.Stub.asInterface(binder)
            Timber.i("CopilotShellService bound")
        }

        override fun onServiceDisconnected(name: ComponentName) {
            shellService = null
            Timber.w("CopilotShellService disconnected")
        }
    }

    /** Registers binder listeners. Idempotent; call once from Application.onCreate. */
    fun initialise() {
        if (initialised) return
        initialised = true
        try {
            Shizuku.addBinderReceivedListener { onBinderReceived() }
            Shizuku.addBinderDeadListener { onBinderDead() }
            Shizuku.addRequestPermissionResultListener { requestCode, grantResult ->
                if (requestCode == REQUEST_CODE) onBinderReceived()
            }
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
            Shizuku.checkSelfPermission() != android.content.pm.PackageManager.PERMISSION_GRANTED -> {
                _state.value = State.DENIED
                runCatching { Shizuku.requestPermission(REQUEST_CODE) }
                    .onFailure { Timber.w(it, "Shizuku permission request failed") }
            }
            else -> {
                _state.value = State.READY
                Timber.i("Shizuku ready (uid=%d)", runCatching { Shizuku.getUid() }.getOrDefault(-1))
                bindShellService()
            }
        }
    }

    private fun onBinderDead() {
        shellService = null
        _state.value = State.UNAVAILABLE
        Timber.i("Shizuku binder died")
    }

    private fun bindShellService() {
        try {
            val args = Shizuku.UserServiceArgs(
                ComponentName(context, CopilotShellService::class.java),
            )
                .daemon(false)
                .processNameSuffix("copilot_shell")
                .debuggable(BuildConfig.DEBUG)
                .version(BuildConfig.VERSION_CODE)
            serviceArgs = args
            Shizuku.bindUserService(args, serviceConnection)
        } catch (e: Exception) {
            Timber.w(e, "Failed to bind CopilotShellService")
        }
    }

    /** Re-requests Shizuku permission (shows the system dialog when binder is alive). */
    fun requestPermission() {
        if (_state.value == State.DENIED || _state.value == State.STARTING) {
            runCatching { Shizuku.requestPermission(REQUEST_CODE) }
                .onFailure { Timber.w(it, "Shizuku permission request failed") }
        }
    }

    /** True when privileged execution is currently possible. */
    fun isReady(): Boolean = _state.value == State.READY && shellService != null

    /** Shell UID when the bridge is up (2000 ADB mode, 0 root). */
    fun shellUid(): Int? =
        if (_state.value == State.READY) runCatching { Shizuku.getUid() }.getOrNull() else null

    /**
     * Executes [command] through [CopilotShellService] as the Shizuku user.
     * Returns command output (bounded), or null when the bridge isn't ready.
     */
    fun exec(command: String): String? {
        val service = shellService ?: return null
        return try {
            service.exec(command)
        } catch (e: Exception) {
            Timber.w(e, "Shizuku exec failed")
            null
        }
    }

    private companion object {
        const val REQUEST_CODE = 1001
    }
}
