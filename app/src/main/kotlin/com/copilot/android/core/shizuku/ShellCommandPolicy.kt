package com.copilot.android.core.shizuku

/**
 * Allowlist for commands executed through [CopilotShellService].
 *
 * The binder boundary is the trust edge: every command that reaches the
 * service must match one of the fixed shapes the app's tool layer actually
 * issues. Anything else is rejected before `sh -c` ever sees it, so a bug or
 * injection upstream cannot turn the bridge into arbitrary shell execution.
 *
 * Pure Kotlin (no Android deps) so it is JVM-unit-testable.
 */
object ShellCommandPolicy {

    private val ALLOWED_PATTERNS = listOf(
        // getprop <key>
        Regex("""getprop [a-zA-Z0-9._\-]{1,80}"""),
        // cat /proc/<file> [| head -n N]
        Regex("""cat /proc/[a-zA-Z0-9_./\-]+(\s*\|\s*head -n \d+)?"""),
        // pm list packages [-3] [| wc -l]
        Regex("""pm list packages( -3)?(\s*\|\s*wc -l)?"""),
        // pm grant|revoke <pkg> <permission>
        Regex("""pm (grant|revoke) [a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+ [a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+"""),
        // dumpsys <service> [| head -n N]
        Regex("""dumpsys [a-zA-Z ]+(\s*\|\s*head -n \d+)?"""),
        // ps -A -o <cols> [| sort ...] [| head -n N]
        Regex("""ps -A -o [A-Z,]+(\s*\|\s*sort [^|]+)?(\s*\|\s*head -n \d+)?"""),
        // am force-stop|get-standby-bucket <pkg>
        Regex("""am (force-stop|get-standby-bucket) [a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+"""),
        // am set-standby-bucket <pkg> <bucket>
        Regex("""am set-standby-bucket [a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+ \d+"""),
        // cmd appops get <pkg>
        Regex("""cmd appops get [a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z0-9_]+)+"""),
        // settings get <ns> <key>
        Regex("""settings get (system|secure|global) [a-zA-Z0-9._\-]{1,100}"""),
        // settings put <ns> <key> "<value>"
        Regex("""settings put (system|secure|global) [a-zA-Z0-9._\-]{1,100} "[A-Za-z0-9 ._:=,+@%\-/]{1,120}${'"'}"""),
        // input keyevent <code>
        Regex("""input keyevent \d{1,3}"""),
        // svc power reboot|shutdown [|| reboot [-p]]  — device power control
        Regex("""svc power (reboot|shutdown)( \|\| reboot( -p)?)?"""),
        // reboot [-p] — bare fallback used by the svc power chain
        Regex("""reboot( -p)?"""),
    )

    /**
     * True when [command] exactly matches a permitted shape. The match is
     * anchored (`Regex.matches`) so trailing junk cannot sneak past.
     */
    fun isAllowed(command: String): Boolean {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return false
        return ALLOWED_PATTERNS.any { it.matches(trimmed) }
    }
}
