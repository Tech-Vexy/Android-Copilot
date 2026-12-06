package com.copilot.android.core.context

/**
 * Immutable snapshot of everything the agent should know about the
 * current device state. Updated via AccessibilityEvents, notification
 * changes, and system broadcasts.
 */
data class DeviceContextSnapshot(
    val timestamp: Long = System.currentTimeMillis(),
    val foregroundApp: ForegroundApp? = null,
    val privacyShield: PrivacyShield? = null,
    val screenText: ScreenText? = null,
    val notifications: List<NotificationSnapshot> = emptyList(),
    val systemState: SystemState = SystemState(),
) {
    data class ForegroundApp(
        val packageName: String,
        val activityName: String?,
        val appLabel: String?,
    )

    data class PrivacyShield(
        val active: Boolean,
        val packageName: String? = null,
        val appLabel: String? = null,
        val reason: String? = null,
    )

    data class ScreenText(
        val nodeCount: Int,
        val visibleText: List<String>, // compact list of on-screen text elements
        val maxDepth: Int,
    )

    data class NotificationSnapshot(
        val key: String,
        val appLabel: String,
        val packageName: String? = null,
        val title: String,
        val content: String,
        val timestamp: Long,
    )

    data class SystemState(
        val batteryPercent: Int = 0,
        val isCharging: Boolean = false,
        val isWifiConnected: Boolean = false,
        val wifiSsid: String? = null,
        val isBluetoothEnabled: Boolean = false,
        val isMobileDataConnected: Boolean = false,
        val ringerMode: RingerMode = RingerMode.UNKNOWN,
        val isDoNotDisturb: Boolean = false,
        val isAirplaneMode: Boolean = false,
        val localTime: String = "",
        val coarseLocationLabel: String? = null,
        val mediaVolumePercent: Int? = null,
    )

    enum class RingerMode { SILENT, VIBRATE, NORMAL, UNKNOWN }
}

/**
 * Serialises a [DeviceContextSnapshot] to a compact prompt-injectable string.
 * Keeps the output small enough to fit into the system prompt without
 * overwhelming the model context.
 */
object ContextFormattingUtil {

    fun format(snapshot: DeviceContextSnapshot, maxTextElements: Int = 40): String {
        return buildString {
            appendLine("=== DEVICE CONTEXT (updated ${snapshot.timestamp}) ===")
            appendLine("Time: ${snapshot.systemState.localTime}")
            appendLine()
            appendLine("--- Foreground App ---")
            val fg = snapshot.foregroundApp
            if (fg != null) {
                appendLine("App: ${fg.appLabel ?: fg.packageName}")
                appendLine("Package: ${fg.packageName}")
            } else {
                appendLine("Unknown (home screen or locked)")
            }

            snapshot.privacyShield?.takeIf { it.active }?.let { shield ->
                appendLine()
                appendLine("--- Privacy Shield ---")
                appendLine("ACTIVE for ${shield.appLabel ?: shield.packageName ?: "protected app"}")
                shield.reason?.let { appendLine("Reason: $it") }
                appendLine("Screen text, screenshots, and that app's notifications are withheld.")
            }

            appendLine()
            appendLine("--- Screen Content (text elements) ---")
            val screenText = snapshot.screenText
            if (screenText != null && screenText.visibleText.isNotEmpty()) {
                screenText.visibleText.take(maxTextElements).forEach { text ->
                    appendLine("- $text")
                }
                if (screenText.visibleText.size > maxTextElements) {
                    appendLine("... ${screenText.visibleText.size - maxTextElements} more elements")
                }
            } else {
                appendLine("No readable text on screen")
            }

            appendLine()
            appendLine("--- Active Notifications (${snapshot.notifications.size}) ---")
            snapshot.notifications.take(10).forEach { n ->
                appendLine("- [${n.appLabel}] ${n.title}: ${n.content}")
            }

            appendLine()
            appendLine("--- System State ---")
            with(snapshot.systemState) {
                appendLine("Battery: $batteryPercent%${if (isCharging) " (charging)" else ""}")
                appendLine("WiFi: ${if (isWifiConnected) "connected${wifiSsid?.let { " ($it)" } ?: ""}" else "disconnected"}")
                appendLine("Bluetooth: ${if (isBluetoothEnabled) "on" else "off"}")
                appendLine("Mobile data: ${if (isMobileDataConnected) "connected" else "disconnected"}")
                appendLine("Ringer: ${ringerMode.name.lowercase()}")
                mediaVolumePercent?.let { appendLine("Media volume: $it%") }
                appendLine("DND: ${if (isDoNotDisturb) "on" else "off"}")
                appendLine("Airplane mode: ${if (isAirplaneMode) "on" else "off"}")
                coarseLocationLabel?.let { appendLine("Location (coarse): $it") }
            }
            appendLine("=== END DEVICE CONTEXT ===")
        }
    }
}
