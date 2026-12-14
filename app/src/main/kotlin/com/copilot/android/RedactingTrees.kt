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

/**
 * Release tree — writes redacted logs to logcat. PII patterns are removed
 * before anything reaches Android's log buffer.
 */
class RedactingReleaseTree : Timber.Tree() {
    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        val safeTag = tag ?: "copilot"
        val safeMessage = message.redactPii()
        when {
            t != null && priority >= android.util.Log.ERROR ->
                android.util.Log.e(safeTag, safeMessage, t)
            t != null && priority >= android.util.Log.WARN ->
                android.util.Log.w(safeTag, safeMessage, t)
            else -> android.util.Log.println(priority, safeTag, safeMessage)
        }
    }
}

private val PHONE_REGEX = Regex("""\+?(?=(?:[\s\-().]*\d){7,})[\d\s\-().]{5,17}\d\)?""")
private val CONTACT_TAG_REGEX = Regex("""\[contact:[^\]]+]""")
private val SMS_BODY_REGEX = Regex("""(sms_body|message_body)=[^&]*""")

fun String.redactPii(): String = this
    .replace(PHONE_REGEX, "[PHONE]")
    .replace(CONTACT_TAG_REGEX, "[CONTACT]")
    .replace(SMS_BODY_REGEX, "$1=[REDACTED]")
