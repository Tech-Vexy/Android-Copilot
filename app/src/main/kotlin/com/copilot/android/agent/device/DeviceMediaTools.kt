package com.copilot.android.agent.device

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import com.copilot.android.service.CopilotNotificationListenerService
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Media playback control tools using [MediaSessionManager].
 * These tools are SAFE (no confirmation needed).
 */
@Singleton
class MediaTools @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val audioManager: AudioManager by lazy {
        context.getSystemService(AudioManager::class.java)
    }

    private fun getActiveController(): MediaController? {
        return try {
            val sessionManager = context.getSystemService(MediaSessionManager::class.java)
            val cn = ComponentName(context, CopilotNotificationListenerService::class.java)
            sessionManager.getActiveSessions(cn).firstOrNull()
        } catch (e: Exception) {
            Timber.w(e, "Cannot get MediaController — notification listener may not be active")
            null
        }
    }

    fun play(): ActionResult = mediaTransport("play") { it.play() }
    fun pause(): ActionResult = mediaTransport("pause") { it.pause() }
    fun skipNext(): ActionResult = mediaTransport("skip next") { it.skipToNext() }
    fun skipPrevious(): ActionResult = mediaTransport("skip previous") { it.skipToPrevious() }

    fun getPlayingInfo(): MediaInfo? {
        val controller = getActiveController() ?: return null
        val meta = controller.metadata ?: return null
        return MediaInfo(
            title = meta.getString(android.media.MediaMetadata.METADATA_KEY_TITLE) ?: "Unknown",
            artist = meta.getString(android.media.MediaMetadata.METADATA_KEY_ARTIST) ?: "",
            album = meta.getString(android.media.MediaMetadata.METADATA_KEY_ALBUM) ?: "",
            isPlaying = controller.playbackState?.state ==
                android.media.session.PlaybackState.STATE_PLAYING,
        )
    }

    private fun mediaTransport(actionName: String, action: (MediaController.TransportControls) -> Unit): ActionResult {
        val controller = getActiveController()
            ?: return ActionResult.Failure("No active media session found — start playing music first")
        return try {
            action(controller.transportControls)
            ActionResult.Success("Media: $actionName")
        } catch (e: Exception) {
            Timber.e(e, "Media transport %s failed", actionName)
            ActionResult.Failure("Failed to $actionName: ${e.message}")
        }
    }
}

data class MediaInfo(
    val title: String,
    val artist: String,
    val album: String,
    val isPlaying: Boolean,
)

/**
 * Notification management tools using [CopilotNotificationListenerService].
 *
 * Risk tiers:
 *  SAFE: readNotifications
 *  SAFE: dismissNotification
 *  IRREVERSIBLE: replyToNotification (always confirm)
 */
@Singleton
class NotificationTools @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private fun getService(): CopilotNotificationListenerService? =
        CopilotNotificationListenerService.instance.also {
            if (it == null) Timber.w("NotificationListenerService not connected")
        }

    fun readNotifications(): List<com.copilot.android.core.NotificationSummary> =
        getService()?.getNotificationSummaries() ?: emptyList()

    fun dismissNotification(key: String): ActionResult {
        val service = getService()
            ?: return ActionResult.Failure("Notification Listener Service not connected")
        return if (service.dismissNotification(key))
            ActionResult.Success("Notification dismissed")
        else
            ActionResult.Failure("Failed to dismiss notification — it may already be gone")
    }

    /**
     * Sends an inline reply to a notification. IRREVERSIBLE — confirm before calling.
     */
    fun replyToNotification(key: String, reply: String): ActionResult {
        val service = getService()
            ?: return ActionResult.Failure("Notification Listener Service not connected")
        return if (service.replyToNotification(key, reply))
            ActionResult.Success("Reply sent")
        else
            ActionResult.Failure("Failed to send reply — notification may not support inline replies")
    }
}
