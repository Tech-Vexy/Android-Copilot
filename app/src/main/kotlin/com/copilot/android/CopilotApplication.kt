package com.copilot.android

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.copilot.android.agent.device.UndoJournal
import com.copilot.android.agent.orchestrator.SessionRepository
import com.copilot.android.agent.workflow.WorkflowScheduler
import com.copilot.android.core.security.SensitiveAppGuard
import com.copilot.android.core.shizuku.ShizukuManager
import com.copilot.android.data.db.WorkflowDao
import com.copilot.android.data.prefs.CopilotPreferences
import dagger.hilt.android.HiltAndroidApp
import io.sentry.android.core.SentryAndroid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

@HiltAndroidApp
class CopilotApplication : Application() {

    @Inject
    lateinit var preferences: CopilotPreferences

    @Inject
    lateinit var shizukuManager: ShizukuManager

    @Inject
    lateinit var workflowDao: WorkflowDao

    @Inject
    lateinit var workflowScheduler: WorkflowScheduler

    @Inject
    lateinit var sessionRepository: SessionRepository

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        initSentry()
        initTimber()
        createNotificationChannels()
        shizukuManager.initialise()
        syncProtectedPackages()
        rescheduleWorkflows()
        UndoJournal.attach(applicationContext)
        importLegacySessions()
    }

    /** Migrates pre-Room JSON session files into the chat tables once. */
    private fun importLegacySessions() {
        appScope.launch {
            runCatching {
                sessionRepository.importLegacySessions(
                    java.io.File(filesDir, "sessions")
                )
            }.onFailure { Timber.w(it, "Failed to import legacy chat sessions") }
        }
    }

    /** Re-arms daily workflow schedules so they survive process restarts. */
    private fun rescheduleWorkflows() {
        appScope.launch {
            runCatching { workflowScheduler.rescheduleAll(workflowDao) }
                .onFailure { Timber.w(it, "Failed to reschedule workflows") }
        }
    }

    /**
     * Crash reporting + performance tracing. Disabled entirely when no
     * SENTRY_DSN was provided at build time; auto-init is off in the manifest
     * so this is the single init point.
     */
    private fun initSentry() {
        val dsn = BuildConfig.SENTRY_DSN
        if (dsn.isBlank()) return
        val environment = if (BuildConfig.DEBUG) "debug" else "release"
        SentryAndroid.init(this) { options ->
            options.dsn = dsn
            options.environment = environment
            options.release = "android-copilot@${BuildConfig.VERSION_NAME}+${BuildConfig.VERSION_CODE}"
            // Sample every trace locally; keep production volume low.
            options.tracesSampleRate = if (BuildConfig.DEBUG) 1.0 else 0.1
            options.isSendDefaultPii = false
        }
        Timber.i("Sentry initialised (environment=%s)", environment)
    }

    private fun initTimber() {
        if (BuildConfig.DEBUG) {
            Timber.plant(RedactingDebugTree())
        } else {
            Timber.plant(RedactingReleaseTree())
        }
    }

    private fun createNotificationChannels() {
        val manager = getSystemService(NotificationManager::class.java)

        // Persistent foreground service channel
        val serviceChannel = NotificationChannel(
            CHANNEL_SERVICE,
            "Android Copilot",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps Android Copilot running in the background"
            setShowBadge(false)
        }

        // Agent response / action channel
        val agentChannel = NotificationChannel(
            CHANNEL_AGENT,
            "Copilot Responses",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "Agent responses and action confirmations"
        }

        // Action confirmations — needs heads-up prominence so risky actions
        // are not missed when the overlay is collapsed.
        val confirmationChannel = NotificationChannel(
            CHANNEL_CONFIRMATIONS,
            "Action Confirmations",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Requests to confirm or cancel sensitive Copilot actions"
            setShowBadge(true)
        }

        manager.createNotificationChannels(listOf(serviceChannel, agentChannel, confirmationChannel))
    }

    private fun syncProtectedPackages() {
        appScope.launch {
            preferences.protectedPackages.collect { packages ->
                SensitiveAppGuard.setCustomProtectedPackages(packages)
            }
        }
    }

    companion object {
        const val CHANNEL_SERVICE = "copilot_service"
        const val CHANNEL_AGENT = "copilot_agent"
        const val CHANNEL_CONFIRMATIONS = "copilot_confirmations"
    }
}
