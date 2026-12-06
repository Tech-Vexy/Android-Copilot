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
 * Release tree — forwards logs and exceptions to Firebase Crashlytics with
 * PII redaction. No-ops safely when Firebase isn't configured (e.g. local
 * builds without google-services.json).
 */
class RedactingCrashTree : Timber.Tree() {
    override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
        runCatching {
            val crashlytics = com.google.firebase.crashlytics.FirebaseCrashlytics.getInstance()
            crashlytics.log("${tag ?: "app"}: ${message.redactPii()}")
            if (t != null && priority >= android.util.Log.ERROR) {
                crashlytics.recordException(t)
            }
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
