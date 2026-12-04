package com.copilot.android.agent.device

import com.copilot.android.agent.content.ContentAgent
import com.copilot.android.core.RiskTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single dispatch point for all device-action tool invocations.
 *
 * Used by [com.copilot.android.agent.orchestrator.AgentRunner] to execute
 * actions the model has requested (after the confirmation gate) and by
 * [com.copilot.android.agent.workflow.WorkflowAgent] for workflow replay.
 *
 * All [execute] calls run on [Dispatchers.IO] because the underlying tools
 * perform binder / ContentResolver / AudioManager calls.
 */
@Singleton
class DeviceActionExecutor @Inject constructor(
    private val systemSettingsTools: SystemSettingsTools,
    private val contactsTools: ContactsCallsSmsTools,
    private val mediaNotificationTools: MediaNotificationTools,
    private val contentAgent: ContentAgent?,
    private val deviceInfoTools: DeviceInfoTools? = null,
) {
    constructor(
        systemSettingsTools: SystemSettingsTools,
        contactsTools: ContactsCallsSmsTools,
        mediaNotificationTools: MediaNotificationTools,
    ) : this(systemSettingsTools, contactsTools, mediaNotificationTools, null)
    /**
     * Executes [toolName] with stringly-typed [args].
     * Returns [ActionResult.Failure] for unknown tools or missing required args.
     */
    suspend fun execute(toolName: String, args: Map<String, String>): ActionResult {
        val canonical = ALIASES[toolName] ?: toolName
        return withContext(Dispatchers.IO) {
            try {
                dispatch(canonical, args)
            } catch (e: Exception) {
                Timber.e(e, "Tool execution failed: %s", canonical)
                ActionResult.Failure("Tool '$canonical' failed: ${e.message}", e)
            }
        }
    }

    /** Risk tier for a tool name (aliases resolved). Unknown tools default to IRREVERSIBLE. */
    fun riskFor(toolName: String): RiskTier {
        val canonical = ALIASES[toolName] ?: toolName
        return TOOL_RISKS[canonical] ?: RiskTier.IRREVERSIBLE
    }

    fun isKnownTool(toolName: String): Boolean {
        val canonical = ALIASES[toolName] ?: toolName
        return canonical in TOOL_RISKS
    }

    // -----------------------------------------------------------------------
    // Dispatch
    // -----------------------------------------------------------------------

    private suspend fun dispatch(tool: String, args: Map<String, String>): ActionResult = when (tool) {
        // System settings
        "setWifi" -> systemSettingsTools.setWifi(args.bool("enabled"))
        "setBluetooth" -> systemSettingsTools.setBluetooth(args.bool("enabled"))
        "setBrightness" -> systemSettingsTools.setBrightness(args.int("level", 50))
        "setDoNotDisturb" -> systemSettingsTools.setDoNotDisturb(args.bool("enabled"))
        "setAirplaneMode" -> systemSettingsTools.setAirplaneMode(args.bool("enabled"))
        "setRingerMode" -> systemSettingsTools.setRingerMode(args.enum("mode", RingerModeArg.NORMAL))
        "setVolume" -> systemSettingsTools.setVolume(
            args.int("level", 50),
            args.enum("stream", AudioStreamArg.MUSIC),
        )
        "launchApp" -> (args["packageName"] ?: args["appName"])
            ?.takeIf { it.isNotBlank() }
            ?.let { systemSettingsTools.launchApp(it) }
            ?: ActionResult.Failure("Missing required arg: packageName")
        "startCopilotService" -> systemSettingsTools.setCopilotServiceRunning(true)
        "stopCopilotService" -> systemSettingsTools.setCopilotServiceRunning(false)
        "findApp" -> {
            val query = args["query"] ?: return ActionResult.Failure("Missing required arg: query")
            val apps = systemSettingsTools.findAppByName(query)
            if (apps.isEmpty()) ActionResult.Success("No installed apps found matching '$query'")
            else ActionResult.Success(apps.joinToString("; ") { "${it.label} (${it.packageName})" })
        }
        "clickText" -> {
            val text = args["text"] ?: return ActionResult.Failure("Missing required arg: text")
            systemSettingsTools.clickText(text)
        }
        "clickElement" -> systemSettingsTools.clickElement(
            text = args["text"],
            contentDescription = args["contentDescription"],
            viewId = args["viewId"],
        )
        "typeText" -> {
            val text = args["text"] ?: return ActionResult.Failure("Missing required arg: text")
            systemSettingsTools.typeText(text)
        }
        "pressBack" -> systemSettingsTools.pressBack()
        "pressHome" -> systemSettingsTools.pressHome()
        "pressRecents" -> systemSettingsTools.pressRecents()
        "scrollDown" -> systemSettingsTools.scrollDown()
        "scrollUp" -> systemSettingsTools.scrollUp()

        // Contacts / calls / SMS
        "searchContacts" -> {
            val query = args["query"] ?: return ActionResult.Failure("Missing required arg: query")
            val contacts = contactsTools.searchContacts(query)
            if (contacts.isEmpty()) {
                ActionResult.Success("No contacts found for '$query'")
            } else {
                val summary = contacts.take(5).joinToString("; ") { contact ->
                    val number = contact.primaryNumber ?: "no number"
                    "${contact.displayName} ($number)"
                }
                ActionResult.Success("Found ${contacts.size} contact(s): $summary")
            }
        }
        "makeCall" -> {
            val number = args["phoneNumber"] ?: return ActionResult.Failure("Missing required arg: phoneNumber")
            contactsTools.makeCall(number, args.intOrNull("subscriptionId"))
        }
        "sendSms" -> {
            val number = args["phoneNumber"] ?: return ActionResult.Failure("Missing required arg: phoneNumber")
            val message = args["message"] ?: return ActionResult.Failure("Missing required arg: message")
            contactsTools.sendSms(number, message, args.intOrNull("subscriptionId"))
        }
        "getAvailableSims" -> {
            val sims = contactsTools.getAvailableSims()
            if (sims.isEmpty()) ActionResult.Success("No SIM cards detected")
            else ActionResult.Success(sims.joinToString("; ") { "${it.displayName} (sub ${it.subscriptionId})" })
        }

        // Media
        "play" -> mediaNotificationTools.play()
        "pause" -> mediaNotificationTools.pause()
        "skipNext" -> mediaNotificationTools.skipNext()
        "skipPrevious" -> mediaNotificationTools.skipPrevious()
        "getPlayingInfo" -> {
            val info = mediaNotificationTools.getPlayingInfo()
            if (info == null) ActionResult.Success("No media currently playing")
            else ActionResult.Success("Now playing: ${info.title} — ${info.artist} (${if (info.isPlaying) "playing" else "paused"})")
        }

        // Notifications
        "readNotifications" -> {
            val list = mediaNotificationTools.readNotifications()
            if (list.isEmpty()) ActionResult.Success("No notifications")
            else ActionResult.Success(
                list.take(10).joinToString("; ") { "[${it.appLabel}] ${it.title}: ${it.content}" }
            )
        }
        "dismissNotification" -> {
            val key = args["key"] ?: return ActionResult.Failure("Missing required arg: key")
            mediaNotificationTools.dismissNotification(key)
        }
        "replyToNotification" -> {
            val key = args["key"] ?: return ActionResult.Failure("Missing required arg: key")
            val reply = args["reply"] ?: return ActionResult.Failure("Missing required arg: reply")
            mediaNotificationTools.replyToNotification(key, reply)
        }
        "undoLast" -> UndoJournal.undoLast()

        // Content enrichment
        "describeScreen" -> {
            val agent = contentAgent
                ?: return ActionResult.Failure("Content agent is not available")
            ActionResult.Success(agent.describeScreen())
        }
        "proofreadText" -> {
            val text = args["text"] ?: return ActionResult.Failure("Missing required arg: text")
            val agent = contentAgent
                ?: return ActionResult.Failure("Content agent is not available")
            val result = agent.proofreadText(text)
            if (result.wasChanged) ActionResult.Success("Suggested: ${result.correctedText}")
            else ActionResult.Success("No grammar or spelling issues found.")
        }
        "summariseText" -> {
            val text = args["text"] ?: return ActionResult.Failure("Missing required arg: text")
            val instruction = args["instruction"] ?: "Summarise concisely:"
            val agent = contentAgent
                ?: return ActionResult.Failure("Content agent is not available")
            ActionResult.Success(agent.summariseText(text, instruction))
        }

        // Web grounding (Google Search + URL context)
        "webSearch" -> {
            val query = args["query"] ?: return ActionResult.Failure("Missing required arg: query")
            val agent = contentAgent
                ?: return ActionResult.Failure("Content agent is not available")
            ActionResult.Success(agent.webSearch(query))
        }
        "readWebPage" -> {
            val url = args["url"] ?: return ActionResult.Failure("Missing required arg: url")
            val agent = contentAgent
                ?: return ActionResult.Failure("Content agent is not available")
            ActionResult.Success(agent.readWebPage(url))
        }

        // Low-level device APIs
        "getDeviceInfo" -> deviceInfo(DeviceInfoTools::getDeviceInfo)
        "getBatteryStatus" -> deviceInfo(DeviceInfoTools::getBatteryStatus)
        "getNetworkStatus" -> deviceInfo(DeviceInfoTools::getNetworkStatus)
        "getStorageStatus" -> deviceInfo(DeviceInfoTools::getStorageStatus)
        "getCurrentDateTime" -> deviceInfo(DeviceInfoTools::getCurrentDateTime)
        "copyToClipboard" -> {
            val text = args["text"] ?: return ActionResult.Failure("Missing required arg: text")
            deviceInfo { it.copyToClipboard(text) }
        }
        "getClipboardText" -> deviceInfo(DeviceInfoTools::getClipboardText)
        "vibrateDevice" -> deviceInfo { it.vibrateDevice(args.int("durationMs", 200)) }
        "getCurrentLocation" ->
            deviceInfoTools?.getCurrentLocation()
                ?: ActionResult.Failure("Device info tools are not available")

        else -> ActionResult.Failure("Unknown tool: $tool")
    }

    private fun deviceInfo(block: (DeviceInfoTools) -> ActionResult): ActionResult =
        deviceInfoTools?.let(block)
            ?: ActionResult.Failure("Device info tools are not available")

    // -----------------------------------------------------------------------
    // Arg helpers
    // -----------------------------------------------------------------------

    private fun Map<String, String>.bool(key: String, default: Boolean = false): Boolean =
        this[key]?.equals("true", ignoreCase = true) ?: default

    private fun Map<String, String>.int(key: String, default: Int): Int =
        this[key]?.toIntOrNull() ?: default

    private fun Map<String, String>.intOrNull(key: String): Int? =
        this[key]?.toIntOrNull()

    private inline fun <reified T : Enum<T>> Map<String, String>.enum(
        key: String,
        default: T,
    ): T = this[key]?.let { raw ->
        enumValues<T>().firstOrNull { it.name.equals(raw, ignoreCase = true) }
    } ?: default

    companion object {
        /** Canonical tool names → risk tier. Aliases share the canonical entry's risk. */
        val TOOL_RISKS: Map<String, RiskTier> = buildMap {
            putAll(SystemSettingsTools.TOOL_RISKS)
            putAll(ContactsCallsSmsTools.TOOL_RISKS)
            putAll(DeviceInfoTools.TOOL_RISKS)
            put("webSearch", RiskTier.SAFE)
            put("readWebPage", RiskTier.SAFE)
            put("play", RiskTier.SAFE)
            put("pause", RiskTier.SAFE)
            put("skipNext", RiskTier.SAFE)
            put("skipPrevious", RiskTier.SAFE)
            put("getPlayingInfo", RiskTier.SAFE)
            put("readNotifications", RiskTier.SAFE)
            put("dismissNotification", RiskTier.SAFE)
            put("replyToNotification", RiskTier.IRREVERSIBLE)
            put("getAvailableSims", RiskTier.SAFE)
            put("undoLast", RiskTier.SAFE)
            put("describeScreen", RiskTier.SAFE)
            put("proofreadText", RiskTier.SAFE)
            put("summariseText", RiskTier.SAFE)
        }

        /** Alternate names used by saved workflows / older prompts. */
        private val ALIASES = mapOf(
            "mediaPlay" to "play",
            "mediaPause" to "pause",
            "mediaNext" to "skipNext",
            "mediaPrevious" to "skipPrevious",
        )
    }
}
