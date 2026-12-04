package com.copilot.android.agent.device

import com.copilot.android.agent.content.ContentAgent
import com.copilot.android.agent.content.ProofreadResult
import com.copilot.android.core.Contact
import com.copilot.android.core.PhoneEntry
import com.copilot.android.core.RiskTier
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DeviceActionExecutorTest {

    private lateinit var systemSettingsTools: SystemSettingsTools
    private lateinit var contactsTools: ContactsCallsSmsTools
    private lateinit var mediaTools: MediaNotificationTools
    private lateinit var contentAgent: ContentAgent
    private lateinit var executor: DeviceActionExecutor

    @Before
    fun setUp() {
        systemSettingsTools = mockk {
            every { setVolume(any(), any()) } returns ActionResult.Success("volume set")
            every { launchApp(any()) } returns ActionResult.Success("launched")
            every { setCopilotServiceRunning(any()) } returns ActionResult.Success("service updated")
            every { findAppByName(any()) } returns listOf(AppInfo("com.spotify.music", "Spotify"))
            coEvery { clickText(any()) } returns ActionResult.Success("clicked")
            coEvery { clickElement(any(), any(), any()) } returns ActionResult.Success("clicked")
            coEvery { typeText(any()) } returns ActionResult.Success("typed")
        }
        contactsTools = mockk {
            every { searchContacts(any()) } returns emptyList()
        }
        mediaTools = mockk {
            every { play() } returns ActionResult.Success("playing")
        }
        contentAgent = mockk {
            coEvery { describeScreen() } returns "Spotify is open"
            coEvery { proofreadText(any()) } returns ProofreadResult("Fixed text", true)
            coEvery { summariseText(any(), any()) } returns "Short summary"
        }
        executor = DeviceActionExecutor(systemSettingsTools, contactsTools, mediaTools, contentAgent)
    }

    @Test
    fun `riskFor returns confirmation for settings changes`() {
        assertEquals(RiskTier.CONFIRM, executor.riskFor("setVolume"))
        assertEquals(RiskTier.CONFIRM, executor.riskFor("launchApp"))
        assertEquals(RiskTier.SAFE, executor.riskFor("searchContacts"))
        assertEquals(RiskTier.SAFE, executor.riskFor("play"))
        assertEquals(RiskTier.SAFE, executor.riskFor("undoLast"))
    }

    @Test
    fun `riskFor returns IRREVERSIBLE for calls and SMS`() {
        assertEquals(RiskTier.IRREVERSIBLE, executor.riskFor("makeCall"))
        assertEquals(RiskTier.IRREVERSIBLE, executor.riskFor("sendSms"))
        assertEquals(RiskTier.IRREVERSIBLE, executor.riskFor("replyToNotification"))
    }

    @Test
    fun `riskFor defaults unknown tools to IRREVERSIBLE`() {
        assertEquals(RiskTier.IRREVERSIBLE, executor.riskFor("notARealTool"))
        assertFalse(executor.isKnownTool("notARealTool"))
    }

    @Test
    fun `riskFor resolves workflow aliases`() {
        assertEquals(RiskTier.SAFE, executor.riskFor("mediaPlay"))
        assertTrue(executor.isKnownTool("mediaPlay"))
    }

    @Test
    fun `execute dispatches setVolume with parsed args`() = runTest {
        val result = executor.execute(
            "setVolume",
            mapOf("level" to "30", "stream" to "RING"),
        )
        assertTrue(result is ActionResult.Success)
        verify { systemSettingsTools.setVolume(30, AudioStreamArg.RING) }
    }

    @Test
    fun `execute dispatches workflow alias mediaPlay to play`() = runTest {
        val result = executor.execute("mediaPlay", emptyMap())
        assertTrue(result is ActionResult.Success)
        verify { mediaTools.play() }
    }

    @Test
    fun `execute returns Failure for missing required args`() = runTest {
        val result = executor.execute("launchApp", emptyMap())
        assertTrue(result is ActionResult.Failure)
        verify(exactly = 0) { systemSettingsTools.launchApp(any()) }
    }

    @Test
    fun `execute returns Failure for unknown tool`() = runTest {
        val result = executor.execute("hackThePlanet", emptyMap())
        assertTrue(result is ActionResult.Failure)
    }

    @Test
    fun `execute searchContacts formats results`() = runTest {
        every { contactsTools.searchContacts("ali") } returns listOf(
            Contact(
                id = "1",
                displayName = "Ali",
                phoneNumbers = listOf(PhoneEntry("+123", "mobile", true)),
            )
        )
        val result = executor.execute("searchContacts", mapOf("query" to "ali"))
        assertTrue(result is ActionResult.Success)
        assertTrue((result as ActionResult.Success).message.contains("Ali"))
    }

    @Test
    fun `execute dispatches findApp, clickText, typeText, and content tools`() = runTest {
        assertEquals(RiskTier.SAFE, executor.riskFor("findApp"))
        assertEquals(RiskTier.SAFE, executor.riskFor("describeScreen"))
        assertEquals(RiskTier.CONFIRM, executor.riskFor("clickText"))
        assertEquals(RiskTier.CONFIRM, executor.riskFor("typeText"))

        val appRes = executor.execute("findApp", mapOf("query" to "spot"))
        assertTrue(appRes is ActionResult.Success)
        assertTrue((appRes as ActionResult.Success).message.contains("com.spotify.music"))

        val clickRes = executor.execute("clickText", mapOf("text" to "Send"))
        assertTrue(clickRes is ActionResult.Success)
        coVerify { systemSettingsTools.clickText("Send") }

        val typeRes = executor.execute("typeText", mapOf("text" to "Hello"))
        assertTrue(typeRes is ActionResult.Success)
        coVerify { systemSettingsTools.typeText("Hello") }

        val elementRes = executor.execute(
            "clickElement",
            mapOf("viewId" to "com.example:id/continue"),
        )
        assertTrue(elementRes is ActionResult.Success)
        coVerify {
            systemSettingsTools.clickElement(
                text = null,
                contentDescription = null,
                viewId = "com.example:id/continue",
            )
        }

        val screenRes = executor.execute("describeScreen", emptyMap())
        assertTrue(screenRes is ActionResult.Success)
        assertEquals("Spotify is open", (screenRes as ActionResult.Success).message)
        coVerify { contentAgent.describeScreen() }

        val proofRes = executor.execute("proofreadText", mapOf("text" to "teh text"))
        assertTrue(proofRes is ActionResult.Success)
        assertTrue((proofRes as ActionResult.Success).message.contains("Fixed text"))
    }

    @Test
    fun `execute dispatches app launch by name and Copilot service controls`() = runTest {
        assertTrue(executor.execute("launchApp", mapOf("appName" to "Spotify")) is ActionResult.Success)
        verify { systemSettingsTools.launchApp("Spotify") }

        assertEquals(RiskTier.CONFIRM, executor.riskFor("startCopilotService"))
        assertEquals(RiskTier.CONFIRM, executor.riskFor("stopCopilotService"))
        executor.execute("startCopilotService", emptyMap())
        verify { systemSettingsTools.setCopilotServiceRunning(true) }
        executor.execute("stopCopilotService", emptyMap())
        verify { systemSettingsTools.setCopilotServiceRunning(false) }
    }
}
