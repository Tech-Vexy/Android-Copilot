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
                Timber.i("Boot completed — starting CopilotService")
                CopilotService.start(context)
            } else {
                Timber.i("Boot completed — skipping CopilotService (overlay permission not granted)")
            }
        }
    }
}
