@file:OptIn(com.google.firebase.ai.type.PublicPreviewAPI::class)

package com.copilot.android.core.inference

import android.graphics.Bitmap
import com.copilot.android.core.InferenceSource
import com.google.firebase.Firebase
import com.google.firebase.ai.GenerativeModel
import com.google.firebase.ai.InferenceMode
import com.google.firebase.ai.OnDeviceConfig
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.TextPart
import com.google.firebase.ai.type.Tool
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hybrid inference implementation using Firebase AI Logic.
 *
 * Streamed chat prefers on-device Gemini Nano and falls back to Gemini 4 Neon.
 * One-shot and grounded requests use Gemini 3.8 Flash; screen interaction uses
 * Gemini 4 Hydrogen through the app's prompt-driven accessibility action flow.
 *
 * This does not enable a separate Gemini Live session or Firebase's native
 * Computer Use tool.
 *
 * Routing is controlled by [OnDeviceConfig] with [InferenceMode.PREFER_ON_DEVICE];
 * each [com.google.firebase.ai.type.GenerateContentResponse] reports which
 * backend actually served it via `inferenceSource`.
 */
@Singleton
class HybridInferenceEngine @Inject constructor() : InferenceEngine {

    private val firebaseAI by lazy {
        Firebase.ai(backend = GenerativeBackend.agentPlatform())
    }

    /** Structured device-action tools exposed to the chat and computer-use models. */
    private val agentTool = Tool.functionDeclarations(AgentToolDeclarations.declarations)

    private val chatModel by lazy {
        firebaseAI.generativeModel(
            modelName = CHAT_MODEL_NAME,
            onDeviceConfig = OnDeviceConfig(InferenceMode.PREFER_ON_DEVICE),
            tools = listOf(agentTool),
        )
    }

    private val fastModel by lazy {
        firebaseAI.generativeModel(
            modelName = FAST_MODEL_NAME,
            onDeviceConfig = OnDeviceConfig(InferenceMode.PREFER_ON_DEVICE),
        )
    }

    private val computerUseModel by lazy {
        firebaseAI.generativeModel(
            modelName = COMPUTER_USE_MODEL_NAME,
            tools = listOf(agentTool),
        )
    }

    /**
     * Cloud-only model with grounding tools. On-device Gemini Nano cannot
     * ground against the live web, so search/URL tasks always run here.
     */
    private val groundedModel by lazy {
        firebaseAI.generativeModel(
            modelName = FAST_MODEL_NAME,
            tools = listOf(Tool.googleSearch(), Tool.urlContext()),
        )
    }

    override suspend fun generateText(
        systemPrompt: String,
        userPrompt: String,
    ): InferenceResult {
        return try {
            val response = fastModel.generateContent(userContent("$systemPrompt\n\n$userPrompt"))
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
    ): Flow<InferenceResult> = streamModel(chatModel, systemPrompt, userPrompt)

    override fun streamComputerUseText(
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult> = streamModel(computerUseModel, systemPrompt, userPrompt)

    private fun streamModel(
        model: GenerativeModel,
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult> = flow {
        try {
            var accumulated = ""
            var source = InferenceSource.CLOUD
            val functionCalls = mutableListOf<FunctionCallPart>()
            val finished = withTimeoutOrNull(STREAM_TIMEOUT_MS) {
                model.generateContentStream(userContent("$systemPrompt\n\n$userPrompt")).collect { chunk ->
                    source = chunk.inferenceSource.toAppSource()
                    functionCalls += chunk.functionCalls
                    val token = chunk.text ?: return@collect
                    accumulated += token
                    emit(InferenceResult.Partial(token))
                }
                true
            }
            if (finished == null) {
                Timber.w("Inference stream timed out after %d ms", STREAM_TIMEOUT_MS)
                emit(InferenceResult.Failure("Response timed out — the model took too long to reply."))
            } else {
                val toolCalls = functionCalls.mapNotNull { it.toModelToolCall() }
                if (toolCalls.isNotEmpty()) {
                    Timber.d("Model requested %d tool call(s): %s", toolCalls.size, toolCalls.map { it.name })
                }
                emit(InferenceResult.Complete(accumulated, source, toolCalls))
            }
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
            computerUseModel.generateContent(content).text
        } catch (e: Exception) {
            Timber.w(e, "Image description failed")
            null
        }
    }

    override suspend fun googleSearch(query: String): InferenceResult {
        if (query.isBlank()) return InferenceResult.Failure("Empty search query")
        return try {
            val prompt = "Use Google Search to answer the following question with up-to-date " +
                "information. Give a concise answer and cite the source URLs you relied on.\n\n" +
                "Question: $query"
            val response = groundedModel.generateContent(userContent(prompt))
            val text = response.text
                ?: return InferenceResult.Failure("Empty response from grounded model")
            InferenceResult.Complete(text, InferenceSource.CLOUD)
        } catch (e: Exception) {
            Timber.e(e, "Grounded search failed")
            InferenceResult.Failure("Search failed: ${e.message}", e)
        }
    }

    override suspend fun readUrl(url: String): InferenceResult {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return InferenceResult.Failure("Invalid URL: $url")
        }
        return try {
            val prompt = "Fetch the web page at $trimmed and summarise the key information " +
                "for the user. Note if the page could not be retrieved."
            val response = groundedModel.generateContent(userContent(prompt))
            val text = response.text
                ?: return InferenceResult.Failure("Empty response from grounded model")
            InferenceResult.Complete(text, InferenceSource.CLOUD)
        } catch (e: Exception) {
            Timber.e(e, "URL context read failed")
            InferenceResult.Failure("Could not read URL: ${e.message}", e)
        }
    }

    private fun userContent(text: String): Content =
        Content("user", listOf(TextPart(text)))

    private fun FunctionCallPart.toModelToolCall(): ModelToolCall? {
        if (name.isBlank()) return null
        val args = args.mapNotNull { (key, value) ->
            when {
                value is JsonNull -> null
                value is JsonPrimitive -> key to value.content
                else -> key to value.toString()
            }
        }.toMap()
        return ModelToolCall(name = name, args = args)
    }

    private companion object {
        const val CHAT_MODEL_NAME = "gemini-4-neon"
        const val FAST_MODEL_NAME = "gemini-3.8-flash"
        const val COMPUTER_USE_MODEL_NAME = "gemini-4-hydrogen"

        /** Whole-stream timeout — covers slow on-device first tokens and stalls. */
        const val STREAM_TIMEOUT_MS = 90_000L
    }

    private fun com.google.firebase.ai.InferenceSource.toAppSource(): InferenceSource =
        when (this) {
            com.google.firebase.ai.InferenceSource.ON_DEVICE -> InferenceSource.ON_DEVICE
            else -> InferenceSource.CLOUD
        }
}
