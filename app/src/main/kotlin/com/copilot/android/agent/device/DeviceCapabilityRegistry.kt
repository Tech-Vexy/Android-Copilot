package com.copilot.android.agent.device

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import com.copilot.android.core.googleauth.GoogleAuthManager
import com.copilot.android.core.shizuku.ShizukuManager
import com.copilot.android.service.CopilotDeviceAdminReceiver
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Device Capability Registry — the agent-facing map of what Android Copilot
 * can do natively, without going through simulated UI interaction.
 *
 * Each [CapabilityGroup] describes a family of typed device capabilities
 * (audio, connectivity, apps, notifications, ...) implemented by the existing
 * `agent/device` tool executors and dispatched through
 * [DeviceActionExecutor]. The registry adds what raw tool dispatch lacks:
 *
 *  - **Discovery** — [describeForPrompt] renders a compact capability summary
 *    the inference engine can inject into the system prompt so the model
 *    knows which native operations exist before it plans.
 *  - **Privilege awareness** — [isDeviceOwner]/[isProfileOwner] expose the
 *    Level-2 deployment state (DevicePolicyManager). [PRIVILEGED_TOOLS]
 *    gates capabilities that only work when the app is device/profile owner;
 *    on a standard install they are reported as unavailable rather than
 *    failing at execution time.
 *
 * Level 3 (custom ROM / system image) is intentionally out of scope: nothing
 * here depends on hidden APIs or signature permissions.
 */
