package com.copilot.android.core.inference

import ai.koog.agents.core.tools.ToolParameterType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolDeclarationsTest {

    @Test
    fun `converts device actions to Koog descriptors and omits unsupported provider tools`() {
        val wifi = AgentToolDeclarations.declarations.single { it.name == "setWifi" }

        assertEquals("enabled", wifi.requiredParameters.single().name)
        assertEquals(ToolParameterType.Boolean, wifi.requiredParameters.single().type)
        assertTrue(AgentToolDeclarations.declarations.any { it.name == "launchApp" })
        assertFalse(AgentToolDeclarations.declarations.any { it.name in setOf("webSearch", "executeCode") })
    }
}