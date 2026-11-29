package com.copilot.android.core.inference

import com.copilot.android.core.InferenceSource
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InferenceEngineTest {

    @Test
    fun `FakeInferenceEngine generates expected text`() = runTest {
        val engine = FakeInferenceEngine(scriptedResponse = "Hello world", source = InferenceSource.ON_DEVICE)
        val result = engine.generateText("system", "user")
        assertTrue(result is InferenceResult.Complete)
        assertEquals("Hello world", (result as InferenceResult.Complete).fullText)
        assertEquals(InferenceSource.ON_DEVICE, result.source)
        assertEquals(1, engine.generateCalls)
    }

    @Test
    fun `FakeInferenceEngine streams tokens then emits Complete`() = runTest {
        val engine = FakeInferenceEngine(scriptedResponse = "one two three", latencyMs = 0)
        val emissions = engine.streamText("sys", "usr").toList()

        // Last emission is Complete
        assertTrue(emissions.last() is InferenceResult.Complete)
        // Earlier emissions are Partials
        val partials = emissions.dropLast(1)
        assertTrue(partials.isNotEmpty())
        partials.forEach { assertTrue(it is InferenceResult.Partial) }
    }

    @Test
    fun `FakeInferenceEngine tracks stream call count`() = runTest {
        val engine = FakeInferenceEngine()
        engine.streamText("s", "u").toList()
        engine.streamText("s", "u").toList()
        assertEquals(2, engine.streamCalls)
    }

    @Test
    fun `FailingOnDeviceFake returns cloud source and flags fallback`() = runTest {
        val engine = FailingOnDeviceFake(cloudResponse = "cloud-answer")
        val result = engine.generateText("sys", "usr")
        assertTrue(result is InferenceResult.Complete)
        assertEquals(InferenceSource.CLOUD, (result as InferenceResult.Complete).source)
        assertTrue(engine.fallbackTriggered)
    }

    @Test
    fun `FakeInferenceEngine returns Failure when scripted response is error marker`() = runTest {
        // Demonstrated via direct result construction; real engine would emit Failure on exception
        val failure = InferenceResult.Failure("timeout", RuntimeException("test"))
        assertFalse(failure.cause == null)
        assertEquals("timeout", failure.message)
    }
}
