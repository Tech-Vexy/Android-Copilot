package com.copilot.android.core.inference

import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolParameterDescriptor
import ai.koog.agents.core.tools.ToolParameterType

/**
 * Structured tool-calling schemas for every device agent tool.
 *
 * These declarations are registered with the OpenAI-compatible client so the
 * model can request actions via typed function calls instead of fragile
 * `ACTION:{...}` prompt parsing. The text-based ACTION format remains a fallback.
 *
 * Parameter schemas intentionally stay permissive (mostly strings) because
 * [com.copilot.android.agent.device.DeviceActionExecutor] already parses and
 * validates stringly-typed args.
 */
object AgentToolDeclarations {

    /** All agent-facing function declarations, in prompt order. */
    val declarations: List<ToolDescriptor> = listOf(
        // ---- System settings ----
        fn("setWifi", "Turn Wi-Fi on or off (opens system panel on modern Android).",
            "enabled" to Schema.boolean("true to enable, false to disable"), required = setOf("enabled")),
        fn("setBluetooth", "Turn Bluetooth on or off (opens system settings).",
            "enabled" to Schema.boolean("true to enable, false to disable"), required = setOf("enabled")),
        fn("setBrightness", "Set screen brightness.",
            "level" to Schema.integer("Brightness percentage 0-100"), required = setOf("level")),
        fn("turnScreenOn", "Wake the device display (needs Shizuku).", required = emptySet()),
        fn("turnScreenOff", "Put the device display to sleep (needs Shizuku; asks for confirmation).", required = emptySet()),
        fn("setDoNotDisturb", "Enable or disable Do Not Disturb.",
            "enabled" to Schema.boolean("true to enable DND"), required = setOf("enabled")),
        fn("setAirplaneMode", "Open Airplane Mode settings to toggle it.",
            "enabled" to Schema.boolean("true for on, false for off"), required = setOf("enabled")),
        fn("setRingerMode", "Set the phone ringer mode.",
            "mode" to Schema.enumeration(listOf("SILENT", "VIBRATE", "NORMAL"), "Desired ringer mode"),
            required = setOf("mode")),
        fn("setVolume", "Set media/stream volume.",
            "level" to Schema.integer("Volume percentage 0-100"),
            "stream" to Schema.enumeration(
                listOf("MUSIC", "RING", "NOTIFICATION", "ALARM", "CALL"),
                "Audio stream to adjust",
            ),
            required = setOf("level")),
        fn("launchApp", "Launch an installed app by package name or app label.",
            "packageName" to Schema.string("Android package name, e.g. com.spotify.music"),
            "appName" to Schema.string("Human-readable app name if package is unknown"),
            required = emptySet()),
        fn("findApp", "Search installed apps by name. Returns matching labels and package names.",
            "query" to Schema.string("App name or partial name to search for"), required = setOf("query")),
        fn("startCopilotService", "Start Copilot's own foreground service.", required = emptySet()),
        fn("stopCopilotService", "Stop Copilot's own foreground service.", required = emptySet()),

        // ---- Device admin ----
        fn("getDeviceAdminStatus", "Report device-admin/device-owner status and which power controls are reachable.", required = emptySet()),
        fn("lockScreen", "Lock the device screen immediately (needs device admin or Shizuku).", required = emptySet()),
        fn("rebootDevice", "Reboot the device (needs device owner or Shizuku; asks for confirmation).", required = emptySet()),
        fn("shutdownDevice", "Power the device off (needs Shizuku; asks for confirmation).", required = emptySet()),
        fn("wipeDevice", "Factory-reset the device or wipe the managed profile (needs device/profile owner; always confirms).", required = emptySet()),

        // ---- On-screen interaction ----
        fn("clickText", "Click a UI element identified by its visible text.",
            "text" to Schema.string("Visible text of the element to click"), required = setOf("text")),
        fn("clickElement", "Click a UI element by text, content description, or view id.",
            "text" to Schema.string("Visible text of the element"),
            "contentDescription" to Schema.string("Content description of the element"),
            "viewId" to Schema.string("Fully-qualified view resource id"), required = emptySet()),
        fn("typeText", "Type text into the currently focused input field.",
            "text" to Schema.string("Text to type"), required = setOf("text")),
        fn("pressBack", "Press the system Back button.", required = emptySet()),
        fn("pressHome", "Press the system Home button.", required = emptySet()),
        fn("pressRecents", "Open the system recents/overview screen.", required = emptySet()),
        fn("scrollDown", "Scroll the current screen down.", required = emptySet()),
        fn("scrollUp", "Scroll the current screen up.", required = emptySet()),

        // ---- Contacts / calls / SMS ----
        fn("searchContacts", "Search device contacts by name.",
            "query" to Schema.string("Name or partial name to search for"), required = setOf("query")),
        fn("makeCall", "Place a phone call to a number or contact name.",
            "phoneNumber" to Schema.string("Phone number or contact name"),
            "subscriptionId" to Schema.integer("SIM subscription id when multiple SIMs exist"),
            required = setOf("phoneNumber")),
        fn("sendSms", "Send an SMS to a number or contact name.",
            "phoneNumber" to Schema.string("Phone number or contact name"),
            "message" to Schema.string("Message body"),
            "subscriptionId" to Schema.integer("SIM subscription id when multiple SIMs exist"),
            required = setOf("phoneNumber", "message")),
        fn("getAvailableSims", "List available SIM cards and their subscription ids.", required = emptySet()),

        // ---- Media ----
        fn("play", "Resume media playback.", required = emptySet()),
        fn("pause", "Pause media playback.", required = emptySet()),
        fn("skipNext", "Skip to the next media track.", required = emptySet()),
        fn("skipPrevious", "Skip to the previous media track.", required = emptySet()),
        fn("getPlayingInfo", "Get info about the currently playing media.", required = emptySet()),

        // ---- Notifications ----
        fn("readNotifications", "Read recent notifications.", required = emptySet()),
        fn("dismissNotification", "Dismiss a notification by key.",
            "key" to Schema.string("Notification key from readNotifications"), required = setOf("key")),
        fn("replyToNotification", "Reply to a notification that supports inline reply.",
            "key" to Schema.string("Notification key"),
            "reply" to Schema.string("Reply text"), required = setOf("key", "reply")),
        fn("triggerNotificationAction", "Tap a notification action button (e.g. Archive, Delete, Snooze). Use readNotifications first to see available action labels.",
            "key" to Schema.string("Notification key"),
            "action" to Schema.string("Action button label, e.g. 'Archive'"), required = setOf("key", "action")),
        fn("undoLast", "Undo the last reversible device change.", required = emptySet()),

        // ---- Content enrichment ----
        fn("describeScreen", "Describe what is currently on screen.", required = emptySet()),
        fn("inspectScreen", "List the interactive UI elements currently on screen (text, descriptions, clickability, view ids). Use this to see exactly what is tappable before clicking.", required = emptySet()),
        fn("proofreadText", "Proofread text for grammar and spelling.",
            "text" to Schema.string("Text to proofread"), required = setOf("text")),
        fn("summariseText", "Summarise or transform a piece of text.",
            "text" to Schema.string("Text to process"),
            "instruction" to Schema.string("How to process it, e.g. 'Summarise in 3 bullets'"),
            required = setOf("text")),

        // ---- Integrations: indexed file retrieval ----
        fn("fileIndexStatus", "Report which folder is indexed for file search and how many files it contains.", required = emptySet()),
        fn("searchFiles", "Search the text contents of files in the user-selected indexed folder.",
            "query" to Schema.string("Keywords to search for"), required = setOf("query")),
        fn("readIndexedFile", "Read the full text of an indexed file by its relative path or file name (from searchFiles results).",
            "path" to Schema.string("Relative path or file name"), required = setOf("path")),
        fn("reindexFiles", "Rebuild the file search index for the selected folder.", required = emptySet()),

        // ---- Integrations: Google account ----
        fn("googleAuthStatus", "Report whether a Google account is connected for Workspace tools.", required = emptySet()),
        fn("googleDisconnect", "Disconnect the Google account and disable Workspace tools.", required = emptySet()),

        // ---- Integrations: Google Calendar ----
        fn("googleCalendarList", "List Google Calendar events in a time window.",
            "timeMin" to Schema.string("ISO 8601 window start (optional, default now)"),
            "timeMax" to Schema.string("ISO 8601 window end (optional)"),
            "maxResults" to Schema.integer("Maximum events to return (default 10)"),
            required = emptySet()),
        fn("googleCalendarCreate", "Create a Google Calendar event. Times must be ISO 8601 datetimes.",
            "summary" to Schema.string("Event title"),
            "start" to Schema.string("ISO 8601 start datetime, e.g. 2026-12-07T15:00:00"),
            "end" to Schema.string("ISO 8601 end datetime"),
            "description" to Schema.string("Optional event description"),
            "location" to Schema.string("Optional location"),
            required = setOf("summary", "start", "end")),
        fn("googleCalendarDelete", "Delete a Google Calendar event by its event id (get ids from googleCalendarList).",
            "eventId" to Schema.string("Calendar event id"), required = setOf("eventId")),

        // ---- Integrations: Gmail ----
        fn("gmailSearch", "Search Gmail messages with Gmail query syntax (e.g. 'from:boss newer_than:7d').",
            "query" to Schema.string("Gmail search query"),
            "maxResults" to Schema.integer("Maximum messages to return (default 10)"),
            required = setOf("query")),
        fn("gmailRead", "Read a full Gmail message by id (get ids from gmailSearch).",
            "messageId" to Schema.string("Gmail message id"), required = setOf("messageId")),
        fn("gmailSend", "Send a Gmail message.",
            "to" to Schema.string("Recipient email address"),
            "subject" to Schema.string("Email subject"),
            "body" to Schema.string("Plain-text email body"),
            required = setOf("to", "subject", "body")),

        // ---- Integrations: Google Docs ----
        fn("googleDocsCreate", "Create a new Google Doc.",
            "title" to Schema.string("Document title"), required = setOf("title")),
        fn("googleDocsRead", "Read the text content of a Google Doc by document id.",
            "documentId" to Schema.string("Google Docs document id"), required = setOf("documentId")),

        // ---- Integrations: Google Sheets ----
        fn("googleSheetsRead", "Read a cell range from a Google Sheet.",
            "spreadsheetId" to Schema.string("Spreadsheet id"),
            "range" to Schema.string("A1 range, e.g. Sheet1!A1:D20 (default A1:Z100)"),
            required = setOf("spreadsheetId")),
        fn("googleSheetsAppend", "Append rows to a Google Sheet. valuesJson is a JSON array of rows, each row an array of cell strings.",
            "spreadsheetId" to Schema.string("Spreadsheet id"),
            "range" to Schema.string("Target range/tab, e.g. Sheet1!A1 (optional)"),
            "valuesJson" to Schema.string("JSON array of rows"),
            required = setOf("spreadsheetId", "valuesJson")),

        // ---- Integrations: Google Slides ----
        fn("googleSlidesCreate", "Create a new Google Slides presentation.",
            "title" to Schema.string("Presentation title"), required = setOf("title")),

        // ---- Integrations: YouTube ----
        fn("youtubeSearch", "Search YouTube for videos.",
            "query" to Schema.string("Search query"),
            "maxResults" to Schema.integer("Maximum results (default 5)"),
            required = setOf("query")),

        // ---- Device info ----
        fn("getDeviceInfo", "Get device model, manufacturer and Android version.", required = emptySet()),
        fn("getBatteryStatus", "Get battery level, charging state and health.", required = emptySet()),
        fn("getNetworkStatus", "Get Wi-Fi/mobile connectivity status.", required = emptySet()),
        fn("diagnoseNetwork", "Run a deep network diagnostic: transports, DNS servers, captive portal, signal and DNS resolution timing.", required = emptySet()),
        fn("getDevicePolicyStatus", "Report whether Copilot is device owner, profile owner or a standard app.", required = emptySet()),
        fn("freeMemory", "Report memory pressure and close cached background apps to free RAM.", required = emptySet()),
        fn("shizukuStatus", "Report whether the Shizuku privileged bridge is available.", required = emptySet()),
        fn("deepDiagnostics", "Run privileged system diagnostics via Shizuku (kernel props, memory, battery, package count).", required = emptySet()),
        fn("listUserPackages", "Count third-party packages via Shizuku shell.", required = emptySet()),
        fn("listProcesses", "List top processes by memory usage via Shizuku shell.", required = emptySet()),
        fn("getSystemProperty", "Read an Android system property (e.g. ro.product.model) via Shizuku.",
            "key" to Schema.string("Property key, e.g. ro.build.version.release"), required = setOf("key")),
        fn("forceStopApp", "Force-stop a running app package via Shizuku (destructive — asks for confirmation).",
            "packageName" to Schema.string("Android package name to force-stop"),
            "appName" to Schema.string("App name if package is unknown"), required = emptySet()),
        fn("getAppOps", "List AppOps entries for a package via Shizuku (mic, camera, location usage modes).",
            "packageName" to Schema.string("Android package name"),
            "appName" to Schema.string("App name if package is unknown"), required = emptySet()),
        fn("grantRuntimePermission", "Grant a runtime permission to an app via Shizuku pm grant (asks for confirmation).",
            "packageName" to Schema.string("Android package name"),
            "appName" to Schema.string("App name if package is unknown"),
            "permission" to Schema.string("Fully-qualified permission, e.g. android.permission.CAMERA"),
            required = setOf("permission")),
        fn("revokeRuntimePermission", "Revoke a runtime permission from an app via Shizuku pm revoke (asks for confirmation).",
            "packageName" to Schema.string("Android package name"),
            "appName" to Schema.string("App name if package is unknown"),
            "permission" to Schema.string("Fully-qualified permission, e.g. android.permission.RECORD_AUDIO"),
            required = setOf("permission")),
        fn("getSystemSetting", "Read an Android Settings value via Shizuku (system/secure/global namespace).",
            "namespace" to Schema.string("system, secure or global (default system)"),
            "key" to Schema.string("Setting key, e.g. screen_brightness"), required = setOf("key")),
        fn("putSystemSetting", "Write an Android Settings value via Shizuku (asks for confirmation).",
            "namespace" to Schema.string("system, secure or global (default system)"),
            "key" to Schema.string("Setting key"),
            "value" to Schema.string("Value to write"), required = setOf("key", "value")),
        fn("getAppStandbyBucket", "Read an app's App Standby bucket via Shizuku.",
            "packageName" to Schema.string("Android package name"),
            "appName" to Schema.string("App name if package is unknown"), required = emptySet()),
        fn("setAppStandbyBucket", "Set an app's App Standby bucket via Shizuku (10=active, 20=working_set, 30=frequent, 40=rare, 45=restricted, 50=never; asks for confirmation).",
            "packageName" to Schema.string("Android package name"),
            "appName" to Schema.string("App name if package is unknown"),
            "bucket" to Schema.integer("Standby bucket value"), required = setOf("bucket")),
        fn("getStorageStatus", "Get internal storage usage.", required = emptySet()),
        fn("getCurrentDateTime", "Get the current date and time.", required = emptySet()),
        fn("copyToClipboard", "Copy text to the clipboard.",
            "text" to Schema.string("Text to copy"), required = setOf("text")),
        fn("getClipboardText", "Read the current clipboard text.", required = emptySet()),
        fn("vibrateDevice", "Vibrate the device.",
            "durationMs" to Schema.integer("Vibration duration in milliseconds"), required = emptySet()),
        fn("getCurrentLocation", "Get the device's current location.", required = emptySet()),

        // ---- Workflows ----
        fn("listWorkflows", "List saved workflows and their trigger phrases.", required = emptySet()),
        fn("saveWorkflow", "Save a named sequence of device actions as a replayable workflow.",
            "name" to Schema.string("Workflow name"),
            "triggerPhrase" to Schema.string("Spoken phrase that triggers this workflow"),
            "stepsJson" to Schema.string(
                "JSON array of {\"toolName\":\"...\",\"args\":{...},\"description\":\"...\"} steps"
            ),
            required = setOf("name", "triggerPhrase", "stepsJson")),
        fn("runWorkflow", "Run a saved workflow by name after user confirmation.",
            "name" to Schema.string("Workflow name"), required = setOf("name")),
        fn("deleteWorkflow", "Delete a saved workflow by name.",
            "name" to Schema.string("Workflow name"), required = setOf("name")),
        fn("setWorkflowSchedule", "Set or clear a daily run time for a saved workflow.",
            "name" to Schema.string("Workflow name"),
            "time" to Schema.string("Daily run time HH:mm (24h), or 'none' to clear the schedule"),
            required = setOf("name", "time")),
        fn("startWorkflowRecording", "Start recording device actions into a new workflow.",
            "name" to Schema.string("Name for the workflow being recorded"), required = setOf("name")),
        fn("stopWorkflowRecording", "Stop recording and save the workflow.",
            "triggerPhrase" to Schema.string("Spoken phrase that should trigger the saved workflow"),
            required = setOf("triggerPhrase")),

        // ---- Agent meta-tools ----
        fn("reportProgress", "Report multi-step plan progress to the user interface.",
            "goal" to Schema.string("Short description of the overall goal"),
            "step" to Schema.integer("Current step number (1-based)"),
            "total" to Schema.integer("Total number of steps"),
            required = setOf("goal", "step", "total")),
        fn("rememberFact", "Explicitly save a fact or preference to long-term memory.",
            "fact" to Schema.string("The fact to remember, e.g. 'User prefers dark mode'"),
            required = setOf("fact")),
        fn("forgetFact", "Delete long-term memories matching a query.",
            "query" to Schema.string("Keywords matching the memories to forget"),
            required = setOf("query")),
    )

