package com.copilot.android.core.context

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextFormattingUtilTest {

    @Test
    fun `format includes foreground app info`() {
        val snapshot = DeviceContextSnapshot(
            foregroundApp = DeviceContextSnapshot.ForegroundApp(
                packageName = "com.spotify.music",
                activityName = null,
                appLabel = "Spotify",
            )
        )
        val formatted = ContextFormattingUtil.format(snapshot)
        assertTrue(formatted.contains("Spotify"))
        assertTrue(formatted.contains("com.spotify.music"))
    }

    @Test
    fun `format shows unknown app when foreground app is null`() {
        val snapshot = DeviceContextSnapshot(foregroundApp = null)
        val formatted = ContextFormattingUtil.format(snapshot)
        assertTrue(formatted.contains("Unknown"))
    }

    @Test
    fun `format includes notifications`() {
        val snapshot = DeviceContextSnapshot(
            notifications = listOf(
                DeviceContextSnapshot.NotificationSnapshot(
                    key = "key1",
                    appLabel = "WhatsApp",
                    title = "John",
                    content = "Are you coming tonight?",
                    timestamp = System.currentTimeMillis(),
                )
            )
        )
        val formatted = ContextFormattingUtil.format(snapshot)
        assertTrue(formatted.contains("WhatsApp"))
        assertTrue(formatted.contains("John"))
    }

    @Test
    fun `format includes battery and connectivity info`() {
        val snapshot = DeviceContextSnapshot(
            systemState = DeviceContextSnapshot.SystemState(
                batteryPercent = 72,
                isCharging = true,
                isWifiConnected = true,
                wifiSsid = "HomeNet",
                ringerMode = DeviceContextSnapshot.RingerMode.NORMAL,
            )
        )
        val formatted = ContextFormattingUtil.format(snapshot)
        assertTrue(formatted.contains("72%"))
        assertTrue(formatted.contains("charging"))
        assertTrue(formatted.contains("HomeNet"))
    }

    @Test
    fun `format caps visible text to maxTextElements`() {
        val manyTexts = (1..100).map { "text_$it" }
        val snapshot = DeviceContextSnapshot(
            screenText = DeviceContextSnapshot.ScreenText(
                nodeCount = 100,
                visibleText = manyTexts,
                maxDepth = 8,
            )
        )
        val formatted = ContextFormattingUtil.format(snapshot, maxTextElements = 20)
        // Should show truncation message
        assertTrue(formatted.contains("more elements"))
        // Should not contain all 100 items
        assertFalse(formatted.contains("text_80"))
    }

    @Test
    fun `format shows DND and airplane mode when enabled`() {
        val snapshot = DeviceContextSnapshot(
            systemState = DeviceContextSnapshot.SystemState(
                isDoNotDisturb = true,
                isAirplaneMode = true,
            )
        )
        val formatted = ContextFormattingUtil.format(snapshot)
        assertTrue(formatted.contains("DND: on"))
        assertTrue(formatted.contains("Airplane mode: on"))
    }

    @Test
    fun `format includes media volume when present`() {
        val snapshot = DeviceContextSnapshot(
            systemState = DeviceContextSnapshot.SystemState(
                mediaVolumePercent = 65,
            )
        )
        val formatted = ContextFormattingUtil.format(snapshot)
        assertTrue(formatted.contains("Media volume: 65%"))
    }
}
