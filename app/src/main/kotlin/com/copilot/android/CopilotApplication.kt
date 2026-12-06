package com.copilot.android

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import com.copilot.android.agent.device.UndoJournal
import com.copilot.android.agent.workflow.WorkflowScheduler
import com.copilot.android.core.security.SensitiveAppGuard
import com.copilot.android.core.shizuku.ShizukuManager
import com.copilot.android.data.db.WorkflowDao
import com.copilot.android.data.prefs.CopilotPreferences
import dagger.hilt.android.HiltAndroidApp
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

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        initTimber()
        createNotificationChannels()
        shizukuManager.initialise()
        syncProtectedPackages()
        rescheduleWorkflows()
        UndoJournal.attach(applicationContext)
    }

    /** Re-arms daily workflow schedules so they survive process restarts. */
    private fun rescheduleWorkflows() {
        appScope.launch {
            runCatching { workflowScheduler.rescheduleAll(workflowDao) }
                .onFailure { Timber.w(it, "Failed to reschedule workflows") }
        }
    }

    private fun initTimber() {
        if (BuildConfig.DEBUG) {
            Timber.plant(RedactingDebugTree())
        } else {
            Timber.plant(RedactingCrashTree())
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
