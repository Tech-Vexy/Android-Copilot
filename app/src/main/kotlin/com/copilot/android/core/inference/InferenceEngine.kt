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

    /**
     * Describe an image (e.g. a screenshot). Returns null when the backend
     * does not support vision input.
     */
    suspend fun describeImage(image: Bitmap, prompt: String): String? = null
}

sealed interface InferenceResult {
    data class Partial(val token: String) : InferenceResult
    data class Complete(val fullText: String, val source: InferenceSource) : InferenceResult
    data class Failure(val message: String, val cause: Throwable? = null) : InferenceResult
}
