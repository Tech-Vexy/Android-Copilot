package com.copilot.android.core.inference

import android.graphics.Bitmap
import com.copilot.android.core.InferenceSource
import kotlinx.coroutines.flow.Flow

/**
 * Abstraction over the inference backend. Implementations can be swapped
 * between full Firebase AI Logic hybrid, a fake for tests, etc.
 *
 * The [streamText] function emits partial tokens as they arrive. The last
 * emission in a successful stream is always a [InferenceResult.Complete].
 */
interface InferenceEngine {
    /**
     * Generate a full text response (non-streaming).
     */
    suspend fun generateText(
        systemPrompt: String,
        userPrompt: String,
    ): InferenceResult

    /**
     * Stream tokens as they are generated.
     * Each emission is a [InferenceResult.Partial] until the final
     * [InferenceResult.Complete].
     */
    fun streamText(
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult>

    /** Stream a response for screen interaction tasks. */
    fun streamComputerUseText(
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult> = streamText(systemPrompt, userPrompt)

    /**
     * Describe an image (e.g. a screenshot). Returns null when the backend
     * does not support vision input.
     */
    suspend fun describeImage(image: Bitmap, prompt: String): String? = null

    /**
     * Answer a query using Google Search grounding. Cloud backends only —
     * on-device models cannot ground against the live web.
     */
    suspend fun googleSearch(query: String): InferenceResult =
        InferenceResult.Failure("Search grounding is not supported by this backend")

    /**
     * Fetch and summarise the content of a web page via URL-context grounding.
     * Cloud backends only.
     */
    suspend fun readUrl(url: String): InferenceResult =
        InferenceResult.Failure("URL context is not supported by this backend")

    /**
     * Run a task through the Gemini code-execution tool (model writes and runs
     * Python in Google's sandbox, iterating until it has an answer). Cloud
     * backends only.
     */
    suspend fun executeCode(task: String): InferenceResult =
        InferenceResult.Failure("Code execution is not supported by this backend")
}

sealed interface InferenceResult {
    data class Partial(val token: String) : InferenceResult
    data class Complete(
        val fullText: String,
        val source: InferenceSource,
        /** Structured function calls requested by the model (empty when unsupported). */
        val toolCalls: List<ModelToolCall> = emptyList(),
    ) : InferenceResult
    data class Failure(val message: String, val cause: Throwable? = null) : InferenceResult
}

/** A single function/tool call requested by the model via structured tool calling. */
data class ModelToolCall(
    val name: String,
    val args: Map<String, String>,
)
