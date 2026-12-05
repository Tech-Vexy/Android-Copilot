package com.copilot.android.service

import android.content.pm.ServiceInfo
import android.os.Build

internal object CopilotForegroundServiceTypes {
    fun assistant(apiLevel: Int): Int {
        // The wake-word loop holds the microphone continuously while the
        // assistant is armed, so the service needs the microphone type in
        // addition to specialUse (U+).
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        if (apiLevel >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        return types
    }

    fun microphone(apiLevel: Int): Int = if (apiLevel >= Build.VERSION_CODES.Q) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    } else {
        0
    }
}