package com.copilot.android.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.copilot.android.CopilotApplication
import com.copilot.android.R
import com.copilot.android.core.context.DeviceContextProvider
import com.copilot.android.davoice.DavoiceVoiceManager
import com.copilot.android.overlay.OverlayManager
import com.copilot.android.ui.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

/**
 * Persistent foreground service that:
 *  - Shows a sticky notification to satisfy Android foreground service rules
 *  - Hosts [OverlayManager] which renders the floating Compose bubble
 *  - Starts [DeviceContextProvider] broadcast receivers
 *  - Hosts the DaVoice wake word + voice pipeline (via [DavoiceVoiceManager])
 *
 * Started by [BootReceiver] on boot and by [MainActivity] on first launch.
 */
@AndroidEntryPoint
class CopilotService : Service() {

    @Inject
    lateinit var overlayManager: OverlayManager

    @Inject
    lateinit var contextProvider: DeviceContextProvider

    @Inject
    lateinit var davoiceVoiceManager: DavoiceVoiceManager

    @Inject
    lateinit var confirmationNotifier: ConfirmationNotifier

    override fun onCreate() {
        super.onCreate()
        Timber.i("CopilotService created")
        startForegroundCompat()
        contextProvider.start()
        overlayManager.attach(windowToken = null)
        davoiceVoiceManager.ensureReady()
        confirmationNotifier.start()
    }

    private fun startForegroundCompat() {
        val foregroundTypes = CopilotForegroundServiceTypes.assistant(Build.VERSION.SDK_INT)
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), foregroundTypes)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                overlayManager.detach()
                davoiceVoiceManager.stopAll()
                confirmationNotifier.stop()
                contextProvider.stop()
                stopSelf()
            }
            ACTION_SHOW_OVERLAY -> overlayManager.show()
            ACTION_HIDE_OVERLAY -> overlayManager.hide()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        overlayManager.detach()
        davoiceVoiceManager.stopAll()
        confirmationNotifier.stop()
        contextProvider.stop()
        super.onDestroy()
        Timber.i("CopilotService destroyed")
    }

    // -----------------------------------------------------------------------
    // Notification
    // -----------------------------------------------------------------------

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, CopilotService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val lockIntent = PendingIntent.getBroadcast(
            this,
            2,
            Intent(this, CopilotWidgetReceiver::class.java)
                .setAction(CopilotWidgetReceiver.ACTION_LOCK_SCREEN),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CopilotApplication.CHANNEL_SERVICE)
            .setContentTitle("Android Copilot")
            .setContentText("Tap to open • Swipe to dismiss overlay")
            .setSmallIcon(R.drawable.ic_copilot_notification)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .addAction(0, "Lock", lockIntent)
            .build()
    }

    companion object {
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.copilot.android.STOP"
        const val ACTION_SHOW_OVERLAY = "com.copilot.android.SHOW_OVERLAY"
        const val ACTION_HIDE_OVERLAY = "com.copilot.android.HIDE_OVERLAY"

        /**
         * Starts the foreground service. Returns false when the platform
         * refuses the start (e.g. background FGS-start restrictions on
         * Android 12+, or the service failing to reach foreground state).
         */
        fun start(context: Context): Boolean = try {
            context.startForegroundService(Intent(context, CopilotService::class.java))
            true
        } catch (e: Exception) {
            Timber.w(e, "Could not start CopilotService")
            false
        }

        fun stop(context: Context) {
            val intent = Intent(context, CopilotService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun isRunning(context: Context): Boolean {
            val manager = context.getSystemService(NotificationManager::class.java)
            return manager.activeNotifications.any { it.id == NOTIFICATION_ID }
        }
    }
}
