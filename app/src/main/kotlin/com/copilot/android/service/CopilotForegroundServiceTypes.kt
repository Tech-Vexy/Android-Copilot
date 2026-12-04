package com.copilot.android.service

import android.content.pm.ServiceInfo
import android.os.Build

internal object CopilotForegroundServiceTypes {
    fun assistant(apiLevel: Int): Int = if (apiLevel >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
    } else {
        0
    }

    fun microphone(apiLevel: Int): Int = if (apiLevel >= Build.VERSION_CODES.Q) {
        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
    } else {
        0
    }
}