@Singleton
class DeviceCapabilityRegistry @Inject constructor(
    @ApplicationContext private val context: Context,
    private val deviceActionExecutor: DeviceActionExecutor,
    private val shizukuManager: ShizukuManager? = null,
    private val googleAuthManager: GoogleAuthManager? = null,
) {

    /** A discoverable family of device capabilities. */
    data class CapabilityGroup(
        val id: String,
        val description: String,
        val tools: Set<String>,
        val requiredPermissions: List<String> = emptyList(),
        /** True when execution needs device/profile owner rights. */
        val privileged: Boolean = false,
    )

    val groups: List<CapabilityGroup> = listOf(
        CapabilityGroup(
            id = "device.connectivity",
            description = "Wi-Fi, Bluetooth, mobile data and airplane mode",
            tools = setOf("setWifi", "setBluetooth", "setAirplaneMode"),
        ),
        CapabilityGroup(
            id = "device.audio",
            description = "Ringer mode, media volume, vibration",
            tools = setOf("setRingerMode", "setVolume", "vibrateDevice"),
        ),
        CapabilityGroup(
            id = "device.display.power",
            description = "Screen brightness, screen on/off (on/off need Shizuku)",
            tools = setOf("setBrightness", "turnScreenOn", "turnScreenOff"),
        ),
        CapabilityGroup(
            id = "device.notifications.dnd",
            description = "Do Not Disturb and notification shade actions",
            tools = setOf(
                "setDoNotDisturb", "readNotifications", "dismissNotification",
                "triggerNotificationAction",
            ),
        ),
        CapabilityGroup(
            id = "device.apps",
            description = "Find, launch and disambiguate installed applications",
            tools = setOf("launchApp", "findApp"),
        ),
        CapabilityGroup(
            id = "device.telephony",
            description = "Calls and SMS (requires runtime permissions)",
            tools = setOf("makeCall", "sendSms", "getAvailableSims", "searchContacts"),
            requiredPermissions = listOf(
                android.Manifest.permission.CALL_PHONE,
                android.Manifest.permission.SEND_SMS,
                android.Manifest.permission.READ_CONTACTS,
            ),
        ),
        CapabilityGroup(
            id = "device.media",
            description = "Media playback control and now-playing info",
            tools = setOf("play", "pause", "skipNext", "skipPrevious", "getPlayingInfo"),
        ),
        CapabilityGroup(
            id = "device.info",
            description = "Battery, network, storage, clock, clipboard, memory diagnostics",
            tools = setOf(
                "getDeviceInfo", "getBatteryStatus", "getNetworkStatus",
                "diagnoseNetwork", "getDevicePolicyStatus", "freeMemory",
                "getStorageStatus", "getCurrentDateTime", "getClipboardText",
                "copyToClipboard",
            ),
        ),
        CapabilityGroup(
            id = "device.ui",
            description = "Accessibility-backed UI interaction (last resort)",
            tools = setOf(
                "describeScreen", "inspectScreen", "clickText", "clickElement", "typeText",
                "pressBack", "pressHome", "pressRecents", "scrollUp", "scrollDown",
            ),
        ),
        CapabilityGroup(
            id = "device.web",
            description = "Web search and page reading",
            tools = setOf("webSearch", "readWebPage"),
        ),
        CapabilityGroup(
            id = "device.shizuku",
            description = "Privileged shell-level diagnostics via Shizuku (requires Shizuku app running)",
            tools = setOf(
                "shizukuStatus", "deepDiagnostics", "listUserPackages",
                "listProcesses", "getSystemProperty", "forceStopApp",
                "getAppOps", "grantRuntimePermission", "revokeRuntimePermission",
                "getSystemSetting", "putSystemSetting",
                "getAppStandbyBucket", "setAppStandbyBucket",
            ),
        ),
        CapabilityGroup(
            id = "device.copilot",
            description = "Copilot service lifecycle",
            tools = setOf("startCopilotService", "stopCopilotService"),
        ),
        CapabilityGroup(
            id = "assistant.code",
            description = "Cloud Python sandbox for calculations and data processing",
            tools = setOf("executeCode"),
        ),
        CapabilityGroup(
            id = "assistant.files",
            description = "Search and read text files inside the user-indexed folder",
            tools = setOf("fileIndexStatus", "searchFiles", "readIndexedFile", "reindexFiles"),
        ),
        CapabilityGroup(
            id = "assistant.google",
            description = "Google Workspace: Calendar, Gmail, Docs, Sheets, Slides and YouTube " +
                "(requires a connected Google account in Settings)",
            tools = setOf(
                "googleAuthStatus", "googleDisconnect",
                "googleCalendarList", "googleCalendarCreate", "googleCalendarDelete",
                "gmailSearch", "gmailRead", "gmailSend",
                "googleDocsCreate", "googleDocsRead",
                "googleSheetsRead", "googleSheetsAppend",
                "googleSlidesCreate", "youtubeSearch",
            ),
        ),
        CapabilityGroup(
            id = "device.admin",
            description = "Device admin status, screen lock, reboot, shutdown and wipe " +
                "(needs device admin, device/profile owner, or Shizuku depending on the tool)",
            tools = setOf(
                "getDeviceAdminStatus", "lockScreen", "rebootDevice",
                "shutdownDevice", "wipeDevice",
            ),
            privileged = true,
        ),
    )

    /** Tools that additionally require device/profile owner rights to succeed. */
    private val privilegedTools: Set<String> = emptySet()

    // ------------------------------------------------------------------
    // Level-2 privilege detection (DevicePolicyManager)
    // ------------------------------------------------------------------

    private val devicePolicyManager: DevicePolicyManager?
        get() = context.getSystemService(DevicePolicyManager::class.java)

    fun isDeviceOwner(): Boolean =
        devicePolicyManager?.isDeviceOwnerApp(context.packageName) == true

    fun isProfileOwner(): Boolean =
        devicePolicyManager?.isProfileOwnerApp(context.packageName) == true

    /** Whether the user has activated Copilot's device-admin receiver. */
    fun isAdminActive(): Boolean =
        devicePolicyManager?.isAdminActive(
            ComponentName(context, CopilotDeviceAdminReceiver::class.java),
        ) == true

    /** Deployment level this install can currently reach. */
    fun deploymentLevel(): Int = when {
        isDeviceOwner() -> 2
        isProfileOwner() -> 2
        else -> 1
    }

    /**
     * Whether [toolName] is currently executable given privilege level.
     * Shizuku-bridge tools additionally require the bridge to be live
     * (bound UserService); `shizukuStatus` stays available so the agent can
     * still report why the bridge is down.
     */
    fun isToolAvailable(toolName: String): Boolean {
        // Device-admin tools have per-tool privilege requirements that don't
        // map onto the device/profile-owner gate used by [privilegedTools].
        when (toolName) {
            "getDeviceAdminStatus" -> return true
            "lockScreen" ->
                if (!isAdminActive() && shizukuManager?.isReady() != true) return false
            "rebootDevice" ->
                if (!isDeviceOwner() && shizukuManager?.isReady() != true) return false
            "shutdownDevice" ->
                if (shizukuManager?.isReady() != true) return false
            "wipeDevice" ->
                if (!isDeviceOwner() && !isProfileOwner()) return false
            // Screen on/off go through the Shizuku shell bridge.
            "turnScreenOn", "turnScreenOff" ->
                if (shizukuManager?.isReady() != true) return false
        }
        val group = groups.firstOrNull { toolName in it.tools }
        if (group?.id == "device.shizuku" && toolName != "shizukuStatus") {
            return shizukuManager?.isReady() == true
        }
        // Workspace tools need a connected Google account; status/disconnect
        // stay reachable so the agent can diagnose and fix the connection.
        if (group?.id == "assistant.google" && toolName != "googleAuthStatus") {
            if (googleAuthManager?.connected?.value != true) return false
        }
        if (toolName !in privilegedTools) return true
        return isDeviceOwner() || isProfileOwner()
    }

    /**
     * Compact, prompt-injectable summary of native capabilities. Injected into
     * the system context so the model prefers deterministic tool calls over
     * UI automation.
     */
    fun describeForPrompt(): String = buildString {
        appendLine("=== NATIVE DEVICE CAPABILITIES ===")
        appendLine("Deployment level: ${deploymentLevel()} (1=standard app, 2=device/profile owner)")
        appendLine(
            "Device admin receiver: " +
                if (isAdminActive()) "active" else "inactive (lockScreen needs it or Shizuku)",
        )
        shizukuManager?.let { mgr ->
            appendLine("Shizuku bridge: ${mgr.state.value} (uid=${mgr.shellUid() ?: "n/a"})")
        }
        groups.forEach { group ->
            val unavailable = group.tools.any { !isToolAvailable(it) }
            val shizukuDown = group.id == "device.shizuku" &&
                shizukuManager?.isReady() != true
            append("- ${group.id}: ${group.description}")
            if (group.requiredPermissions.isNotEmpty()) {
                append(" [needs: ${group.requiredPermissions.joinToString()}]")
            }
            if (unavailable) {
                append(
                    when {
                        shizukuDown -> " [requires Shizuku — unavailable]"
                        group.id == "assistant.google" ->
                            " [Google account not connected — connect in Settings]"
                        group.id == "device.admin" ->
                            " [needs device admin/owner or Shizuku — partially unavailable]"
                        else -> " [requires device owner — unavailable]"
                    },
                )
            }
            appendLine()
        }
        appendLine("Prefer native tools over accessibility UI actions when possible.")
        appendLine("=== END CAPABILITIES ===")
    }

    /** All tool names the registry considers known (for prompt/tool wiring). */
    fun allTools(): Set<String> = groups.flatMap { it.tools }.toSet()

    /**
     * Executes a tool through [DeviceActionExecutor] after the privilege
     * gate. Privileged tools on a non-owner install fail fast with a clear
     * message instead of a confusing framework error.
     */
    suspend fun execute(toolName: String, args: Map<String, String>): ActionResult {
        if (!isToolAvailable(toolName)) {
            return ActionResult.Failure(
                "Tool '$toolName' requires elevated privileges " +
                    "(device admin, device/profile owner, or Shizuku)",
            )
        }
        return deviceActionExecutor.execute(toolName, args)
    }
}
