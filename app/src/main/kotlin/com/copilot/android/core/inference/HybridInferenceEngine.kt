@file:OptIn(com.google.firebase.ai.type.PublicPreviewAPI::class)

package com.copilot.android.core.inference

import android.graphics.Bitmap
import com.copilot.android.BuildConfig
import com.copilot.android.core.InferenceSource
import com.google.firebase.Firebase
import com.google.firebase.ai.ai
import com.google.firebase.ai.type.Content
import com.google.firebase.ai.type.FunctionCallPart
import com.google.firebase.ai.type.GenerativeBackend
import com.google.firebase.ai.type.ImagePart
import com.google.firebase.ai.type.TextPart
import com.google.firebase.ai.type.Tool
import com.google.firebase.ai.type.content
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
 * All requests use Gemini 4 Hydrogen. Screen interaction uses the app's
 * prompt-driven accessibility action flow.
 *
 * This does not enable a separate Gemini Live session or Firebase's native
 * Computer Use tool.
 *
 * Requests use the cloud model, and each response reports its backend via
 * `inferenceSource`.
 */
@Singleton
class HybridInferenceEngine @Inject constructor() : InferenceEngine {

    private val firebaseAI by lazy {
        Firebase.ai(backend = GenerativeBackend.agentPlatform())
    }

    /** Structured device-action tools exposed to streamed requests. */
    private val agentTool = Tool.functionDeclarations(AgentToolDeclarations.declarations)

    /**
     * Returns a GenerativeModel with [systemInstruction] set at the SDK level
     * so the persona is delivered as a true system role, not part of the user
     * content. The model is not cached: each call to [streamText] /
     * [streamComputerUseText] passes the current system prompt, so memory and
     * device context are always fresh for every turn.
     */
    private fun chatModelWithSystem(systemInstruction: String): com.google.firebase.ai.GenerativeModel =
        firebaseAI.generativeModel(
            modelName = BuildConfig.GEMINI_MODEL,
            tools = listOf(agentTool),
            systemInstruction = systemInstruction.takeIf { it.isNotBlank() }
                ?.let { content("system") { text(it) } },
        )

    /**
     * Fast non-streaming model for one-shot tasks (memory distillation, etc.).
     * No tools or system instruction needed here — callers embed their own
     * minimal instruction in the user prompt.
     */
    private val fastModel by lazy {
        firebaseAI.generativeModel(
            modelName = BuildConfig.GEMINI_MODEL,
        )
    }

    /**
     * Gemini 4 Hydrogen with grounding tools for search and URL tasks.
     * No device-action tools to prevent accidental tool calls during web grounding.
     */
    private val groundedModel by lazy {
        firebaseAI.generativeModel(
            modelName = BuildConfig.GEMINI_MODEL,
            tools = listOf(Tool.googleSearch(), Tool.urlContext()),
        )
    }

    /**
     * Dedicated code-execution model. The code-execution tool must be the only
     * tool on a model instance, so it cannot share [chatModelWithSystem].
     */
    private val codeExecModel by lazy {
        firebaseAI.generativeModel(
            modelName = BuildConfig.GEMINI_MODEL,
            tools = listOf(Tool.codeExecution()),
        )
    }

    override suspend fun generateText(
        systemPrompt: String,
        userPrompt: String,
    ): InferenceResult {
        val model = if (systemPrompt.isBlank()) {
            fastModel
        } else {
            firebaseAI.generativeModel(
                modelName = BuildConfig.GEMINI_MODEL,
                systemInstruction = content("system") { text(systemPrompt) },
            )
        }
        return runGenerateWithTimeout(
            model = model,
            content = userContent(userPrompt),
            errorPrefix = "Inference failed",
            emptyMessage = "Empty response from model",
            preserveSource = true,
        )
    }

