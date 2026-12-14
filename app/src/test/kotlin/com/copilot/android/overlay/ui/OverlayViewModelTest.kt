package com.copilot.android.overlay.ui

import com.copilot.android.core.AgentEvent
import com.copilot.android.core.ChatMessage
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.PendingAction
import com.copilot.android.core.PendingChoice
import com.copilot.android.core.RiskTier
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.davoice.DavoiceVoiceManager
import com.copilot.android.davoice.DavoiceVoiceManager.PlanProgress
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OverlayViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var messagesFlow: MutableStateFlow<List<ChatMessage>>
    private lateinit var pendingActionsFlow: MutableStateFlow<List<PendingAction>>
    private lateinit var pendingChoicesFlow: MutableStateFlow<List<PendingChoice>>
    private lateinit var listeningFlow: MutableStateFlow<Boolean>
    private lateinit var wakeWordListeningFlow: MutableStateFlow<Boolean>
    private lateinit var speakingFlow: MutableStateFlow<Boolean>
    private lateinit var sendingFlow: MutableStateFlow<Boolean>
    private lateinit var voiceSessionFlow: MutableStateFlow<Boolean>
    private lateinit var voiceCaptureFlow: MutableStateFlow<Boolean>
    private lateinit var partialFlow: MutableStateFlow<String>
    private lateinit var errorFlow: MutableStateFlow<String?>
    private lateinit var retryFlow: MutableStateFlow<String?>
    private lateinit var planProgressFlow: MutableStateFlow<PlanProgress?>
    private lateinit var inferenceSourceFlow: MutableStateFlow<InferenceSource?>
    private lateinit var voice: DavoiceVoiceManager
    private lateinit var preferences: CopilotPreferences
    private lateinit var viewModel: OverlayViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        messagesFlow = MutableStateFlow(emptyList())
        pendingActionsFlow = MutableStateFlow(emptyList())
        pendingChoicesFlow = MutableStateFlow(emptyList())
        listeningFlow = MutableStateFlow(false)
        wakeWordListeningFlow = MutableStateFlow(false)
        speakingFlow = MutableStateFlow(false)
        sendingFlow = MutableStateFlow(false)
        voiceSessionFlow = MutableStateFlow(false)
        voiceCaptureFlow = MutableStateFlow(false)
        partialFlow = MutableStateFlow("")
        errorFlow = MutableStateFlow(null)
        retryFlow = MutableStateFlow(null)
        planProgressFlow = MutableStateFlow(null)
        inferenceSourceFlow = MutableStateFlow(null)

        voice = mockk(relaxed = true) {
            every { messages } returns messagesFlow
            every { pendingActions } returns pendingActionsFlow
            every { pendingChoices } returns pendingChoicesFlow
            every { isListening } returns listeningFlow
            every { isWakeWordListening } returns wakeWordListeningFlow
            every { isVoiceCaptureListening } returns voiceCaptureFlow
            every { isSpeaking } returns speakingFlow
            every { isSending } returns sendingFlow
            every { isVoiceSessionActive } returns voiceSessionFlow
            every { partialTranscript } returns partialFlow
            every { errorMessage } returns errorFlow
            every { errorRetryText } returns retryFlow
            every { planProgress } returns planProgressFlow
            every { inferenceSource } returns inferenceSourceFlow
            every { sendMessage(any()) } returns emptyFlow()
        }
        preferences = mockk {
            every { overlayIdleTimeoutSec } returns flowOf(30)
        }

        viewModel = OverlayViewModel(voice = voice, preferences = preferences)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `ensureReady is kicked off when the view model is created`() {
        verify { voice.ensureReady() }
    }

    @Test
    fun `messages and pending state are forwarded from the voice manager`() {
        val msg = ChatMessage(text = "hi", fromUser = true)
        messagesFlow.value = listOf(msg)
        assertEquals(listOf(msg), viewModel.messages.value)

        val action = PendingAction(
            id = "act-1",
            toolName = "makeCall",
            title = "makeCall (+1555)",
            detail = "phoneNumber=+1555",
            risk = RiskTier.IRREVERSIBLE,
            args = mapOf("phoneNumber" to "+1555"),
        )
        pendingActionsFlow.value = listOf(action)
        assertEquals(1, viewModel.pendingActions.value.size)
    }

    @Test
    fun `sendMessage delegates to the voice manager`() = runTest {
        every { voice.sendMessage("hello") } returns flowOf(
            AgentEvent.Token("Hi"),
            AgentEvent.ResponseComplete("Hi", InferenceSource.CLOUD),
        )

        viewModel.sendMessage("hello")

        verify { voice.sendMessage("hello") }
    }

    @Test
    fun `confirmAction and rejectAction delegate to the voice manager`() {
        viewModel.confirmAction("act-1")
        verify { voice.confirmAction("act-1") }

        viewModel.rejectAction("act-1")
        verify { voice.rejectAction("act-1") }
    }

    @Test
    fun `listening state is forwarded from the voice manager`() {
        // DavoiceVoiceManager combines wake-word and capture state into
        // isListening; the view model only forwards it.
        listeningFlow.value = true
        assertTrue(viewModel.isListening.value)

        wakeWordListeningFlow.value = true
        assertTrue(viewModel.isWakeWordListening.value)
        assertFalse(viewModel.isVoiceCaptureListening.value)

        voiceCaptureFlow.value = true
        wakeWordListeningFlow.value = false
        assertTrue(viewModel.isVoiceCaptureListening.value)
    }

    @Test
    fun `voice button toggles capture without expanding overlay`() = runTest {
        viewModel.toggleMic()

        verify { voice.toggleMic() }
        assertFalse(viewModel.isExpanded.value)
    }

    @Test
    fun `speaking state is forwarded for the floating voice control`() {
        speakingFlow.value = true
        assertTrue(viewModel.isSpeaking.value)
    }

    @Test
    fun `startNewSession clears state through the voice manager`() {
        errorFlow.value = "boom"
        viewModel.startNewSession()

        verify { voice.startNewSession() }
    }

    @Test
    fun `dismissError delegates to the voice manager`() {
        viewModel.dismissError()
        verify { voice.dismissError() }
    }

    @Test
    fun `retryLastMessage resends the stored error text`() = runTest {
        retryFlow.value = "try again"
        viewModel.retryLastMessage()

        verify { voice.sendMessage("try again") }
    }

    @Test
    fun `onBubbleTap delegates to the voice manager`() {
        viewModel.onBubbleTap()
        verify { voice.onBubbleTap() }
    }

    @Test
    fun `expand and collapse toggle the sheet state`() {
        assertFalse(viewModel.isExpanded.value)
        viewModel.expand()
        assertTrue(viewModel.isExpanded.value)
        viewModel.collapse()
        assertFalse(viewModel.isExpanded.value)
    }

    @Test
    fun `speakMessage delegates to the voice manager`() {
        viewModel.speakMessage("hello there")
        verify { voice.speakMessage("hello there") }
    }

    @Test
    fun `choice actions are no-ops delegated to the voice manager`() {
        viewModel.selectChoice("c1", "o1")
        verify { voice.selectChoice("c1", "o1") }
        viewModel.dismissChoice("c1")
        verify { voice.dismissChoice("c1") }
    }
}
