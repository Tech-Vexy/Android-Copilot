package com.copilot.android.service

import android.Manifest
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.copilot.android.CopilotApplication
import com.copilot.android.R
import com.copilot.android.ui.MainActivity
import com.copilot.android.voice.VoiceInputManager
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import javax.inject.Inject

/** Foreground-service host for voice capture explicitly started by the user. */
@AndroidEntryPoint
class CopilotVoiceService : Service() {

    @Inject
    lateinit var voiceInputManager: VoiceInputManager

    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        running = true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Timber.w("Voice capture service stopped: microphone permission is not granted")
            voiceInputManager.stopListeningFromService()
            stopSelf()
            return
        }

        try {
            val foregroundTypes = CopilotForegroundServiceTypes.microphone(Build.VERSION.SDK_INT)
            ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(), foregroundTypes)
            foregroundStarted = true
        } catch (e: Exception) {
            Timber.e(e, "Could not start voice capture foreground service")
            voiceInputManager.stopListeningFromService()
            stopSelf()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted) {
            voiceInputManager.stopListeningFromService()
            stopSelfResult(startId)
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_STOP -> {
                voiceInputManager.stopListeningFromService()
                stopSelfResult(startId)
            }
            ACTION_START, null -> voiceInputManager.startListeningFromService()
            else -> stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        running = false
        voiceInputManager.stopListeningFromService()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, CopilotVoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val openIntent = PendingIntent.getActivity(
            this,
            3,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CopilotApplication.CHANNEL_SERVICE)
            .setContentTitle("Android Copilot")
            .setContentText("Listening for your voice command")
            .setSmallIcon(R.drawable.ic_copilot_notification)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openIntent)
            .addAction(0, "Stop listening", stopIntent)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 1002
        const val ACTION_START = "com.copilot.android.START_VOICE_CAPTURE"
        const val ACTION_STOP = "com.copilot.android.STOP_VOICE_CAPTURE"

        /** Whether the service instance currently exists in this process. */
        @Volatile
        private var running = false

        fun start(context: Context): Boolean = try {
            // Don't chain setAction(): in local unit tests android.jar stubs
            // return null for non-void methods, which would null the intent.
            val intent = Intent(context, CopilotVoiceService::class.java)
            intent.action = ACTION_START
            if (running) {
                // Warm path: the service is already foreground, so a plain
                // startService delivers onStartCommand without re-entering
                // the background FGS-start path that can reject microphone
                // types while the app is backgrounded.
                context.startService(intent)
            } else {
                ContextCompat.startForegroundService(context, intent)
            }
            true
        } catch (e: Exception) {
            Timber.e(e, "Could not request voice capture")
            false
        }

        fun stop(context: Context) {
            if (!running) return
            try {
                val intent = Intent(context, CopilotVoiceService::class.java)
                intent.action = ACTION_STOP
                context.startService(intent)
            } catch (e: Exception) {
                Timber.w(e, "Could not stop voice capture service")
            }
        }
    }
}