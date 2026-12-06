package com.copilot.android.agent.device

import com.copilot.android.core.shizuku.ShizukuManager
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Structured privileged tools executed through the Shizuku bridge.
 *
 * Deliberately NOT a raw shell: each tool runs a fixed, read-only command
 * set and returns sanitized, bounded output. The LLM never gets arbitrary
 * command execution — it gets typed diagnostics it can reason about.
 *
 * All tools degrade gracefully: when Shizuku is absent, denied, or dead they
 * return [ActionResult.Failure] with a clear reason so the agent falls back
 * to standard APIs.
 */
@Singleton
class ShellTools @Inject constructor(
    private val shizuku: ShizukuManager,
) {

    private fun unavailable(): ActionResult? = when (shizuku.state.value) {
        ShizukuManager.State.READY -> null
        ShizukuManager.State.DENIED ->
            ActionResult.Failure("Shizuku permission denied — grant it in the Shizuku app")
        ShizukuManager.State.STARTING, ShizukuManager.State.UNINITIALISED ->
            ActionResult.Failure("Shizuku is starting — try again shortly")
        ShizukuManager.State.UNAVAILABLE ->
            ActionResult.Failure("Shizuku is not running (needs wireless debugging or root)")
    }

    /** Reports Shizuku's live state — useful for the agent to plan around. */
    fun shizukuStatus(): ActionResult {
        val uid = shizuku.shellUid()
        return ActionResult.Success(
            "Shizuku: ${shizuku.state.value}" +
                (uid?.let { " (shell uid=$it)" } ?: ""),
        )
    }

    /**
     * Deep privileged diagnostics: kernel properties, memory pressure,
     * battery state and package counts — all via shell commands ordinary
     * apps cannot run. Read-only; output is bounded by the executor.
     */
    fun deepDiagnostics(): ActionResult {
        unavailable()?.let { return it }
        val sections = linkedMapOf(
            "Device" to listOf("getprop ro.product.model", "getprop ro.build.version.release"),
            "Memory" to listOf("cat /proc/meminfo | head -n 4"),
            "Packages" to listOf("pm list packages | wc -l"),
            "Battery" to listOf("dumpsys battery | head -n 12"),
        )
        val out = buildString {
            append("=== SHIZUKU DIAGNOSTICS ===\n")
            sections.forEach { (name, commands) ->
                appendLine("--- $name ---")
                commands.forEach { cmd ->
                    shizuku.exec(cmd)?.let { append(it).append('\n') }
                        ?: append("(unavailable)\n")
                }
            }
        }
        return ActionResult.Success(out.trimEnd())
    }

    /** Lists third-party packages with their install state (pm dump subset). */
    fun listUserPackages(): ActionResult {
        unavailable()?.let { return it }
        val out = shizuku.exec("pm list packages -3")
            ?: return ActionResult.Failure("Shizuku command failed")
        val packages = out.lines()
            .filter { it.startsWith("package:") }
            .map { it.removePrefix("package:").trim() }
        val names = packages.take(MAX_PACKAGE_NAMES)
            .joinToString(", ")
        val suffix = if (packages.size > names.split(", ").size) " (+more)" else ""
        return ActionResult.Success(
            "${packages.size} third-party packages installed: $names$suffix",
        )
    }

    /** Top processes by resident memory, via `ps`. */
    fun listProcesses(): ActionResult {
        unavailable()?.let { return it }
        val out = shizuku.exec("ps -A -o PID,RSS,NAME | sort -k2 -nr | head -n 15")
            ?: return ActionResult.Failure("Shizuku command failed")
        return ActionResult.Success(out)
    }

    /** Reads a single Android system property (`getprop`). */
    fun getSystemProperty(key: String?): ActionResult {
        unavailable()?.let { return it }
        val k = key?.trim()?.takeIf { it.matches(PROP_KEY_REGEX) }
            ?: return ActionResult.Failure("Missing or invalid property key")
        val out = shizuku.exec("getprop $k")
            ?: return ActionResult.Failure("Shizuku command failed")
        return ActionResult.Success("$k = ${out.trim().ifBlank { "(unset)" }}")
    }

    /** Force-stops a package via `am force-stop`. Destructive — CONFIRM tier. */
    fun forceStopApp(packageName: String?): ActionResult {
        unavailable()?.let { return it }
        val pkg = packageName?.trim()?.takeIf { it.matches(PACKAGE_REGEX) }
            ?: return ActionResult.Failure("Missing or invalid package name")
        val out = shizuku.exec("am force-stop $pkg")
            ?: return ActionResult.Failure("Shizuku command failed")
        return if (out.contains("error", ignoreCase = true)) {
            ActionResult.Failure("force-stop failed: ${out.take(200)}")
        } else {
            ActionResult.Success("Force-stopped $pkg")
        }
    }

    /**
     * Lists AppOps entries for a package — which ops (mic, camera, location,
     * notifications...) the app can exercise and their modes. Read-only.
     */
    fun getAppOps(packageName: String?): ActionResult {
        unavailable()?.let { return it }
        val pkg = packageName?.trim()?.takeIf { it.matches(PACKAGE_REGEX) }
            ?: return ActionResult.Failure("Missing or invalid package name")
        val out = shizuku.exec("cmd appops get $pkg")
            ?: return ActionResult.Failure("Shizuku command failed")
        if (out.isBlank() || out.contains("No operations", ignoreCase = true)) {
            return ActionResult.Success("No AppOps entries for $pkg")
        }
        return ActionResult.Success(out.take(MAX_OPS_OUTPUT_CHARS))
    }

    /** Grants a runtime permission to a package via `pm grant`. CONFIRM tier. */
    fun grantRuntimePermission(packageName: String?, permission: String?): ActionResult =
        changeRuntimePermission(packageName, permission, grant = true)

    /** Revokes a runtime permission from a package via `pm revoke`. CONFIRM tier. */
    fun revokeRuntimePermission(packageName: String?, permission: String?): ActionResult =
        changeRuntimePermission(packageName, permission, grant = false)

    private fun changeRuntimePermission(
        packageName: String?,
        permission: String?,
        grant: Boolean,
    ): ActionResult {
        unavailable()?.let { return it }
        val pkg = packageName?.trim()?.takeIf { it.matches(PACKAGE_REGEX) }
            ?: return ActionResult.Failure("Missing or invalid package name")
        val perm = permission?.trim()?.takeIf { it.matches(PERMISSION_REGEX) }
            ?: return ActionResult.Failure("Missing or invalid permission name")
        val verb = if (grant) "grant" else "revoke"
        val out = shizuku.exec("pm $verb $pkg $perm")
            ?: return ActionResult.Failure("Shizuku command failed")
        return if (out.contains("error", ignoreCase = true) || out.contains("SecurityException", true)) {
            ActionResult.Failure("$verb failed: ${out.take(200)}")
        } else {
            ActionResult.Success("${verb.replaceFirstChar { it.uppercase() }}ed $perm for $pkg")
        }
    }

    /** Reads a Settings.Secure/System/Global value via `settings get`. Read-only. */
    fun getSystemSetting(namespace: String?, key: String?): ActionResult {
        unavailable()?.let { return it }
        val ns = namespace?.trim()?.lowercase()
            ?.takeIf { it in SETTINGS_NAMESPACES }
            ?: return ActionResult.Failure("Namespace must be system, secure or global")
        val k = key?.trim()?.takeIf { it.matches(SETTING_KEY_REGEX) }
            ?: return ActionResult.Failure("Missing or invalid setting key")
        val out = shizuku.exec("settings get $ns $k")
            ?: return ActionResult.Failure("Shizuku command failed")
        return ActionResult.Success("$ns/$k = ${out.trim().ifBlank { "(unset)" }}")
    }

    /**
     * Writes a Settings value via `settings put`. CONFIRM tier — values are
     * restricted to a conservative character set to keep the command safe.
     */
    fun putSystemSetting(namespace: String?, key: String?, value: String?): ActionResult {
        unavailable()?.let { return it }
        val ns = namespace?.trim()?.lowercase()
            ?.takeIf { it in SETTINGS_NAMESPACES }
            ?: return ActionResult.Failure("Namespace must be system, secure or global")
        val k = key?.trim()?.takeIf { it.matches(SETTING_KEY_REGEX) }
            ?: return ActionResult.Failure("Missing or invalid setting key")
        val v = value?.trim()?.takeIf { it.matches(SETTING_VALUE_REGEX) }
            ?: return ActionResult.Failure("Missing or unsafe setting value")
        val out = shizuku.exec("settings put $ns $k \"$v\"")
            ?: return ActionResult.Failure("Shizuku command failed")
        return if (out.contains("error", ignoreCase = true)) {
            ActionResult.Failure("settings put failed: ${out.take(200)}")
        } else {
            ActionResult.Success("Set $ns/$k = $v")
        }
    }

    /** Wakes the device display via KEYCODE_WAKEUP (224). SAFE tier. */
    fun turnScreenOn(): ActionResult {
        unavailable()?.let { return it }
        shizuku.exec("input keyevent 224")
            ?: return ActionResult.Failure("Shizuku command failed")
        return ActionResult.Success("Screen turned on")
    }

    /** Puts the device to sleep via KEYCODE_SLEEP (223). CONFIRM tier. */
    fun turnScreenOff(): ActionResult {
        unavailable()?.let { return it }
        shizuku.exec("input keyevent 223")
            ?: return ActionResult.Failure("Shizuku command failed")
        return ActionResult.Success("Screen turned off")
    }

    /** Reads an app's standby bucket via `am get-standby-bucket`. */
    fun getAppStandbyBucket(packageName: String?): ActionResult {
        unavailable()?.let { return it }
        val pkg = packageName?.trim()?.takeIf { it.matches(PACKAGE_REGEX) }
            ?: return ActionResult.Failure("Missing or invalid package name")
        val out = shizuku.exec("am get-standby-bucket $pkg")
            ?: return ActionResult.Failure("Shizuku command failed")
        return ActionResult.Success("$pkg standby bucket: ${out.trim()}")
    }

    /** Sets an app's standby bucket (10=active … 50=restricted). CONFIRM tier. */
    fun setAppStandbyBucket(packageName: String?, bucket: Int?): ActionResult {
        unavailable()?.let { return it }
        val pkg = packageName?.trim()?.takeIf { it.matches(PACKAGE_REGEX) }
            ?: return ActionResult.Failure("Missing or invalid package name")
        val b = bucket?.takeIf { it in STANDBY_BUCKETS }
            ?: return ActionResult.Failure("Bucket must be one of: ${STANDBY_BUCKETS.joinToString()}")
        val out = shizuku.exec("am set-standby-bucket $pkg $b")
            ?: return ActionResult.Failure("Shizuku command failed")
        return if (out.contains("error", ignoreCase = true)) {
            ActionResult.Failure("set-standby-bucket failed: ${out.take(200)}")
        } else {
            ActionResult.Success("Set $pkg standby bucket to $b")
        }
    }

    private companion object {
        val PROP_KEY_REGEX = Regex("[a-zA-Z0-9._\\-]{1,80}")
        val PACKAGE_REGEX = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+")
        val PERMISSION_REGEX = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+")
        val SETTING_KEY_REGEX = Regex("[a-zA-Z0-9._\\-]{1,100}")
        val SETTING_VALUE_REGEX = Regex("[A-Za-z0-9 ._:=,+@%\\-/]{1,120}")
        val SETTINGS_NAMESPACES = setOf("system", "secure", "global")
        val STANDBY_BUCKETS = listOf(10, 20, 30, 40, 45, 50)
        const val MAX_OPS_OUTPUT_CHARS = 6_000
        const val MAX_PACKAGE_NAMES = 30
    }
}
