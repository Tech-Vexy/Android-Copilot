package com.copilot.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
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
                }
            } else {
                Timber.i("Boot completed — skipping CopilotService (overlay permission not granted)")
            }
        }
    }
}
