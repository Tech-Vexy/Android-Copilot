package com.copilot.android.core.context

import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Aggregates all device state sources into a single [DeviceContextSnapshot]
 * exposed as a [StateFlow].
 *
 * - [CopilotAccessibilityService] calls [updateForegroundApp] and [updateScreenText]
 * - [CopilotNotificationListenerService] calls [updateNotifications]
 * - System broadcasts update [SystemState] automatically via [start]
 */
@Singleton
class DeviceContextProvider @Inject constructor(
    @ApplicationContext private val appContext: Context,
) {
    private val _snapshot = MutableStateFlow(DeviceContextSnapshot())
    val snapshot: StateFlow<DeviceContextSnapshot> = _snapshot.asStateFlow()

    // -----------------------------------------------------------------------
    // Push APIs used by platform services
    // -----------------------------------------------------------------------

    fun updateForegroundApp(app: DeviceContextSnapshot.ForegroundApp?) {
        _snapshot.update { it.copy(foregroundApp = app, timestamp = System.currentTimeMillis()) }
    }

    fun updatePrivacyShield(shield: DeviceContextSnapshot.PrivacyShield?) {
        _snapshot.update { it.copy(privacyShield = shield, timestamp = System.currentTimeMillis()) }
    }

    fun updateScreenText(screenText: DeviceContextSnapshot.ScreenText?) {
        _snapshot.update { it.copy(screenText = screenText, timestamp = System.currentTimeMillis()) }
    }

    fun updateNotifications(notifications: List<DeviceContextSnapshot.NotificationSnapshot>) {
        _snapshot.update { it.copy(notifications = notifications, timestamp = System.currentTimeMillis()) }
    }

    // -----------------------------------------------------------------------
    // Broadcast-based system state refresh
    // -----------------------------------------------------------------------

    @Volatile
    private var isStarted = false

    /** Register broadcast listeners. Safe to call multiple times; call [stop] on teardown. */
    @Synchronized
    fun start() {
        if (isStarted) {
            refreshSystemStateNow()
            return
        }
        ContextCompat.registerReceiver(
            appContext,
            batteryReceiver,
            IntentFilter(Intent.ACTION_BATTERY_CHANGED),
            ContextCompat.RECEIVER_EXPORTED,
        )
        ContextCompat.registerReceiver(
            appContext,
            connectivityReceiver,
            IntentFilter().apply {
                @Suppress("DEPRECATION")
                addAction(ConnectivityManager.CONNECTIVITY_ACTION)
                addAction(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            },
            ContextCompat.RECEIVER_EXPORTED,
        )
        ContextCompat.registerReceiver(
            appContext,
            timeReceiver,
            IntentFilter(Intent.ACTION_TIME_TICK),
            ContextCompat.RECEIVER_EXPORTED,
        )
        isStarted = true
        refreshSystemStateNow()
        Timber.d("DeviceContextProvider started")
    }

    @Synchronized
    fun stop() {
        if (!isStarted) return
        listOf(batteryReceiver, connectivityReceiver, timeReceiver).forEach { receiver ->
            runCatching { appContext.unregisterReceiver(receiver) }
        }
        isStarted = false
        Timber.d("DeviceContextProvider stopped")
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            if (level >= 0 && scale > 0) {
                val pct = level * 100 / scale
                _snapshot.update { it.copy(systemState = it.systemState.copy(batteryPercent = pct, isCharging = charging)) }
            }
        }
    }

    private val connectivityReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            refreshSystemStateNow()
        }
    }

    private val timeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            _snapshot.update { it.copy(systemState = it.systemState.copy(localTime = nowString())) }
        }
    }

    fun refreshSystemStateNow() {
        try {
            val connManager = appContext.getSystemService(ConnectivityManager::class.java)
            val wifiManager = appContext.getSystemService(WifiManager::class.java)
            val audioManager = appContext.getSystemService(AudioManager::class.java)

            val network = connManager.activeNetwork
            val caps = network?.let { connManager.getNetworkCapabilities(it) }
            val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val isMobile = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true

            val ssid = if (isWifi) {
                try {
                    @Suppress("DEPRECATION")
                    wifiManager.connectionInfo?.ssid?.removeSurrounding("\"")
                        ?.takeIf { it != "<unknown ssid>" }
                } catch (e: SecurityException) {
                    null
                }
            } else null

            val ringer = when (audioManager.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> DeviceContextSnapshot.RingerMode.SILENT
                AudioManager.RINGER_MODE_VIBRATE -> DeviceContextSnapshot.RingerMode.VIBRATE
                AudioManager.RINGER_MODE_NORMAL -> DeviceContextSnapshot.RingerMode.NORMAL
                else -> DeviceContextSnapshot.RingerMode.UNKNOWN
            }

            val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val mediaVolumePercent: Int? = if (maxVol > 0) {
                audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / maxVol
            } else null

            val dnd = Settings.Global.getInt(appContext.contentResolver, "zen_mode", 0) != 0
            val airplane = Settings.Global.getInt(appContext.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1

            val btEnabled = try {
                val btManager = appContext.getSystemService(BluetoothManager::class.java)
                btManager?.adapter?.isEnabled == true
            } catch (e: SecurityException) {
                Timber.w(e, "Bluetooth state read failed (permission denied)")
                false
            }

            _snapshot.update { current ->
                current.copy(
                    timestamp = System.currentTimeMillis(),
                    systemState = current.systemState.copy(
                        isWifiConnected = isWifi,
                        wifiSsid = ssid,
                        isBluetoothEnabled = btEnabled,
                        isMobileDataConnected = isMobile,
                        ringerMode = ringer,
                        isDoNotDisturb = dnd,
                        isAirplaneMode = airplane,
                        localTime = nowString(),
                        mediaVolumePercent = mediaVolumePercent,
                    )
                )
            }
        } catch (e: Exception) {
            Timber.e(e, "Failed to refresh system state")
        }
    }

    companion object {
        // SimpleDateFormat is not thread-safe; callers may be on any dispatcher.
        private val timeFormat = object {
            private val fmt = SimpleDateFormat("HH:mm, EEEE d MMM", Locale.getDefault())
            @Synchronized fun format(d: Date): String = fmt.format(d)
        }
        fun nowString(): String = timeFormat.format(Date())
    }
}
