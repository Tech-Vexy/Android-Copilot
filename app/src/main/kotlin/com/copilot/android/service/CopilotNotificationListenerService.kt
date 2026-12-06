package com.copilot.android.service

import android.app.Notification
import android.app.RemoteInput
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.copilot.android.core.NotificationSummary
import com.copilot.android.core.context.DeviceContextProvider
import com.copilot.android.core.context.DeviceContextSnapshot
import com.copilot.android.core.security.SensitiveAppGuard
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

/**
 * Listens to system notification events and:
 *  1. Pushes a compact summary list into [DeviceContextProvider]
 *  2. Exposes APIs for the Device Action Agent to dismiss or reply to notifications
 */
@AndroidEntryPoint
class CopilotNotificationListenerService : NotificationListenerService() {

    @Inject
    lateinit var contextProvider: DeviceContextProvider

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        refreshNotifications()
        Timber.i("CopilotNotificationListenerService connected")
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        instance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        refreshNotifications()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        refreshNotifications()
    }

    private fun refreshNotifications() {
        try {
            val snapshots = readCleanNotifications().map { (sbn, appLabel, scrubbed) ->
                DeviceContextSnapshot.NotificationSnapshot(
                    key = sbn.key,
                    appLabel = appLabel,
                    packageName = sbn.packageName,
                    title = scrubbed.title,
                    content = scrubbed.text,
                    timestamp = sbn.postTime,
                )
            }
            contextProvider.updateNotifications(snapshots)
        } catch (e: Exception) {
            Timber.e(e, "Failed to refresh notifications")
        }
    }

    // -----------------------------------------------------------------------
    // APIs for the Device Action Agent
    // -----------------------------------------------------------------------

    fun getNotificationSummaries(): List<NotificationSummary> {
        return readCleanNotifications().map { (sbn, appLabel, scrubbed) ->
            val hasRemote = sbn.notification.actions?.any { action ->
                action.remoteInputs?.isNotEmpty() == true
            } == true
            val actionLabels = sbn.notification.actions
                ?.filter { it.remoteInputs.isNullOrEmpty() }
                ?.mapNotNull { it.title?.toString()?.takeIf(String::isNotBlank) }
                ?: emptyList()
            NotificationSummary(
                key = sbn.key,
                appLabel = appLabel,
                packageName = sbn.packageName,
                title = scrubbed.title,
                content = scrubbed.text,
                timestamp = sbn.postTime,
                isClearable = sbn.isClearable,
                hasRemoteInput = hasRemote,
                actionLabels = actionLabels,
            )
        }
    }

    private data class CleanNotification(
        val sbn: StatusBarNotification,
        val appLabel: String,
        val scrubbed: com.copilot.android.core.security.ScrubbedNotification,
    )

    private fun readCleanNotifications(): List<CleanNotification> {
        val active = try { activeNotifications ?: return emptyList() } catch (e: Exception) { return emptyList() }
        val pm = applicationContext.packageManager
        return active
            .asSequence()
            .filter { !it.isOngoing } // exclude persistent service notifications
            .sortedByDescending { it.postTime }
            .mapNotNull { sbn ->
                val extras = sbn.notification.extras
                val rawTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
                val rawText = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: ""
                val scrubbed = SensitiveAppGuard.scrubNotification(
                    packageName = sbn.packageName,
                    title = rawTitle,
                    text = rawText,
                ) ?: return@mapNotNull null
                val appLabel = try {
                    pm.getApplicationInfo(sbn.packageName, 0).loadLabel(pm).toString()
                } catch (e: Exception) { sbn.packageName }
                CleanNotification(sbn, appLabel, scrubbed)
            }
            .take(20)
            .toList()
    }

    fun dismissNotification(key: String): Boolean {
        return try {
            val sbn = activeNotifications?.firstOrNull { it.key == key }
                ?: return false
            if (SensitiveAppGuard.isProtected(sbn.packageName)) {
                Timber.w("Dismiss blocked by privacy shield for %s", sbn.packageName)
                return false
            }
            cancelNotification(key)
            true
        } catch (e: Exception) {
            Timber.e(e, "Failed to dismiss notification key=%s", key)
            false
        }
    }

    fun replyToNotification(key: String, reply: String): Boolean {
        return try {
            val sbn = activeNotifications?.firstOrNull { it.key == key } ?: return false
            if (SensitiveAppGuard.isProtected(sbn.packageName)) {
                Timber.w("Reply blocked by privacy shield for %s", sbn.packageName)
                return false
            }
            val action = sbn.notification.actions?.firstOrNull { action ->
                action.remoteInputs?.isNotEmpty() == true
            } ?: return false
            val remoteInput = action.remoteInputs?.firstOrNull() ?: return false
            val intent = action.actionIntent
            val results = Bundle().apply {
                putCharSequence(remoteInput.resultKey, reply)
            }
            val fillInIntent = android.content.Intent()
            RemoteInput.addResultsToIntent(action.remoteInputs!!, fillInIntent, results)
            intent.send(applicationContext, 0, fillInIntent)
            true
        } catch (e: Exception) {
            Timber.e(e, "Failed to reply to notification key=%s", key)
            false
        }
    }

    /**
     * Taps a notification action button (e.g. "Archive", "Delete") matched by
     * [actionLabel]. IRREVERSIBLE tier — buttons can trigger arbitrary app
     * behavior, so callers must confirm first.
     */
    fun performNotificationAction(key: String, actionLabel: String): Boolean {
        return try {
            val sbn = activeNotifications?.firstOrNull { it.key == key }
                ?: return false
            if (SensitiveAppGuard.isProtected(sbn.packageName)) {
                Timber.w("Notification action blocked by privacy shield for %s", sbn.packageName)
                return false
            }
            val wanted = actionLabel.trim()
            val action = sbn.notification.actions?.firstOrNull { candidate ->
                candidate.title?.toString()?.equals(wanted, ignoreCase = true) == true
            } ?: sbn.notification.actions?.firstOrNull { candidate ->
                candidate.title?.toString()?.contains(wanted, ignoreCase = true) == true
            } ?: return false
            action.actionIntent.send(applicationContext, 0, null)
            true
        } catch (e: Exception) {
            Timber.e(e, "Failed to trigger notification action key=%s label=%s", key, actionLabel)
            false
        }
    }

    // -----------------------------------------------------------------------
    // Singleton access
    // -----------------------------------------------------------------------

    companion object {
        @Volatile
        var instance: CopilotNotificationListenerService? = null
            private set

        val isConnected: Boolean get() = instance != null

        fun isPermissionGranted(context: Context): Boolean {
            val flat = android.provider.Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners"
            ) ?: return false
            val cn = ComponentName(context, CopilotNotificationListenerService::class.java)
            return flat.contains(cn.flattenToString())
        }
    }
}
