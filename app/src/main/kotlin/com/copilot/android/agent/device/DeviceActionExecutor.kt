package com.copilot.android.agent.device

import com.copilot.android.agent.content.ContentAgent
import com.copilot.android.agent.files.FilesIndexManager
import com.copilot.android.agent.google.GoogleWorkspaceAgent
import com.copilot.android.core.ChoiceOption
import com.copilot.android.core.admin.DeviceAdminManager
import com.copilot.android.core.Contact
import com.copilot.android.core.RiskTier
import com.copilot.android.core.telemetry.AgentTracing
import com.copilot.android.data.db.AuditLogWriter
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
    private val toolTelemetry: ToolTelemetry? = null,
    private val shellTools: ShellTools? = null,
    private val deviceAdminManager: DeviceAdminManager? = null,
    private val auditLog: AuditLogWriter? = null,
    private val filesIndexManager: FilesIndexManager? = null,
    private val googleWorkspaceAgent: GoogleWorkspaceAgent? = null,
) {
    constructor(
        systemSettingsTools: SystemSettingsTools,
        contactsTools: ContactsCallsSmsTools,
        mediaNotificationTools: MediaNotificationTools,
    ) : this(systemSettingsTools, contactsTools, mediaNotificationTools, null)

    init {
        // UndoJournal stores replayable (tool, args) specs — including ones
        // rehydrated after process death — so it needs a live dispatcher back
        // into the concrete tool implementations.
        UndoJournal.restoreHandler = { tool, args -> restoreUndoSpec(tool, args) }
    }

    private suspend fun restoreUndoSpec(tool: String, args: Map<String, String>): ActionResult =
        when (tool) {
            "setBrightness" -> systemSettingsTools.setBrightness(
                args["level"]?.toIntOrNull() ?: 50,
                recordUndo = false,
            )
            "setRingerMode" -> {
                val mode = args["mode"]?.let { raw ->
                    enumValues<RingerModeArg>().firstOrNull { it.name.equals(raw, true) }
                } ?: return ActionResult.Failure("Unknown ringer mode '${args["mode"]}'")
                systemSettingsTools.setRingerMode(mode, recordUndo = false)
            }
            "setVolume" -> {
                val stream = args["stream"]?.let { raw ->
                    enumValues<AudioStreamArg>().firstOrNull { it.name.equals(raw, true) }
                } ?: AudioStreamArg.MUSIC
                systemSettingsTools.setVolume(
                    args["level"]?.toIntOrNull() ?: 50,
                    stream,
                    recordUndo = false,
                )
            }
            else -> ActionResult.Failure("No restore path for '$tool'")
        }

    /**
     * Executes [toolName] with stringly-typed [args].
     * Returns [ActionResult.Failure] for unknown tools or missing required args.
     */
    suspend fun execute(toolName: String, args: Map<String, String>): ActionResult {
        val canonical = ALIASES[toolName] ?: toolName
        return AgentTracing.span(
            name = "execute_tool $canonical",
            operation = "gen_ai.execute_tool",
            data = mapOf(
                "gen_ai.operation.name" to "execute_tool",
                "gen_ai.tool.name" to canonical,
                "gen_ai.tool.call.arguments" to
                    AgentTracing.truncateForSpan(org.json.JSONObject(args).toString(), 1_000),
                "tool.risk" to riskFor(canonical).name,
            ),
        ) { ctx ->
            executeInternal(canonical, args).also { result ->
                ctx.span?.let { span ->
                    span.setData("tool.success", result is ActionResult.Success)
                    span.setData(
                        "gen_ai.tool.call.result",
                        AgentTracing.truncateForSpan(
                            when (result) {
                                is ActionResult.Success -> result.message
                                is ActionResult.Failure -> result.message
                            },
                        ),
                    )
                }
            }
        }
    }

    private suspend fun executeInternal(canonical: String, args: Map<String, String>): ActionResult {
        val start = System.currentTimeMillis()
        val result = withContext(Dispatchers.IO) {
            try {
                dispatch(canonical, args)
            } catch (e: Exception) {
                Timber.e(e, "Tool execution failed: %s", canonical)
                ActionResult.Failure("Tool '$canonical' failed: ${e.message}", e)
            }
        }
        toolTelemetry?.record(
            canonical,
            success = result is ActionResult.Success,
            durationMs = System.currentTimeMillis() - start,
        )
        auditLog?.record(
            toolName = canonical,
            args = args,
            success = result is ActionResult.Success,
            resultSummary = when (result) {
                is ActionResult.Success -> result.message
                is ActionResult.Failure -> result.message
            },
            riskTier = riskFor(canonical),
        )
        // Post-action verification: read back state for tools that support it
        // and surface the outcome to the model so it can react to drift.
        if (result is ActionResult.Success) {
            val note = runCatching {
                systemSettingsTools.verifyStateChange(canonical, args)
            }.getOrNull()
            if (note != null) return ActionResult.Success("${result.message}\n$note")
        }
        return result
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
    // Disambiguation
    // -----------------------------------------------------------------------

    /**
     * Inspects tool args for ambiguity that requires a user choice before the
     * action can run safely: contact names matching multiple people, missing
     * SIM selection on multi-SIM devices, and app names matching multiple
     * installed apps.
     *
     * Returns [Disambiguation.Ready] with possibly-updated args when the call
     * can proceed, [Disambiguation.ChoiceNeeded] when the user must pick, or
     * [Disambiguation.Invalid] when the referenced entity does not exist.
     */
    suspend fun disambiguate(toolName: String, args: Map<String, String>): Disambiguation {
        val canonical = ALIASES[toolName] ?: toolName
        return withContext(Dispatchers.IO) {
            when (canonical) {
                "makeCall", "sendSms" -> disambiguateCallOrSms(canonical, args)
                "launchApp" -> disambiguateLaunchApp(args)
                else -> Disambiguation.Ready(args)
            }
        }
    }

    private fun disambiguateCallOrSms(tool: String, args: Map<String, String>): Disambiguation {
        val rawTarget = args["phoneNumber"]?.takeIf { it.isNotBlank() }
            ?: return Disambiguation.Invalid("Missing phone number or contact name")

        var resolved = args
        if (!rawTarget.looksLikePhoneNumber()) {
            val contacts = contactsTools.searchContacts(rawTarget)
            when {
                contacts.isEmpty() ->
                    return Disambiguation.Invalid("No contacts found matching '$rawTarget'")
                contacts.size > 1 -> {
                    val options = contacts.mapNotNull { contact ->
                        val number = contact.primaryNumber ?: return@mapNotNull null
                        ChoiceOption(
                            id = "contact|${contact.id}|$number",
                            label = contact.displayName,
                            detail = number,
                        )
                    }
                    if (options.isEmpty()) {
                        return Disambiguation.Invalid("Matched contacts have no phone numbers")
                    }
                    return Disambiguation.ChoiceNeeded(
                        question = "Which '$rawTarget' did you mean?",
                        options = options,
                    ) { optionId ->
                        val parts = optionId.split("|")
                        if (parts.size == 3 && parts[0] == "contact") {
                            resolved + ("phoneNumber" to parts[2])
                        } else null
                    }
                }
                else -> {
                    val number = contacts.first().primaryNumber
                        ?: return Disambiguation.Invalid("Contact '${contacts.first().displayName}' has no phone number")
                    resolved = resolved + ("phoneNumber" to number)
                }
            }
        }

        // Multi-SIM devices need an explicit subscription choice.
        if (resolved["subscriptionId"].isNullOrBlank()) {
            val sims = contactsTools.getAvailableSims()
            if (sims.size > 1) {
                return Disambiguation.ChoiceNeeded(
                    question = "Which SIM should I use for ${if (tool == "makeCall") "the call" else "the SMS"}?",
                    options = sims.map { sim ->
                        ChoiceOption(
                            id = "sim|${sim.subscriptionId}",
                            label = sim.displayName,
                            detail = sim.carrierName.ifBlank { "SIM ${sim.slotIndex + 1}" },
                        )
                    },
                ) { optionId ->
                    val parts = optionId.split("|")
                    if (parts.size == 2 && parts[0] == "sim") {
                        resolved + ("subscriptionId" to parts[1])
                    } else null
                }
            }
        }

        return Disambiguation.Ready(resolved)
    }

    private fun disambiguateLaunchApp(args: Map<String, String>): Disambiguation {
        val query = (args["packageName"] ?: args["appName"])?.takeIf { it.isNotBlank() }
            ?: return Disambiguation.Ready(args)

        // An installed package name needs no resolution.
        if (systemSettingsTools.isInstalledPackage(query)) {
            return Disambiguation.Ready(args)
        }

        val matches = systemSettingsTools.findAppByName(query)
        return when {
            matches.isEmpty() -> Disambiguation.Ready(args) // launchApp reports the failure
            matches.size == 1 -> Disambiguation.Ready(args + ("packageName" to matches.first().packageName))
            else -> Disambiguation.ChoiceNeeded(
                question = "Which app did you mean?",
                options = matches.map { app ->
                    ChoiceOption(
                        id = "app|${app.packageName}",
                        label = app.label,
                        detail = app.packageName,
                    )
                },
            ) { optionId ->
                val pkg = optionId.removePrefix("app|")
                if (pkg != optionId) args + ("packageName" to pkg) else null
            }
        }
    }

    // -----------------------------------------------------------------------
    // Dispatch
    // -----------------------------------------------------------------------

    private suspend fun dispatch(tool: String, args: Map<String, String>): ActionResult = when (tool) {
        // System settings
        "setWifi" -> systemSettingsTools.setWifi(args.bool("enabled"))
        "setBluetooth" -> systemSettingsTools.setBluetooth(args.bool("enabled"))
        "setBrightness" -> systemSettingsTools.setBrightness(args.int("level", 50))
        "turnScreenOn" ->
            shellTools?.turnScreenOn()
                ?: ActionResult.Failure("Shizuku tools are not available")
        "turnScreenOff" ->
            shellTools?.turnScreenOff()
                ?: ActionResult.Failure("Shizuku tools are not available")
        "setDoNotDisturb" -> systemSettingsTools.setDoNotDisturb(args.bool("enabled"))
        "setAirplaneMode" -> systemSettingsTools.setAirplaneMode(args.bool("enabled"))
        "setRingerMode" -> systemSettingsTools.setRingerMode(args.enum("mode", RingerModeArg.NORMAL))
        "setVolume" -> systemSettingsTools.setVolume(
            args.int("level", 50),
            args.enum("stream", AudioStreamArg.MUSIC),
        )
        "launchApp" -> (args["packageName"] ?: args["appName"])
            ?.takeIf { it.isNotBlank() }
            ?.let { target ->
                // Reclaim memory first when the device is under pressure so the
                // target app actually gets scheduled.
                val reclaimNote = deviceInfoTools?.reclaimMemoryIfLow()
                val result = systemSettingsTools.launchApp(target)
                if (reclaimNote != null && result is ActionResult.Success) {
                    ActionResult.Success("$reclaimNote\n${result.message}")
                } else {
                    result
                }
            }
            ?: ActionResult.Failure("Missing required arg: packageName")
        "startCopilotService" -> systemSettingsTools.setCopilotServiceRunning(true)
        "stopCopilotService" -> systemSettingsTools.setCopilotServiceRunning(false)

        // Device admin / power control
        "getDeviceAdminStatus" -> deviceAdmin(DeviceAdminManager::statusReport)
        "lockScreen" -> deviceAdmin(DeviceAdminManager::lockScreen)
        "rebootDevice" -> deviceAdmin(DeviceAdminManager::reboot)
        "shutdownDevice" -> deviceAdmin(DeviceAdminManager::shutdown)
        "wipeDevice" -> deviceAdmin(DeviceAdminManager::wipeData)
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
        "inspectScreen" -> systemSettingsTools.inspectScreen()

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
        "getPlayingInfo" -> mediaNotificationTools.getPlayingInfo()

        // Notifications
        "readNotifications" -> {
            val list = mediaNotificationTools.readNotifications()
            if (list.isEmpty()) ActionResult.Success("No notifications")
            else ActionResult.Success(
                list.take(10).joinToString("; ") { n ->
                    buildString {
                        append("[${n.appLabel}] ${n.title}: ${n.content}")
                        if (n.actionLabels.isNotEmpty()) {
                            append(" (actions: ${n.actionLabels.joinToString("/")})")
                        }
                        if (n.hasRemoteInput) append(" (inline reply)")
                    }
                },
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
        "triggerNotificationAction" -> {
            val key = args["key"] ?: return ActionResult.Failure("Missing required arg: key")
            val label = args["action"] ?: args["actionLabel"]
                ?: return ActionResult.Failure("Missing required arg: action")
            mediaNotificationTools.triggerNotificationAction(key, label)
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

        // Integrations: indexed file retrieval
        "fileIndexStatus" -> filesIndexManager?.indexStatus()?.let(ActionResult::Success)
            ?: ActionResult.Failure("File index is not available")
        "searchFiles" -> {
            val query = args["query"] ?: return ActionResult.Failure("Missing required arg: query")
            filesIndexManager?.searchFiles(query)?.let(ActionResult::Success)
                ?: ActionResult.Failure("File index is not available")
        }
        "readIndexedFile" -> {
            val path = args["path"] ?: return ActionResult.Failure("Missing required arg: path")
            filesIndexManager?.readIndexedFile(path)?.let(ActionResult::Success)
                ?: ActionResult.Failure("File index is not available")
        }
        "reindexFiles" -> filesIndexManager?.reindex()?.let(ActionResult::Success)
            ?: ActionResult.Failure("File index is not available")

        // Integrations: Google Workspace (Calendar, Gmail, Docs, Sheets, Slides, YouTube)
        "googleAuthStatus" -> google { it.authStatus() }
        "googleDisconnect" -> google { it.disconnect() }
        "googleCalendarList" -> google {
            it.calendarListEvents(args["timeMin"], args["timeMax"], args.intOrNull("maxResults"))
        }
        "googleCalendarCreate" -> {
            val summary = args["summary"] ?: return ActionResult.Failure("Missing required arg: summary")
            val start = args["start"] ?: return ActionResult.Failure("Missing required arg: start")
            val end = args["end"] ?: return ActionResult.Failure("Missing required arg: end")
            google {
                it.calendarCreateEvent(summary, start, end, args["description"], args["location"])
            }
        }
        "googleCalendarDelete" -> {
            val eventId = args["eventId"] ?: return ActionResult.Failure("Missing required arg: eventId")
            google { it.calendarDeleteEvent(eventId) }
        }
        "gmailSearch" -> {
            val query = args["query"] ?: return ActionResult.Failure("Missing required arg: query")
            google { it.gmailSearch(query, args.intOrNull("maxResults")) }
        }
        "gmailRead" -> {
            val messageId = args["messageId"] ?: return ActionResult.Failure("Missing required arg: messageId")
            google { it.gmailReadMessage(messageId) }
        }
        "gmailSend" -> {
            val to = args["to"] ?: return ActionResult.Failure("Missing required arg: to")
            val subject = args["subject"] ?: return ActionResult.Failure("Missing required arg: subject")
            val body = args["body"] ?: return ActionResult.Failure("Missing required arg: body")
            google { it.gmailSendMessage(to, subject, body) }
        }
        "googleDocsCreate" -> {
            val title = args["title"] ?: return ActionResult.Failure("Missing required arg: title")
            google { it.docsCreate(title) }
        }
        "googleDocsRead" -> {
            val documentId = args["documentId"] ?: return ActionResult.Failure("Missing required arg: documentId")
            google { it.docsRead(documentId) }
        }
        "googleSheetsRead" -> {
            val spreadsheetId = args["spreadsheetId"]
                ?: return ActionResult.Failure("Missing required arg: spreadsheetId")
            google { it.sheetsRead(spreadsheetId, args["range"].orEmpty()) }
        }
        "googleSheetsAppend" -> {
            val spreadsheetId = args["spreadsheetId"]
                ?: return ActionResult.Failure("Missing required arg: spreadsheetId")
            val valuesJson = args["valuesJson"]
                ?: return ActionResult.Failure("Missing required arg: valuesJson")
            google { it.sheetsAppend(spreadsheetId, args["range"].orEmpty(), valuesJson) }
        }
        "googleSlidesCreate" -> {
            val title = args["title"] ?: return ActionResult.Failure("Missing required arg: title")
            google { it.slidesCreate(title) }
        }
        "youtubeSearch" -> {
            val query = args["query"] ?: return ActionResult.Failure("Missing required arg: query")
            google { it.youtubeSearch(query, args.intOrNull("maxResults")) }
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
        "diagnoseNetwork" ->
            deviceInfoTools?.diagnoseNetwork()
                ?: ActionResult.Failure("Device info tools are not available")
        "getDevicePolicyStatus" -> deviceInfo(DeviceInfoTools::getDevicePolicyStatus)
        "freeMemory" -> deviceInfo(DeviceInfoTools::freeMemory)
        "shizukuStatus" ->
            shellTools?.shizukuStatus()
                ?: ActionResult.Failure("Shizuku tools are not available")
        "deepDiagnostics" ->
            shellTools?.deepDiagnostics()
                ?: ActionResult.Failure("Shizuku tools are not available")
        "listUserPackages" ->
            shellTools?.listUserPackages()
                ?: ActionResult.Failure("Shizuku tools are not available")
        "listProcesses" ->
            shellTools?.listProcesses()
                ?: ActionResult.Failure("Shizuku tools are not available")
        "getSystemProperty" -> {
            val key = args["key"] ?: return ActionResult.Failure("Missing required arg: key")
            shellTools?.getSystemProperty(key)
                ?: ActionResult.Failure("Shizuku tools are not available")
        }
        "forceStopApp" -> {
            val pkg = args["packageName"] ?: args["appName"]
                ?: return ActionResult.Failure("Missing required arg: packageName")
            shellTools?.forceStopApp(pkg)
                ?: ActionResult.Failure("Shizuku tools are not available")
        }
        "getAppOps" -> {
            val pkg = args["packageName"] ?: args["appName"]
                ?: return ActionResult.Failure("Missing required arg: packageName")
            shellTools?.getAppOps(pkg)
                ?: ActionResult.Failure("Shizuku tools are not available")
        }
        "grantRuntimePermission" -> {
            val pkg = args["packageName"] ?: args["appName"]
                ?: return ActionResult.Failure("Missing required arg: packageName")
            val perm = args["permission"]
                ?: return ActionResult.Failure("Missing required arg: permission")
            shellTools?.grantRuntimePermission(pkg, perm)
                ?: ActionResult.Failure("Shizuku tools are not available")
        }
        "revokeRuntimePermission" -> {
            val pkg = args["packageName"] ?: args["appName"]
                ?: return ActionResult.Failure("Missing required arg: packageName")
            val perm = args["permission"]
                ?: return ActionResult.Failure("Missing required arg: permission")
            shellTools?.revokeRuntimePermission(pkg, perm)
                ?: ActionResult.Failure("Shizuku tools are not available")
        }
        "getSystemSetting" -> {
            val ns = args["namespace"] ?: "system"
            val key = args["key"] ?: return ActionResult.Failure("Missing required arg: key")
            shellTools?.getSystemSetting(ns, key)
                ?: ActionResult.Failure("Shizuku tools are not available")
        }
        "putSystemSetting" -> {
            val ns = args["namespace"] ?: "system"
            val key = args["key"] ?: return ActionResult.Failure("Missing required arg: key")
            val value = args["value"] ?: return ActionResult.Failure("Missing required arg: value")
            shellTools?.putSystemSetting(ns, key, value)
                ?: ActionResult.Failure("Shizuku tools are not available")
        }
        "getAppStandbyBucket" -> {
            val pkg = args["packageName"] ?: args["appName"]
                ?: return ActionResult.Failure("Missing required arg: packageName")
            shellTools?.getAppStandbyBucket(pkg)
                ?: ActionResult.Failure("Shizuku tools are not available")
        }
        "setAppStandbyBucket" -> {
            val pkg = args["packageName"] ?: args["appName"]
                ?: return ActionResult.Failure("Missing required arg: packageName")
            val bucket = args["bucket"]?.toIntOrNull()
                ?: return ActionResult.Failure("Missing required arg: bucket")
            shellTools?.setAppStandbyBucket(pkg, bucket)
                ?: ActionResult.Failure("Shizuku tools are not available")
        }

        else -> ActionResult.Failure("Unknown tool: $tool")
    }

    private fun deviceInfo(block: (DeviceInfoTools) -> ActionResult): ActionResult =
        deviceInfoTools?.let(block)
            ?: ActionResult.Failure("Device info tools are not available")

    private fun deviceAdmin(block: (DeviceAdminManager) -> ActionResult): ActionResult =
        deviceAdminManager?.let(block)
            ?: ActionResult.Failure("Device admin tools are not available")

    private suspend fun google(block: suspend (GoogleWorkspaceAgent) -> String): ActionResult =
        googleWorkspaceAgent?.let { agent ->
            try {
                ActionResult.Success(block(agent))
            } catch (e: Exception) {
                ActionResult.Failure("Google tool failed: ${e.message}", e)
            }
        } ?: ActionResult.Failure("Google Workspace tools are not available")

    private fun String.looksLikePhoneNumber(): Boolean =
        isNotEmpty() && none { it.isLetter() } && any { it.isDigit() }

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
            put("play", RiskTier.SAFE)
            put("pause", RiskTier.SAFE)
            put("skipNext", RiskTier.SAFE)
            put("skipPrevious", RiskTier.SAFE)
            put("getPlayingInfo", RiskTier.SAFE)
            put("readNotifications", RiskTier.SAFE)
            put("dismissNotification", RiskTier.SAFE)
            put("replyToNotification", RiskTier.IRREVERSIBLE)
            put("triggerNotificationAction", RiskTier.IRREVERSIBLE)
            put("turnScreenOn", RiskTier.SAFE)
            put("turnScreenOff", RiskTier.CONFIRM)
            put("getAvailableSims", RiskTier.SAFE)
            put("shizukuStatus", RiskTier.SAFE)
            put("deepDiagnostics", RiskTier.SAFE)
            put("listUserPackages", RiskTier.SAFE)
            put("listProcesses", RiskTier.SAFE)
            put("getSystemProperty", RiskTier.SAFE)
            put("forceStopApp", RiskTier.CONFIRM)
            put("getAppOps", RiskTier.SAFE)
            put("grantRuntimePermission", RiskTier.CONFIRM)
            put("revokeRuntimePermission", RiskTier.CONFIRM)
            put("getSystemSetting", RiskTier.SAFE)
            put("putSystemSetting", RiskTier.CONFIRM)
            put("getAppStandbyBucket", RiskTier.SAFE)
            put("setAppStandbyBucket", RiskTier.CONFIRM)
            put("undoLast", RiskTier.SAFE)
            put("getDeviceAdminStatus", RiskTier.SAFE)
            put("lockScreen", RiskTier.CONFIRM)
            put("rebootDevice", RiskTier.IRREVERSIBLE)
            put("shutdownDevice", RiskTier.IRREVERSIBLE)
            put("wipeDevice", RiskTier.IRREVERSIBLE)
            put("describeScreen", RiskTier.SAFE)
            put("inspectScreen", RiskTier.SAFE)
            put("proofreadText", RiskTier.SAFE)
            put("summariseText", RiskTier.SAFE)

            // Integrations
            put("fileIndexStatus", RiskTier.SAFE)
            put("searchFiles", RiskTier.SAFE)
            put("readIndexedFile", RiskTier.SAFE)
            put("reindexFiles", RiskTier.SAFE)
            put("googleAuthStatus", RiskTier.SAFE)
            put("googleDisconnect", RiskTier.CONFIRM)
            put("googleCalendarList", RiskTier.SAFE)
            put("googleCalendarCreate", RiskTier.CONFIRM)
            put("googleCalendarDelete", RiskTier.CONFIRM)
            put("gmailSearch", RiskTier.SAFE)
            put("gmailRead", RiskTier.SAFE)
            put("gmailSend", RiskTier.CONFIRM)
            put("googleDocsCreate", RiskTier.CONFIRM)
            put("googleDocsRead", RiskTier.SAFE)
            put("googleSheetsRead", RiskTier.SAFE)
            put("googleSheetsAppend", RiskTier.CONFIRM)
            put("googleSlidesCreate", RiskTier.CONFIRM)
            put("youtubeSearch", RiskTier.SAFE)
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
