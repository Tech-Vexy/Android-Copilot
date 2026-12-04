package com.copilot.android.core.inference

import com.copilot.android.core.InferenceSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow

/** Deterministic fake used in unit tests only — never shipped in the app. */
class FakeInferenceEngine(
    private val scriptedResponse: String = "OK",
    private val source: InferenceSource = InferenceSource.ON_DEVICE,
    private val latencyMs: Long = 10,
) : InferenceEngine {

    var generateCalls: Int = 0
        private set
    var streamCalls: Int = 0
        private set
    var computerUseStreamCalls: Int = 0
        private set

    override suspend fun generateText(systemPrompt: String, userPrompt: String): InferenceResult {
        generateCalls++
        delay(latencyMs)
        return InferenceResult.Complete(scriptedResponse, source)
    }

    override fun streamText(systemPrompt: String, userPrompt: String): Flow<InferenceResult> = flow {
        streamCalls++
        emitScriptedResponse()
    }

    override fun streamComputerUseText(
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult> = flow {
        computerUseStreamCalls++
        emitScriptedResponse()
    }

    private suspend fun FlowCollector<InferenceResult>.emitScriptedResponse() {
        // Emit scripted response one word at a time
        scriptedResponse.split(" ").forEach { word ->
            delay(latencyMs)
            emit(InferenceResult.Partial("$word "))
        }
        emit(InferenceResult.Complete(scriptedResponse, source))
    }
}

/**
 * Fake engine that fails on-device and verifies that the hybrid wrapper
 * falls back to cloud.
 */
class FailingOnDeviceFake(
    private val cloudResponse: String = "cloud-answer",
) : InferenceEngine {

    var fallbackTriggered: Boolean = false
        private set

    override suspend fun generateText(systemPrompt: String, userPrompt: String): InferenceResult {
        fallbackTriggered = true
        return InferenceResult.Complete(cloudResponse, InferenceSource.CLOUD)
    }

    override fun streamText(systemPrompt: String, userPrompt: String): Flow<InferenceResult> = flow {
        emit(InferenceResult.Partial(cloudResponse))
        emit(InferenceResult.Complete(cloudResponse, InferenceSource.CLOUD))
    }
}
