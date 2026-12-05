package com.copilot.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import timber.log.Timber

/**
 * Handles widget button broadcasts. Kept deliberately small — volume steppers
 * only; richer actions belong in the app where permissions and UI exist.
 */
class CopilotWidgetReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return
        when (intent.action) {
            ACTION_VOLUME_DOWN -> audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_LOWER,
                AudioManager.FLAG_SHOW_UI,
            )
            ACTION_VOLUME_UP -> audioManager.adjustStreamVolume(
                AudioManager.STREAM_MUSIC,
                AudioManager.ADJUST_RAISE,
                AudioManager.FLAG_SHOW_UI,
            )
            else -> Timber.d("Unknown widget action: %s", intent.action)
        }
    }

    companion object {
        const val ACTION_VOLUME_DOWN = "com.copilot.android.action.WIDGET_VOLUME_DOWN"
        const val ACTION_VOLUME_UP = "com.copilot.android.action.WIDGET_VOLUME_UP"
    }
}
