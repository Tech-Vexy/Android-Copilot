package com.copilot.android.agent.device

import com.copilot.android.core.RiskTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RiskTierRoutingTest {

    @Test
    fun `calls and SMS are always irreversible`() {
        assertEquals(RiskTier.IRREVERSIBLE, ContactsCallsSmsTools.TOOL_RISKS["makeCall"])
        assertEquals(RiskTier.IRREVERSIBLE, ContactsCallsSmsTools.TOOL_RISKS["sendSms"])
    }

    @Test
    fun `contact search is safe`() {
        assertEquals(RiskTier.SAFE, ContactsCallsSmsTools.TOOL_RISKS["searchContacts"])
    }

    @Test
    fun `wifi and bluetooth require confirmation`() {
        assertEquals(RiskTier.CONFIRM, SystemSettingsTools.TOOL_RISKS["setWifi"])
        assertEquals(RiskTier.CONFIRM, SystemSettingsTools.TOOL_RISKS["setBluetooth"])
    }

    @Test
    fun `DND and airplane mode are irreversible`() {
        assertEquals(RiskTier.IRREVERSIBLE, SystemSettingsTools.TOOL_RISKS["setDoNotDisturb"])
        assertEquals(RiskTier.IRREVERSIBLE, SystemSettingsTools.TOOL_RISKS["setAirplaneMode"])
    }

    @Test
    fun `navigation and app search are safe while app launch requires confirmation`() {
        listOf("pressBack", "pressHome", "pressRecents", "scrollDown", "scrollUp", "findApp")
            .forEach { assertEquals(RiskTier.SAFE, SystemSettingsTools.TOOL_RISKS[it]) }
        assertEquals(RiskTier.CONFIRM, SystemSettingsTools.TOOL_RISKS["launchApp"])
    }

    @Test
    fun `all setting changes and Copilot service controls require confirmation`() {
        listOf(
            "setWifi", "setBluetooth", "setBrightness", "setDoNotDisturb",
            "setAirplaneMode", "setRingerMode", "setVolume",
            "startCopilotService", "stopCopilotService",
        ).forEach { tool ->
            assertTrue("$tool must require confirmation", SystemSettingsTools.TOOL_RISKS[tool] != RiskTier.SAFE)
        }
    }

    @Test
    fun `ui click and type tools require confirmation`() {
        assertEquals(RiskTier.CONFIRM, SystemSettingsTools.TOOL_RISKS["clickText"])
        assertEquals(RiskTier.CONFIRM, SystemSettingsTools.TOOL_RISKS["typeText"])
    }

    @Test
    fun `every system tool has a defined risk tier`() {
        val declaredTools = listOf(
            "setWifi", "setBluetooth", "setBrightness", "setDoNotDisturb",
            "setAirplaneMode", "setRingerMode", "setVolume", "launchApp",
            "findApp", "clickText", "typeText",
            "startCopilotService", "stopCopilotService",
            "pressBack", "pressHome", "pressRecents", "scrollDown", "scrollUp",
        )
        declaredTools.forEach { assertTrue(SystemSettingsTools.TOOL_RISKS.containsKey(it)) }
    }
}
