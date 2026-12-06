package com.copilot.android.agent.device

import com.copilot.android.core.NotificationSummary
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Convenience facade injected into [WorkflowAgent] that delegates to both
 * [MediaTools] and [NotificationTools] through a single class, keeping the
 * WorkflowAgent constructor from depending on two separate classes.
 */
@Singleton
class MediaNotificationTools @Inject constructor(
    private val mediaTools: MediaTools,
    private val notificationTools: NotificationTools,
) {
    // Media
    fun play(): ActionResult = mediaTools.play()
    fun pause(): ActionResult = mediaTools.pause()
    fun skipNext(): ActionResult = mediaTools.skipNext()
    fun skipPrevious(): ActionResult = mediaTools.skipPrevious()
    fun getPlayingInfo(): ActionResult = mediaTools.getPlayingInfo()

    // Notifications
    fun readNotifications(): List<NotificationSummary> = notificationTools.readNotifications()
    fun dismissNotification(key: String): ActionResult = notificationTools.dismissNotification(key)
    fun replyToNotification(key: String, reply: String): ActionResult =
        notificationTools.replyToNotification(key, reply)
    fun triggerNotificationAction(key: String, actionLabel: String): ActionResult =
        notificationTools.triggerNotificationAction(key, actionLabel)
}
