package com.copilot.android.core.security

import android.content.Context
import android.os.Build
import android.security.advancedprotection.AdvancedProtectionManager

object AdvancedProtectionPolicy {
    fun automationUnavailableMessage(context: Context): String? {
        if (Build.VERSION.SDK_INT < 36) return null

        val manager = context.getSystemService(AdvancedProtectionManager::class.java)
            ?: return "Copilot could not verify Android Advanced Protection status, so accessibility-based screen reading and UI automation are paused."
        return try {
            if (manager.isAdvancedProtectionEnabled()) {
                "Android Advanced Protection is enabled. Copilot has paused accessibility-based screen reading and UI automation; it will not attempt to bypass this restriction. Other Copilot features remain available."
            } else {
                null
            }
        } catch (_: SecurityException) {
            "Copilot could not verify Android Advanced Protection status, so accessibility-based screen reading and UI automation are paused."
        }
    }
}