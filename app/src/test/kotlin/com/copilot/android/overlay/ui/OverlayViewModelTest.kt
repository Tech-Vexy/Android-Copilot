package com.copilot.android.overlay.ui

import com.copilot.android.agent.orchestrator.AgentRunner
import com.copilot.android.core.AgentEvent
import com.copilot.android.core.ChatMessage
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.PendingAction
import com.copilot.android.core.RiskTier
import com.copilot.android.core.tts.TtsManager
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.voice.VoiceInputManager
import com.copilot.android.voice.WakeWordDetector
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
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
import java.util.Locale

@OptIn(ExperimentalCoroutinesApi::class)
class OverlayViewModelTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var historyFlow: MutableStateFlow<List<ChatMessage>>
    private lateinit var pendingActionsFlow: MutableStateFlow<List<PendingAction>>
    private lateinit var transcriptFlow: MutableSharedFlow<String>
    private lateinit var listeningFlow: MutableStateFlow<Boolean>
    private lateinit var wakeWordListeningFlow: MutableStateFlow<Boolean>
    private lateinit var speakingFlow: MutableStateFlow<Boolean>
    private lateinit var busyFlow: MutableStateFlow<Boolean>
    private lateinit var speechLanguageFlow: MutableStateFlow<String>
    private lateinit var agentRunner: AgentRunner
    private lateinit var voiceInputManager: VoiceInputManager
    private lateinit var wakeWordDetector: WakeWordDetector
    private lateinit var ttsManager: TtsManager
    private lateinit var preferences: CopilotPreferences
    private lateinit var viewModel: OverlayViewModel

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        historyFlow = MutableStateFlow(emptyList())
        pendingActionsFlow = MutableStateFlow(emptyList())
        transcriptFlow = MutableSharedFlow(extraBufferCapacity = 4)
        listeningFlow = MutableStateFlow(false)
        wakeWordListeningFlow = MutableStateFlow(false)
        speakingFlow = MutableStateFlow(false)
        busyFlow = MutableStateFlow(false)
        speechLanguageFlow = MutableStateFlow("")

        agentRunner = mockk(relaxed = true) {
            every { conversationHistory } returns historyFlow
            every { pendingActions } returns pendingActionsFlow
        }
        voiceInputManager = mockk(relaxed = true) {
            every { transcript } returns transcriptFlow
            every { isListening } returns listeningFlow
        }
        wakeWordDetector = mockk {
            every { isListening } returns wakeWordListeningFlow
        }
        ttsManager = mockk(relaxed = true)
        every { ttsManager.isSpeaking } returns speakingFlow
        every { ttsManager.isBusy } returns busyFlow
        preferences = mockk {
            every { overlayIdleTimeoutSec } returns flowOf(30)
            every { speechLanguage } returns speechLanguageFlow
        }

        viewModel = OverlayViewModel(
            agentRunner = agentRunner,
            voiceInputManager = voiceInputManager,
            wakeWordDetector = wakeWordDetector,
            ttsManager = ttsManager,
            preferences = preferences,
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `sendMessage streams tokens then settles cleanly to persisted history`() = runTest {
        every { agentRunner.sendMessage("hello") } returns flow {
            emit(AgentEvent.Token("Hi "))
            emit(AgentEvent.Token("there"))
            historyFlow.value = listOf(
                ChatMessage(text = "hello", fromUser = true),
                ChatMessage(text = "Hi there", fromUser = false),
            )
            emit(AgentEvent.ResponseComplete("Hi there", InferenceSource.ON_DEVICE))
        }

        viewModel.sendMessage("hello")

        assertEquals(2, viewModel.messages.value.size)
        assertEquals("Hi there", viewModel.messages.value[1].text)
        assertEquals(InferenceSource.ON_DEVICE, viewModel.inferenceSource.value)
        assertFalse(viewModel.isSending.value)
        verify { ttsManager.beginSpeechStream() }
        verify { ttsManager.appendSpeechDelta("Hi ") }
        verify { ttsManager.appendSpeechDelta("there") }
        verify { ttsManager.endSpeechStream("Hi there") }
        verify { voiceInputManager.setAssistantActive(true) }
        verify { voiceInputManager.setAssistantActive(false) }
    }

    @Test
    fun `error event sets dismissible errorMessage even when history emits`() = runTest {
        every { agentRunner.sendMessage("oops") } returns flow {
            historyFlow.value = listOf(ChatMessage(text = "oops", fromUser = true))
            emit(AgentEvent.Error("Network timeout"))
        }

        viewModel.sendMessage("oops")

        assertEquals("Network timeout", viewModel.errorMessage.value)
        assertFalse(viewModel.isSending.value)

        viewModel.dismissError()
        assertNull(viewModel.errorMessage.value)
    }

    @Test
    fun `confirmAction and rejectAction delegate to AgentRunner`() = runTest {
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

        viewModel.confirmAction("act-1")
        verify { agentRunner.confirmAction("act-1") }

        viewModel.rejectAction("act-1")
        verify { agentRunner.rejectAction("act-1") }
    }

    @Test
    fun `voice button starts listening without expanding overlay`() = runTest {
        viewModel.toggleMic()

        verify { voiceInputManager.startListening() }
        assertFalse(viewModel.isExpanded.value)

        listeningFlow.value = true

        assertTrue(viewModel.isListening.value)
        assertFalse(viewModel.isExpanded.value)
    }

    @Test
    fun `voice button stops listening without collapsing or expanding overlay`() = runTest {
        listeningFlow.value = true

        viewModel.toggleMic()

        verify { voiceInputManager.stopListening() }
        assertFalse(viewModel.isExpanded.value)
    }

    @Test
    fun `voice button interrupts speech before starting microphone capture`() = runTest {
        busyFlow.value = true

        viewModel.toggleMic()

        verify { ttsManager.stop() }
        verify { voiceInputManager.startListening() }
    }

    @Test
    fun `wake word activity is reflected without changing the tap to speak behavior`() = runTest {
        wakeWordListeningFlow.value = true

        assertTrue(viewModel.isListening.value)
        assertTrue(viewModel.isWakeWordListening.value)
        assertFalse(viewModel.isVoiceCaptureListening.value)

        viewModel.toggleMic()

        verify { voiceInputManager.startListening() }
        verify(exactly = 0) { voiceInputManager.stopListening() }
    }

    @Test
    fun `speaking state is exposed for the floating voice control`() {
        speakingFlow.value = true

        assertTrue(viewModel.isSpeaking.value)
    }

    @Test
    fun `startNewSession stops TTS, clears error, and delegates to AgentRunner`() = runTest {
        every { agentRunner.sendMessage("fail") } returns flow {
            emit(AgentEvent.Error("boom"))
        }
        viewModel.sendMessage("fail")
        assertTrue(viewModel.errorMessage.value != null)

        viewModel.startNewSession()

        assertNull(viewModel.errorMessage.value)
        verify { ttsManager.stop() }
        verify { agentRunner.startNewSession() }
    }

    @Test
    fun `onBubbleTap speaks English greeting before listening when speech language is English`() {
        speechLanguageFlow.value = "en-US"
        every { ttsManager.speak(any(), any()) } answers {
            secondArg<(() -> Unit)?>()?.invoke()
        }

        viewModel.onBubbleTap()

        verify { ttsManager.speak(any(), any()) }
        verify { voiceInputManager.startListening() }
    }

    @Test
    fun `onBubbleTap skips English greeting for non-English speech language`() {
        speechLanguageFlow.value = "es-ES"

        viewModel.onBubbleTap()

        verify(exactly = 0) { ttsManager.speak(any(), any()) }
        verify { voiceInputManager.startListening() }
    }

    @Test
    fun `onBubbleTap uses system locale when speech language is blank`() {
        val original = Locale.getDefault()
        try {
            Locale.setDefault(Locale.FRANCE)
            speechLanguageFlow.value = ""

            viewModel.onBubbleTap()

            verify(exactly = 0) { ttsManager.speak(any(), any()) }
            verify { voiceInputManager.startListening() }
        } finally {
            Locale.setDefault(original)
        }
    }
}
