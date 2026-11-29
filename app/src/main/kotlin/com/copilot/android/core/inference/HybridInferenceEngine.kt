@file:OptIn(com.google.firebase.ai.type.PublicPreviewAPI::class)

package com.copilot.android.core.inference

import android.graphics.Bitmap
import com.copilot.android.core.InferenceSource
import com.google.firebase.Firebase
import com.google.firebase.ai.InferenceMode
import com.google.firebase.ai.OnDeviceConfig
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.TextPart
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hybrid inference implementation using Firebase AI Logic.
 *
 * Strategy:
 *  1. Try on-device Gemini Nano via ML Kit Prompt API (fast, private, free).
 *  2. Fall back to cloud Gemini Flash via Firebase AI Logic when the device
 *     does not support AICore or the on-device model is not ready.
 *
 * Routing is controlled by [OnDeviceConfig] with [InferenceMode.PREFER_ON_DEVICE];
 * each [com.google.firebase.ai.type.GenerateContentResponse] reports which
 * backend actually served it via `inferenceSource`.
 */
@Singleton
class HybridInferenceEngine @Inject constructor() : InferenceEngine {

    private val model by lazy {
        Firebase.ai().generativeModel(
            modelName = "gemini-2.5-flash-lite",
            onDeviceConfig = OnDeviceConfig(InferenceMode.PREFER_ON_DEVICE),
        )
    }

    override suspend fun generateText(
        systemPrompt: String,
        userPrompt: String,
    ): InferenceResult {
        return try {
            val response = model.generateContent(userContent("$systemPrompt\n\n$userPrompt"))
            val text = response.text ?: return InferenceResult.Failure("Empty response from model")
            val source = response.inferenceSource.toAppSource()
            Timber.d("Inference complete source=%s chars=%d", source, text.length)
            InferenceResult.Complete(text, source)
        } catch (e: Exception) {
            Timber.e(e, "Inference failed")
            InferenceResult.Failure("Inference failed: ${e.message}", e)
        }
    }

    override fun streamText(
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult> = flow {
        try {
            var accumulated = ""
            var source = InferenceSource.CLOUD
            model.generateContentStream(userContent("$systemPrompt\n\n$userPrompt")).collect { chunk ->
                source = chunk.inferenceSource.toAppSource()
                val token = chunk.text ?: return@collect
                accumulated += token
                emit(InferenceResult.Partial(token))
            }
            emit(InferenceResult.Complete(accumulated, source))
        } catch (e: Exception) {
            Timber.e(e, "Streaming inference failed")
            emit(InferenceResult.Failure("Streaming failed: ${e.message}", e))
        }
    }

    override suspend fun describeImage(image: Bitmap, prompt: String): String? {
        return try {
            val content = Content(
                "user",
                listOf(ImagePart(image), TextPart(prompt)),
            )
            model.generateContent(content).text
        } catch (e: Exception) {
            Timber.w(e, "Image description failed")
            null
        }
    }

    private fun userContent(text: String): Content =
        Content("user", listOf(TextPart(text)))

    private fun com.google.firebase.ai.InferenceSource.toAppSource(): InferenceSource =
        when (this) {
            com.google.firebase.ai.InferenceSource.ON_DEVICE -> InferenceSource.ON_DEVICE
            else -> InferenceSource.CLOUD
        }
}
