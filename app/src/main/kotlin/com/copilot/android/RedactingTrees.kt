package com.copilot.android

import timber.log.Timber

/**
 * Debug Timber tree that redacts PII patterns before logging.
 * PII includes phone numbers, contact names embedded in brackets,
 * and SMS message content.
 */
class RedactingDebugTree : Timber.DebugTree() {
    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        super.log(priority, tag, message.redactPii(), t)
    }
}

/** Release tree — logs to crash reporting only, always redacts PII. */
class RedactingCrashTree : Timber.Tree() {
    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        // In production, forward to Firebase Crashlytics or similar.
        // For now, suppress all logs in release builds.
    }
}

private val PHONE_REGEX = Regex("""\+?[\d\s\-().]{7,15}""")
private val CONTACT_TAG_REGEX = Regex("""\[contact:[^\]]+]""")
private val SMS_BODY_REGEX = Regex("""(sms_body|message_body)=[^&\s]+""")

fun String.redactPii(): String = this
    .replace(PHONE_REGEX, "[PHONE]")
    .replace(CONTACT_TAG_REGEX, "[CONTACT]")
    .replace(SMS_BODY_REGEX, "$1=[REDACTED]")
