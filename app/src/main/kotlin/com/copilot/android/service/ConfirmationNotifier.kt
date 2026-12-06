package com.copilot.android.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.copilot.android.CopilotApplication
import com.copilot.android.R
import com.copilot.android.agent.orchestrator.AgentRunner
import com.copilot.android.core.PendingAction
import com.copilot.android.core.security.SensitiveAppGuard
import com.copilot.android.ui.MainActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Mirrors [AgentRunner.pendingActions] into the system notification shade as
 * high-priority notifications with Confirm/Cancel action buttons.
 *
 * The overlay card remains the primary surface, but it is a small window that
 * is easy to miss — especially while the Live voice session owns the mic.
 * These notifications give a system-level confirmation path that works even
 * when the overlay is collapsed or another app is foreground.
 *
 * Notifications are posted per pending action and cancelled as soon as the
 * action resolves (confirm/reject/expiry/session reset), tracked by id.
 */
@Singleton
class ConfirmationNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
    private val agentRunner: AgentRunner,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val manager = context.getSystemService(NotificationManager::class.java)

    private var observeJob: Job? = null
    private val postedIds = mutableSetOf<String>()

    fun start() {
        if (observeJob?.isActive == true) return
        observeJob = scope.launch {
            agentRunner.pendingActions.collect { actions ->
                val currentIds = actions.mapTo(HashSet()) { it.id }
                (postedIds - currentIds).forEach { cancel(it) }
                postedIds.retainAll(currentIds)
                actions.forEach { post(it) }
            }
        }
        Timber.i("ConfirmationNotifier started")
    }

    fun stop() {
        observeJob?.cancel()
        observeJob = null
        postedIds.forEach { cancel(it) }
        postedIds.clear()
    }

    private fun post(action: PendingAction) {
        val notificationId = notificationIdFor(action.id)
        val confirmPi = decisionPendingIntent(action.id, approve = true, requestCode = notificationId)
        val rejectPi = decisionPendingIntent(action.id, approve = false, requestCode = notificationId + 1)
        val openPi = PendingIntent.getActivity(
            context,
            notificationId + 2,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val notification = NotificationCompat.Builder(context, CopilotApplication.CHANNEL_CONFIRMATIONS)
            .setSmallIcon(R.drawable.ic_copilot_notification)
            .setContentTitle(
                if (action.risk == com.copilot.android.core.RiskTier.IRREVERSIBLE) {
                    "⚠ Copilot: irreversible action"
                } else {
                    "Copilot needs confirmation"
                },
            )
            // Notification shade is a wider audience than the overlay — scrub
            // OTP/card-like digit runs from whatever args the action carries.
            .setContentText(SensitiveAppGuard.redactForDisplay(action.title))
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(
                        if (action.detail.isBlank()) {
                            SensitiveAppGuard.redactForDisplay(action.title)
                        } else {
                            SensitiveAppGuard.redactForDisplay("${action.title}\n${action.detail}")
                        },
                    ),
            )
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .addAction(0, "Confirm", confirmPi)
            .addAction(0, "Cancel", rejectPi)
            .build()

        runCatching { manager.notify(notificationId, notification) }
            .onFailure { Timber.w(it, "Could not post confirmation notification") }
        postedIds += action.id
    }

    private fun cancel(actionId: String) {
        val id = notificationIdFor(actionId)
        manager.cancel(id)
        manager.cancel(id + 1)
    }

    private fun decisionPendingIntent(actionId: String, approve: Boolean, requestCode: Int): PendingIntent {
        val intent = Intent(context, CopilotConfirmationReceiver::class.java).apply {
            putExtra(CopilotConfirmationReceiver.EXTRA_ACTION_ID, actionId)
            putExtra(CopilotConfirmationReceiver.EXTRA_APPROVE, approve)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun notificationIdFor(actionId: String): Int =
        (actionId.hashCode() and 0x0FFFFFFF) or CONFIRMATION_ID_BASE

    private companion object {
        /** Keeps confirmation ids clear of the service (1001) and voice (1002) notifications. */
        const val CONFIRMATION_ID_BASE = 0x10000000
    }
}
