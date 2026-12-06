package com.copilot.android.core.security

/**
 * Privacy shield for sensitive applications.
 *
 * Ported from PC Assistant's `SensitiveAppGuard`: while a protected app is in
 * the foreground, Copilot must not read screen text, take screenshots, inspect
 * accessibility nodes, or ingest that app's notifications.
 */
object SensitiveAppGuard {

    /** Android `ApplicationInfo.CATEGORY_FINANCE` is intentionally not used here
     *  so this guard stays usable from plain JVM unit tests. */
    @Volatile
    private var customProtectedPackages: Set<String> = emptySet()

    val defaultProtectedPackages: Set<String> = setOf(
        // SIM Toolkit & carrier menus
        "com.android.stk",
        "com.android.stk2",
        "com.mediatek.stk",
        "com.qualcomm.qti.uim",
        "com.samsung.android.app.telephonyui.stk",
        "com.sec.android.app.servicemodeapp",

        // Mobile money
        "ke.co.safaricom.mpesa",
        "com.safaricom.mpesa.lifestyle",
        "com.airtel.africa.airtelmoney",
        "com.mtn.mymtn",

        // Banking & fintech
        "com.chase.sig.android",
        "com.infonow.bofa",
        "com.wf.wellsfargomobile",
        "com.citi.citimobile",
        "com.capitalone.mobile.banking",
        "com.revolut.revolut",
        "co.monzo",
        "com.paypal.android.p2pmobile",
        "com.squareup.cash",
        "com.venmo",
        "com.transferwise.android",

        // Crypto wallets
        "io.metamask",
        "com.coinbase.android",
        "com.wallet.crypto.trustapp",
        "com.binance.dev",
        "com.ledger.live",

        // 2FA & password managers
        "com.onepassword.android",
        "com.x8bit.bitwarden",
        "com.lastpass.lpandroid",
        "org.keepassdroid",
        "keepass2android.keepass2android",
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.yubico.yubioath",
        "com.duosecurity.duomobile",
        "com.microsoft.msa.authenticator",

        // Government / identity
        "gov.id",
        "org.torproject.torbrowser",
    )

    private val otpKeywordPattern = Regex(
        """\b(otp|verification|passcode|security code|one-time|2fa|auth code|login code|code)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val otpDigitsPattern = Regex("""\b\d{4,8}\b""")

    /** Card-number-shaped runs (13–19 digits) — redacted unconditionally. */
    private val cardDigitsPattern = Regex("""\b\d{13,19}\b""")

    @Synchronized
    fun setCustomProtectedPackages(packages: Set<String>) {
        customProtectedPackages = packages
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    }

    @Synchronized
    fun addProtectedPackage(packageName: String) {
        val normalized = packageName.trim().lowercase()
        if (normalized.isNotEmpty()) customProtectedPackages = customProtectedPackages + normalized
    }

    @Synchronized
    fun removeProtectedPackage(packageName: String) {
        customProtectedPackages = customProtectedPackages - packageName.trim().lowercase()
    }

    fun customPackages(): Set<String> = customProtectedPackages.toSet()

    fun isProtected(packageName: String?, isFlagSecure: Boolean = false): Boolean =
        evaluate(packageName, isFlagSecure).isBlocked

    fun evaluate(packageName: String?, isFlagSecure: Boolean = false): SecurityDecision {
        if (isFlagSecure) {
            return SecurityDecision(
                isBlocked = true,
                reason = "Window has FLAG_SECURE enabled. Screen capture and inspection are blocked.",
            )
        }
        val pkg = packageName?.trim()?.lowercase().orEmpty()
        if (pkg.isEmpty()) return SecurityDecision(isBlocked = false)

        if (pkg.contains(".stk") || pkg.endsWith(".stk") || pkg.contains("simtoolkit")) {
            return SecurityDecision(
                isBlocked = true,
                reason = "SIM Toolkit ($pkg) is protected from inspection and automation.",
            )
        }
        if (defaultProtectedPackages.contains(pkg)) {
            return SecurityDecision(
                isBlocked = true,
                reason = "Package $pkg is in the sensitive app blacklist.",
            )
        }
        val protectedPackages = customProtectedPackages
        if (protectedPackages.contains(pkg)) {
            return SecurityDecision(
                isBlocked = true,
                reason = "Package $pkg was marked as protected by user policy.",
            )
        }
        return SecurityDecision(isBlocked = false)
    }

    /**
     * Returns scrubbed notification content, or null when the notification comes
     * from a protected app and must be dropped entirely.
     */
    fun scrubNotification(
        packageName: String,
        title: String,
        text: String,
    ): ScrubbedNotification? {
        if (isProtected(packageName)) return null

        var scrubbedTitle = title
        var scrubbedText = text
        var otpRedacted = false

        if (otpKeywordPattern.containsMatchIn(title) && otpDigitsPattern.containsMatchIn(title)) {
            scrubbedTitle = otpDigitsPattern.replace(title, "[REDACTED_OTP]")
            otpRedacted = true
        }
        if (otpKeywordPattern.containsMatchIn(text) && otpDigitsPattern.containsMatchIn(text)) {
            scrubbedText = otpDigitsPattern.replace(text, "[REDACTED_OTP]")
            otpRedacted = true
        }

        return ScrubbedNotification(
            title = scrubbedTitle,
            text = scrubbedText,
            otpRedacted = otpRedacted,
        )
    }

    /**
     * Redacts secret-looking content from arbitrary text before it can reach
     * the cloud model: digit runs on lines containing OTP keywords, and
     * card-number-shaped digit sequences anywhere. Used for screen text,
     * UI node dumps, and confirmation-notification bodies.
     */
    fun redactForDisplay(text: String): String {
        var out = text
        if (otpKeywordPattern.containsMatchIn(out)) {
            out = otpDigitsPattern.replace(out, "[REDACTED]")
        }
        return cardDigitsPattern.replace(out, "[REDACTED]")
    }

    /** Redacts each line of screen text before it is stored or prompted. */
    fun redactScreenLines(lines: List<String>): List<String> =
        lines.map(::redactForDisplay)
}

data class SecurityDecision(
    val isBlocked: Boolean,
    val reason: String? = null,
) {
    override fun toString(): String = if (isBlocked) "BLOCKED: $reason" else "ALLOWED"
}

data class ScrubbedNotification(
    val title: String,
    val text: String,
    val otpRedacted: Boolean,
)
