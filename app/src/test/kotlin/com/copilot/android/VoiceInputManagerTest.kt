package com.copilot.android.voice

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import com.copilot.android.data.prefs.CopilotPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceInputManagerTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private lateinit var context: Context
    private lateinit var preferences: CopilotPreferences
    private lateinit var manager: VoiceInputManager
    private lateinit var fakeListener: android.speech.RecognitionListener
    private lateinit var recognizer: SpeechRecognizer

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = mockk(relaxed = true)

        // Mock SpeechRecognizer static availability + factory
        mockkStatic(SpeechRecognizer::class)
        every { SpeechRecognizer.isRecognitionAvailable(any()) } returns true
        mockkStatic(ContextCompat::class)
        every { ContextCompat.checkSelfPermission(any(), any()) } returns PackageManager.PERMISSION_GRANTED
        every { ContextCompat.startForegroundService(any(), any()) } returns mockk()

        recognizer = mockk(relaxed = true)
        every { recognizer.setRecognitionListener(any()) } answers {
            fakeListener = firstArg()
            recognizer
        }
        every { SpeechRecognizer.createSpeechRecognizer(any()) } returns recognizer

        preferences = mockk {
            every { speechLanguage } returns flowOf("")
        }
        manager = VoiceInputManager(context, preferences)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkStatic(SpeechRecognizer::class)
        unmockkStatic(ContextCompat::class)
    }

    @Test
    fun `startListening then STT result emits transcript`() = runTest {
        val transcriptFlow = MutableSharedFlow<String>()
        var received: String? = null
        val job = manager.transcript.onEach { received = it }.launchIn(this)

        // Simulate STT firing onResults
        manager.startListening()
        manager.startListeningFromService()
        // Let the transcript collector start before the emit (SharedFlow has no replay)
        testScheduler.advanceUntilIdle()
        // User spoke
        fakeListener.onReadyForSpeech(Bundle())
        val results = mockk<Bundle> {
            every { getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) } returns
                arrayListOf("call mum")
        }
        fakeListener.onResults(results)

        // Give the SharedFlow a moment to emit
        testScheduler.advanceUntilIdle()
        assertEquals("call mum", received)
        job.cancel()
    }

    @Test
    fun `isListening reflects STT lifecycle`() = runTest {
        manager.startListening()
        manager.startListeningFromService()
        fakeListener.onReadyForSpeech(Bundle())
        assertTrue(manager.isListening.value)

        fakeListener.onEndOfSpeech()
        assertTrue(manager.isListening.value)
        val results = mockk<Bundle> {
            every { getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) } returns
                arrayListOf("hello")
        }
        fakeListener.onResults(results)
        assertFalse(manager.isListening.value)
    }

    @Test
    fun `startListening marks the bubble active before service startup completes`() {
        manager.startListening()

        assertTrue(manager.isListening.value)
    }

    @Test
    fun `end of speech asks recognizer to stop microphone capture`() {
        manager.startListening()
        manager.startListeningFromService()

        fakeListener.onEndOfSpeech()

        verify { recognizer.stopListening() }
        assertTrue(manager.isListening.value)
    }

    @Test
    fun `final transcript pauses wake word while assistant responds`() {
        manager.startListening()
        manager.startListeningFromService()
        fakeListener.onReadyForSpeech(Bundle())
        val results = mockk<Bundle> {
            every { getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) } returns
                arrayListOf("hello")
        }

        fakeListener.onResults(results)

        assertFalse(manager.isListening.value)
        assertTrue(manager.isAssistantActive.value)
    }

    @Test
    fun `onError clears listening state`() = runTest {
        manager.startListening()
        manager.startListeningFromService()
        fakeListener.onReadyForSpeech(Bundle())
        fakeListener.onError(SpeechRecognizer.ERROR_NO_MATCH)
        assertFalse(manager.isListening.value)
    }

    @Test
    fun `stopListening resets state even if STT is mid-utterance`() = runTest {
        manager.startListening()
        manager.startListeningFromService()
        fakeListener.onReadyForSpeech(Bundle())
        manager.stopListening()
        assertFalse(manager.isListening.value)
    }
}