    /** Tool names that the [com.copilot.android.agent.orchestrator.AgentRunner] handles itself. */
    val AGENT_ONLY_TOOLS: Set<String> = setOf(
        "reportProgress",
        "rememberFact",
        "forgetFact",
        "listWorkflows",
        "saveWorkflow",
        "runWorkflow",
        "deleteWorkflow",
        "setWorkflowSchedule",
        "startWorkflowRecording",
        "stopWorkflowRecording",
    )

    private fun fn(
        name: String,
        description: String,
        vararg params: Pair<String, ParameterSchema>,
        required: Set<String> = emptySet(),
    ): ToolDescriptor {
        val descriptors = params.map { (paramName, schema) ->
            ToolParameterDescriptor(paramName, schema.description, schema.type)
        }
        return ToolDescriptor(
            name = name,
            description = description,
            requiredParameters = descriptors.filter { it.name in required },
            optionalParameters = descriptors.filterNot { it.name in required },
        )
    }
}

private data class ParameterSchema(
    val description: String,
    val type: ToolParameterType,
)

private object Schema {
    fun string(description: String) = ParameterSchema(description, ToolParameterType.String)
    fun integer(description: String) = ParameterSchema(description, ToolParameterType.Integer)
    fun boolean(description: String) = ParameterSchema(description, ToolParameterType.Boolean)
    fun enumeration(values: List<String>, description: String) =
        ParameterSchema(description, ToolParameterType.Enum(values.toTypedArray()))
}
