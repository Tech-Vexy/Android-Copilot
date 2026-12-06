package com.copilot.android.agent.device

import android.accessibilityservice.AccessibilityService
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import com.copilot.android.core.security.AdvancedProtectionPolicy
import com.copilot.android.core.RiskTier
import com.copilot.android.core.security.SensitiveAppGuard
import com.copilot.android.service.CopilotAccessibilityService
import com.copilot.android.service.CopilotService
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Device Action tools for system settings control and app navigation.
 *
 * Risk tiers:
 *  SAFE (execute immediately):   findApp, pressBack, pressHome, pressRecents, scrollScreen
 *  CONFIRM (confirm once):       settings changes, app launch, UI entry, Copilot service
 *  IRREVERSIBLE (always confirm): setDoNotDisturb, setAirplaneMode
 */
@Singleton
class SystemSettingsTools @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val audioManager: AudioManager by lazy {
        context.getSystemService(AudioManager::class.java)
    }

    // -----------------------------------------------------------------------
    // WiFi
    // -----------------------------------------------------------------------

    fun setWifi(enabled: Boolean): ActionResult {
        return try {
            // Android 10+ restricts apps from changing Wi-Fi directly.
            val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                Settings.Panel.ACTION_WIFI
            } else {
                Settings.ACTION_WIFI_SETTINGS
            }
            val intent = Intent(action).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
            ActionResult.Success("Wi-Fi controls opened — please turn it ${if (enabled) "on" else "off"}")
        } catch (e: Exception) {
            Timber.e(e, "setWifi failed")
            ActionResult.Failure("Cannot control WiFi on this device: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // Bluetooth
    // -----------------------------------------------------------------------

    fun setBluetooth(enabled: Boolean): ActionResult {
        return try {
            // Toggling Bluetooth directly is restricted for ordinary apps on
            // current Android versions; leave the state change to the user.
            context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
            ActionResult.Success("Bluetooth controls opened — please turn it ${if (enabled) "on" else "off"}")
        } catch (e: Exception) {
            Timber.e(e, "setBluetooth failed")
            ActionResult.Failure("Cannot open Bluetooth controls: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // Brightness (requires WRITE_SETTINGS — granted via special permission screen)
    // -----------------------------------------------------------------------

    fun setBrightness(levelPercent: Int, recordUndo: Boolean = true): ActionResult {
        if (!Settings.System.canWrite(context)) {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
            return ActionResult.Failure("Write Settings permission required — please grant it")
        }
        val previous = if (recordUndo) currentBrightnessPercent() else null
        return try {
            val value = (levelPercent.coerceIn(0, 100) * 255 / 100)
            Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, value)
            if (previous != null) {
                UndoJournal.record(
                    UndoJournal.Entry(
                        toolName = "setBrightness",
                        description = "Restore brightness to $previous%",
                        restoreTool = "setBrightness",
                        restoreArgs = mapOf("level" to previous.toString()),
                    )
                )
            }
            ActionResult.Success("Brightness set to $levelPercent%")
        } catch (e: Exception) {
            Timber.e(e, "setBrightness failed")
            ActionResult.Failure("Failed to set brightness: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // Do Not Disturb
    // -----------------------------------------------------------------------

    fun setDoNotDisturb(enabled: Boolean): ActionResult {
        return try {
            val notifManager = context.getSystemService(NotificationManager::class.java)
            if (!notifManager.isNotificationPolicyAccessGranted) {
                val intent = Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                context.startActivity(intent)
                return ActionResult.Failure("DND policy access required — please grant it")
            }
            notifManager.setInterruptionFilter(
                if (enabled) NotificationManager.INTERRUPTION_FILTER_NONE
                else NotificationManager.INTERRUPTION_FILTER_ALL
            )
            ActionResult.Success("Do Not Disturb ${if (enabled) "enabled" else "disabled"}")
        } catch (e: Exception) {
            Timber.e(e, "setDoNotDisturb failed")
            ActionResult.Failure("Failed to set DND: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // Airplane Mode (requires CHANGE_CONFIGURATION system permission — not grantable at runtime)
    // So we open the Settings panel instead
    // -----------------------------------------------------------------------

    fun setAirplaneMode(enabled: Boolean): ActionResult {
        return try {
            val intent = Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            context.startActivity(intent)
            ActionResult.Success("Airplane Mode settings opened — please toggle ${if (enabled) "on" else "off"}")
        } catch (e: Exception) {
            ActionResult.Failure("Cannot open Airplane Mode settings: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // Ringer Mode
    // -----------------------------------------------------------------------

    fun setRingerMode(mode: RingerModeArg, recordUndo: Boolean = true): ActionResult {
        val previous = if (recordUndo) currentRingerMode() else null
        return try {
            val androidMode = when (mode) {
                RingerModeArg.SILENT -> AudioManager.RINGER_MODE_SILENT
                RingerModeArg.VIBRATE -> AudioManager.RINGER_MODE_VIBRATE
                RingerModeArg.NORMAL -> AudioManager.RINGER_MODE_NORMAL
            }
            audioManager.ringerMode = androidMode
            if (previous != null && previous != mode) {
                UndoJournal.record(
                    UndoJournal.Entry(
                        toolName = "setRingerMode",
                        description = "Restore ringer to ${previous.name.lowercase()}",
                        restoreTool = "setRingerMode",
                        restoreArgs = mapOf("mode" to previous.name),
                    )
                )
            }
            ActionResult.Success("Ringer set to ${mode.name.lowercase()}")
        } catch (e: Exception) {
            ActionResult.Failure("Failed to set ringer mode: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // Volume
    // -----------------------------------------------------------------------

    fun setVolume(
        levelPercent: Int,
        stream: AudioStreamArg = AudioStreamArg.MUSIC,
        recordUndo: Boolean = true,
    ): ActionResult {
        val previous = if (recordUndo) currentVolumePercent(stream) else null
        return try {
            val androidStream = audioStreamFor(stream)
            val max = audioManager.getStreamMaxVolume(androidStream)
            val value = (levelPercent.coerceIn(0, 100) * max / 100)
            audioManager.setStreamVolume(androidStream, value, AudioManager.FLAG_SHOW_UI)
            if (previous != null) {
                UndoJournal.record(
                    UndoJournal.Entry(
                        toolName = "setVolume",
                        description = "Restore ${stream.name.lowercase()} volume to $previous%",
                        restoreTool = "setVolume",
                        restoreArgs = mapOf(
                            "level" to previous.toString(),
                            "stream" to stream.name,
                        ),
                    )
                )
            }
            ActionResult.Success("${stream.name.lowercase().replaceFirstChar { it.uppercase() }} volume set to $levelPercent%")
        } catch (e: Exception) {
            ActionResult.Failure("Failed to set volume: ${e.message}")
        }
    }

    // -----------------------------------------------------------------------
    // App launch
    // -----------------------------------------------------------------------

    fun launchApp(packageName: String): ActionResult {
        if (SensitiveAppGuard.isProtected(packageName)) {
            return ActionResult.Failure("Privacy Shield blocks launching protected app '$packageName'")
        }
        return try {
            val directIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            if (directIntent != null) {
                directIntent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
                context.startActivity(directIntent)
                return ActionResult.Success("Launched $packageName")
            }

            // Fall back to app-label lookup if the model passed an app name instead of a package ID.
            val matches = findAppByName(packageName)
                .filter { context.packageManager.getLaunchIntentForPackage(it.packageName) != null }
            val chosen = when {
                matches.isEmpty() -> return ActionResult.Failure("App '$packageName' not installed")
                matches.size == 1 -> matches.first()
                else -> matches.firstOrNull { it.label.equals(packageName, ignoreCase = true) }
                    ?: return ActionResult.Failure(
                        "Multiple apps match '$packageName': " +
                            matches.joinToString("; ") { "${it.label} (${it.packageName})" }
                    )
            }
            if (SensitiveAppGuard.isProtected(chosen.packageName)) {
                return ActionResult.Failure("Privacy Shield blocks launching protected app '${chosen.label}'")
            }
            val intent = context.packageManager.getLaunchIntentForPackage(chosen.packageName)
                ?: return ActionResult.Failure("App '${chosen.packageName}' has no launchable activity")
            intent.flags = Intent.FLAG_ACTIVITY_NEW_TASK
            context.startActivity(intent)
            ActionResult.Success("Launched ${chosen.label} (${chosen.packageName})")
        } catch (e: Exception) {
            ActionResult.Failure("Failed to launch app: ${e.message}")
        }
    }

    /**
     * Starts/stops only Copilot's own foreground service. Android does not
     * allow an ordinary app to start or stop services owned by other apps.
     */
    fun setCopilotServiceRunning(running: Boolean): ActionResult {
        return try {
            if (running) {
                if (!Settings.canDrawOverlays(context)) {
                    return ActionResult.Failure(
                        "Overlay permission is required to start Copilot's background service"
                    )
                }
                if (CopilotService.start(context)) {
                    ActionResult.Success("Copilot background service start requested")
                } else {
                    ActionResult.Failure("System refused to start Copilot's background service")
                }
            } else {
                CopilotService.stop(context)
                ActionResult.Success("Copilot background service stop requested")
            }
        } catch (e: Exception) {
            Timber.e(e, "setCopilotServiceRunning failed")
            ActionResult.Failure("Could not ${if (running) "start" else "stop"} Copilot's service: ${e.message}")
        }
    }

    /** True when [packageName] is an installed app with a launchable activity. */
    fun isInstalledPackage(packageName: String): Boolean =
        context.packageManager.getLaunchIntentForPackage(packageName) != null

    /** Fuzzy app search by label — returns matching package names. */
    fun findAppByName(query: String): List<AppInfo> {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcherIntent, 0)
            .map { it.activityInfo }
            .distinctBy { it.packageName }
            .mapNotNull { info ->
                val label = info.loadLabel(pm).toString()
                if (label.contains(query, ignoreCase = true)) AppInfo(info.packageName, label) else null
            }
            .take(5)
    }

    suspend fun clickText(text: String): ActionResult = clickElement(text = text)

    suspend fun clickElement(
        text: String? = null,
        contentDescription: String? = null,
        viewId: String? = null,
    ): ActionResult {
        accessibilityPolicyFailure()?.let { return it }
        if (listOf(text, contentDescription, viewId).all { it.isNullOrBlank() }) {
            return ActionResult.Failure("Provide text, contentDescription, or viewId to identify an element")
        }
        val service = CopilotAccessibilityService.instance
            ?: return ActionResult.Failure("Accessibility Service not connected — enable it in Android Settings")
        if (privacyShieldActive(service)) {
            return ActionResult.Failure("Privacy Shield is active — UI interaction is blocked")
        }
        val clicked = retryAccessibilityAction {
            AdvancedProtectionPolicy.automationUnavailableMessage(context) == null &&
                service.clickNode(text, contentDescription, viewId)
        }
        accessibilityPolicyFailure()?.let { return it }
        return if (clicked) {
            ActionResult.Success("Clicked matching UI element")
        } else {
            ActionResult.Failure("Could not find a clickable element matching the supplied UI selector")
        }
    }

    suspend fun typeText(text: String): ActionResult {
        accessibilityPolicyFailure()?.let { return it }
        val service = CopilotAccessibilityService.instance
            ?: return ActionResult.Failure("Accessibility Service not connected — enable it in Android Settings")
        if (privacyShieldActive(service)) {
            return ActionResult.Failure("Privacy Shield is active — text input is blocked")
        }
        if (service.isPasswordFieldFocused()) {
            return ActionResult.Failure("Refusing to type into a password field")
        }
        val typed = retryAccessibilityAction {
            AdvancedProtectionPolicy.automationUnavailableMessage(context) == null && service.typeText(text)
        }
        accessibilityPolicyFailure()?.let { return it }
        return if (typed) {
            ActionResult.Success("Typed text into focused field")
        } else {
            ActionResult.Failure("No focused text input field found")
        }
    }

    /**
     * Lists the interactive/labelled accessibility nodes on the current screen.
     * Read-only counterpart to [clickElement] — lets the agent see what UI
     * elements exist (and their clickability) before acting.
     */
    suspend fun inspectScreen(): ActionResult {
        accessibilityPolicyFailure()?.let { return it }
        val service = CopilotAccessibilityService.instance
            ?: return ActionResult.Failure("Accessibility Service not connected — enable it in Android Settings")
        if (privacyShieldActive(service)) {
            return ActionResult.Failure("Privacy Shield is active — screen inspection is blocked")
        }
        val nodes = service.getScreenNodes()
        if (nodes.isEmpty()) {
            return ActionResult.Success("No accessible UI elements detected on the current screen")
        }
        val listing = nodes.joinToString("\n") { node ->
            buildString {
                append("#${node.index}")
                node.text?.let { append(" text=\"$it\"") }
                node.contentDescription?.let { append(" desc=\"$it\"") }
                node.className?.let { append(" [$it]") }
                if (node.clickable) append(" clickable")
                if (node.editable) append(" editable")
                node.viewId?.let { append(" id=$it") }
            }
        }
        return ActionResult.Success("${nodes.size} UI element(s) on screen:\n$listing")
    }

    // -----------------------------------------------------------------------
    // Global navigation actions
    // -----------------------------------------------------------------------

    fun pressBack(): ActionResult =
        globalAction(AccessibilityService.GLOBAL_ACTION_BACK, "Back pressed")

    fun pressHome(): ActionResult =
        globalAction(AccessibilityService.GLOBAL_ACTION_HOME, "Home pressed")

    fun pressRecents(): ActionResult =
        globalAction(AccessibilityService.GLOBAL_ACTION_RECENTS, "Recents opened")

    fun scrollDown(): ActionResult =
        scrollCurrentFocus(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)

    fun scrollUp(): ActionResult =
        scrollCurrentFocus(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)

    private fun privacyShieldActive(service: CopilotAccessibilityService): Boolean {
        val packageName = service.contextProvider.snapshot.value.foregroundApp?.packageName
        return SensitiveAppGuard.isProtected(packageName)
    }

    private fun accessibilityPolicyFailure(): ActionResult.Failure? =
        AdvancedProtectionPolicy.automationUnavailableMessage(context)?.let(ActionResult::Failure)

    private fun globalAction(action: Int, successMsg: String): ActionResult {
        accessibilityPolicyFailure()?.let { return it }
        val service = CopilotAccessibilityService.instance
            ?: return ActionResult.Failure("Accessibility Service not connected — enable it in Android Settings")
        if (privacyShieldActive(service)) {
            return ActionResult.Failure("Privacy Shield is active — navigation is blocked")
        }
        return if (service.performGlobal(action))
            ActionResult.Success(successMsg)
        else
            ActionResult.Failure("Global action failed — accessibility permission may be needed")
    }

    private fun scrollCurrentFocus(direction: Int): ActionResult {
        accessibilityPolicyFailure()?.let { return it }
        val service = CopilotAccessibilityService.instance
            ?: return ActionResult.Failure("Accessibility Service not connected — enable it in Android Settings")
        if (privacyShieldActive(service)) {
            return ActionResult.Failure("Privacy Shield is active — scrolling is blocked")
        }
        val root = service.rootInActiveWindow
            ?: return ActionResult.Failure("No active window")
        return try {
            val scrollable = findScrollable(root)
                ?: return ActionResult.Failure("No scrollable element found")
            try {
                if (scrollable.performAction(direction))
                    ActionResult.Success("Scrolled")
                else
                    ActionResult.Failure("Scroll failed")
            } finally {
                if (scrollable !== root) scrollable.recycle()
            }
        } finally {
            root.recycle()
        }
    }

    private fun findScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        node ?: return null
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findScrollable(child)
            if (result != null) {
                if (result !== child) child.recycle()
                return result
            }
            child.recycle()
        }
        return null
    }

    private fun audioStreamFor(stream: AudioStreamArg): Int = when (stream) {
        AudioStreamArg.MUSIC -> AudioManager.STREAM_MUSIC
        AudioStreamArg.RING -> AudioManager.STREAM_RING
        AudioStreamArg.NOTIFICATION -> AudioManager.STREAM_NOTIFICATION
        AudioStreamArg.ALARM -> AudioManager.STREAM_ALARM
        AudioStreamArg.CALL -> AudioManager.STREAM_VOICE_CALL
    }

    fun currentVolumePercent(stream: AudioStreamArg): Int? = try {
        val androidStream = audioStreamFor(stream)
        val max = audioManager.getStreamMaxVolume(androidStream)
        if (max <= 0) null else audioManager.getStreamVolume(androidStream) * 100 / max
    } catch (e: Exception) {
        Timber.w(e, "currentVolumePercent failed")
        null
    }

    fun currentBrightnessPercent(): Int? = try {
        val value = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        value.coerceIn(0, 255) * 100 / 255
    } catch (e: Exception) {
        Timber.w(e, "currentBrightnessPercent failed")
        null
    }

    fun currentRingerMode(): RingerModeArg? = when (audioManager.ringerMode) {
        AudioManager.RINGER_MODE_SILENT -> RingerModeArg.SILENT
        AudioManager.RINGER_MODE_VIBRATE -> RingerModeArg.VIBRATE
        AudioManager.RINGER_MODE_NORMAL -> RingerModeArg.NORMAL
        else -> null
    }

    /**
     * Reads back device state after a successful state-changing tool and
     * returns a short verification note appended to the result, or null for
     * tools with no deterministic read-back (settings-panel intents, UI taps).
     */
    fun verifyStateChange(tool: String, args: Map<String, String>): String? = when (tool) {
        "setBrightness" -> {
            val expected = args["level"]?.toIntOrNull() ?: return null
            val actual = currentBrightnessPercent()
                ?: return "⚠ brightness change could not be verified"
            if (kotlin.math.abs(actual - expected) <= 3) {
                "✓ verified — brightness now $actual%"
            } else {
                "⚠ brightness reads $actual% (expected ~$expected%)"
            }
        }
        "setVolume" -> {
            val expected = args["level"]?.toIntOrNull() ?: return null
            val stream = args["stream"]?.uppercase()
                ?.let { runCatching { AudioStreamArg.valueOf(it) }.getOrNull() }
                ?: AudioStreamArg.MUSIC
            val actual = currentVolumePercent(stream)
                ?: return "⚠ volume change could not be verified"
            if (kotlin.math.abs(actual - expected) <= 3) {
                "✓ verified — ${stream.name.lowercase()} volume now $actual%"
            } else {
                "⚠ ${stream.name.lowercase()} volume reads $actual% (expected ~$expected%)"
            }
        }
        "setRingerMode" -> {
            val expected = args["mode"]?.uppercase()
                ?.let { runCatching { RingerModeArg.valueOf(it) }.getOrNull() }
                ?: return null
            val actual = currentRingerMode()
                ?: return "⚠ ringer mode could not be verified"
            if (actual == expected) {
                "✓ verified — ringer now ${actual.name.lowercase()}"
            } else {
                "⚠ ringer reads ${actual.name.lowercase()} (expected ${expected.name.lowercase()})"
            }
        }
        "setDoNotDisturb" -> {
            val enabled = args["enabled"]?.trim()?.lowercase() in setOf("true", "1", "yes", "on")
            val nm = context.getSystemService(NotificationManager::class.java)
                ?: return null
            val actualEnabled =
                nm.currentInterruptionFilter == NotificationManager.INTERRUPTION_FILTER_NONE
            if (actualEnabled == enabled) {
                "✓ verified — DND ${if (enabled) "on" else "off"}"
            } else {
                "⚠ DND reads ${if (actualEnabled) "on" else "off"}"
            }
        }
        else -> null
    }

    companion object {
        val TOOL_RISKS = mapOf(
            "setWifi" to RiskTier.CONFIRM,
            "setBluetooth" to RiskTier.CONFIRM,
            "setBrightness" to RiskTier.CONFIRM,
            "setDoNotDisturb" to RiskTier.IRREVERSIBLE,
            "setAirplaneMode" to RiskTier.IRREVERSIBLE,
            "setRingerMode" to RiskTier.CONFIRM,
            "setVolume" to RiskTier.CONFIRM,
            "launchApp" to RiskTier.CONFIRM,
            "findApp" to RiskTier.SAFE,
            "startCopilotService" to RiskTier.CONFIRM,
            "stopCopilotService" to RiskTier.CONFIRM,
            "clickText" to RiskTier.CONFIRM,
            "clickElement" to RiskTier.CONFIRM,
            "typeText" to RiskTier.CONFIRM,
            "pressBack" to RiskTier.SAFE,
            "pressHome" to RiskTier.SAFE,
            "pressRecents" to RiskTier.SAFE,
            "scrollDown" to RiskTier.SAFE,
            "scrollUp" to RiskTier.SAFE,
        )
    }
}

enum class RingerModeArg { SILENT, VIBRATE, NORMAL }
enum class AudioStreamArg { MUSIC, RING, NOTIFICATION, ALARM, CALL }

data class AppInfo(val packageName: String, val label: String)
