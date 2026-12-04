package com.copilot.android.service

import android.content.pm.ServiceInfo
import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CopilotForegroundServiceTypesTest {

    @Test
    fun `assistant service starts without microphone foreground type on Android 14`() {
        val types = CopilotForegroundServiceTypes.assistant(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE, types)
        assertFalse((types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0)
    }

    @Test
    fun `voice capture service requests microphone type on Android 14`() {
        val types = CopilotForegroundServiceTypes.microphone(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)

        assertTrue((types and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0)
    }

    @Test
    fun `legacy assistant service uses manifest foreground type`() {
        assertEquals(0, CopilotForegroundServiceTypes.assistant(Build.VERSION_CODES.TIRAMISU))
    }
}