    override fun streamText(
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult> = streamModel(chatModelWithSystem(systemPrompt), userPrompt)

    override fun streamComputerUseText(
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult> = streamModel(chatModelWithSystem(systemPrompt), userPrompt)

    private fun streamModel(
        model: com.google.firebase.ai.GenerativeModel,
        userPrompt: String,
    ): Flow<InferenceResult> = flow {
        try {
            var accumulated = ""
            var source = InferenceSource.CLOUD
            val functionCalls = mutableListOf<FunctionCallPart>()
            val finished = withTimeoutOrNull(STREAM_TIMEOUT_MS) {
                model.generateContentStream(userContent(userPrompt)).collect { chunk ->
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
            if (e is kotlinx.coroutines.CancellationException) throw e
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
            // Use fastModel (no device-action tools or persona) so the model
            // returns descriptive text instead of attempting a tool call.
            withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                fastModel.generateContent(content).text
            } ?: run {
                Timber.w("Image description timed out after %d ms", REQUEST_TIMEOUT_MS)
                null
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Timber.w(e, "Image description failed")
            null
        }
    }

    override suspend fun googleSearch(query: String): InferenceResult {
        if (query.isBlank()) return InferenceResult.Failure("Empty search query")
        val prompt = "Use Google Search to answer the following question with up-to-date " +
            "information. Give a concise answer and cite the source URLs you relied on.\n\n" +
            "Question: $query"
        return runGenerateWithTimeout(
            model = groundedModel,
            content = userContent(prompt),
            errorPrefix = "Search failed",
            emptyMessage = "Empty response from grounded model",
        )
    }

    override suspend fun readUrl(url: String): InferenceResult {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return InferenceResult.Failure("Invalid URL: $url")
        }
        val prompt = "Fetch the web page at $trimmed and summarise the key information " +
            "for the user. Note if the page could not be retrieved."
        return runGenerateWithTimeout(
            model = groundedModel,
            content = userContent(prompt),
            errorPrefix = "Could not read URL",
            emptyMessage = "Empty response from grounded model",
        )
    }

    override suspend fun executeCode(task: String): InferenceResult {
        if (task.isBlank()) return InferenceResult.Failure("Empty code-execution task")
        val prompt = "Complete this task. Write and run Python code as needed, " +
            "then report the final answer concisely.\n\nTask: $task"
        return runGenerateWithTimeout(
            model = codeExecModel,
            content = userContent(prompt),
            errorPrefix = "Code execution failed",
            emptyMessage = "Empty response from code-execution model",
        )
    }

    private suspend fun runGenerateWithTimeout(
        model: com.google.firebase.ai.GenerativeModel,
        content: Content,
        errorPrefix: String,
        emptyMessage: String,
        preserveSource: Boolean = false,
    ): InferenceResult {
        return try {
            val response = withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
                model.generateContent(content)
            } ?: run {
                Timber.w("%s: timed out after %d ms", errorPrefix, REQUEST_TIMEOUT_MS)
                return InferenceResult.Failure("$errorPrefix: request timed out")
            }
            val text = response.text ?: return InferenceResult.Failure(emptyMessage)
            val source = if (preserveSource) response.inferenceSource.toAppSource() else InferenceSource.CLOUD
            Timber.d("Inference complete source=%s chars=%d", source, text.length)
            InferenceResult.Complete(text, source)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Timber.e(e, "%s", errorPrefix)
            InferenceResult.Failure("$errorPrefix: ${e.message}", e)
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
        /** Whole-stream timeout — covers slow first tokens and stalls. */
        const val STREAM_TIMEOUT_MS = 90_000L
        /** Single-shot non-streaming request timeout. */
        const val REQUEST_TIMEOUT_MS = 60_000L
    }

    private fun com.google.firebase.ai.InferenceSource.toAppSource(): InferenceSource =
        when (this) {
            com.google.firebase.ai.InferenceSource.ON_DEVICE -> InferenceSource.ON_DEVICE
            else -> InferenceSource.CLOUD
        }
}
