package com.copilot.android.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationCompat
import com.copilot.android.CopilotApplication
import com.copilot.android.R
import com.copilot.android.ui.MainActivity
import timber.log.Timber

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            if (Settings.canDrawOverlays(context)) {
                // Android 12+ can refuse FGS starts from the background; log
                // instead of crashing the receiver when that happens.
                if (CopilotService.start(context)) {
                    Timber.i("Boot completed — CopilotService start requested")
                } else {
                    Timber.w("Boot completed — system refused CopilotService start")
                    notifyStartBlocked(context)
                }
            } else {
                Timber.i("Boot completed — skipping CopilotService (overlay permission not granted)")
            }
        }
    }

    /**
     * Android 12+ blocks background FGS starts after boot. When that happens
     * the assistant would silently stay dead until the user opens the app —
     * post a high-priority notification so they can relaunch it manually.
     */
    private fun notifyStartBlocked(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val openPi = PendingIntent.getActivity(
            context,
            REQUEST_CODE_OPEN,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CopilotApplication.CHANNEL_SERVICE)
            .setSmallIcon(R.drawable.ic_copilot_notification)
            .setContentTitle("Copilot didn't auto-start")
            .setContentText("Android blocked the background service after boot. Tap to open Copilot.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
            .onFailure { Timber.w(it, "Could not post boot-start notification") }
    }

    private companion object {
        const val NOTIFICATION_ID = 0x2000
        const val REQUEST_CODE_OPEN = 0x2001
    }
}
