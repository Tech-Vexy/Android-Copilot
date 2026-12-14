package com.copilot.android.core.inference

import ai.koog.http.client.okhttp.OkHttpKoogHttpClient
import ai.koog.prompt.dsl.prompt
import ai.koog.prompt.executor.clients.openai.OpenAIClientSettings
import ai.koog.prompt.executor.clients.openai.OpenAILLMClient
import ai.koog.prompt.llm.LLMCapability
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.streaming.StreamFrame
import com.copilot.android.core.InferenceSource
import com.copilot.android.core.telemetry.AgentTracing
import com.copilot.android.data.prefs.CopilotPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** Cloud-only inference through Koog's OpenAI-compatible client. */
@Singleton
class KoogInferenceEngine @Inject constructor(
    private val preferences: CopilotPreferences,
) : InferenceEngine {

    override suspend fun generateText(
        systemPrompt: String,
        userPrompt: String,
    ): InferenceResult {
        val results = streamModel(
            systemPrompt, userPrompt,
            includeTools = false,
            role = ModelRole.DECISION,
        ).toList()
        return results.filterIsInstance<InferenceResult.Complete>().lastOrNull()
            ?: results.filterIsInstance<InferenceResult.Failure>().lastOrNull()
            ?: InferenceResult.Failure("The provider returned no response")
    }

    override fun streamText(
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult> = streamModel(
        systemPrompt, userPrompt,
        includeTools = true,
        role = ModelRole.CHAT,
    )

    override fun streamComputerUseText(
        systemPrompt: String,
        userPrompt: String,
    ): Flow<InferenceResult> = streamModel(
        systemPrompt, userPrompt,
        includeTools = true,
        role = ModelRole.CHAT,
    )

    /** Which model pool a request draws from. */
    private enum class ModelRole { CHAT, DECISION }

    private fun streamModel(
        systemPrompt: String,
        userPrompt: String,
        includeTools: Boolean,
        role: ModelRole,
    ): Flow<InferenceResult> = channelFlow {
        val apiKey = preferences.getOpenAiApiKey()
        if (apiKey.isNullOrBlank()) {
            send(InferenceResult.Failure("Add an OpenAI-compatible API key in Settings → Integrations."))
            return@channelFlow
        }

        val configuredUrl = preferences.openAiBaseUrl.first()
        val baseUrl = OpenAIProviderConfig.normalizeBaseUrl(configuredUrl)
        if (baseUrl == null) {
            send(InferenceResult.Failure("The OpenAI-compatible provider URL is invalid."))
            return@channelFlow
        }

        val candidates = resolveModelCandidates(role)
        if (candidates.isEmpty()) {
            send(InferenceResult.Failure("Set a model name in Settings → Integrations."))
            return@channelFlow
        }

        var lastFailure: InferenceResult.Failure? = null
        for (modelId in candidates) {
            when (
                val outcome = runStreamingAttempt(
                    apiKey = apiKey,
                    baseUrl = baseUrl,
                    modelId = modelId,
                    systemPrompt = systemPrompt,
                    userPrompt = userPrompt,
                    includeTools = includeTools,
                ) { send(it) }
            ) {
                is AttemptResult.Success -> {
                    send(
                        InferenceResult.Complete(
                            fullText = outcome.text,
                            source = InferenceSource.CLOUD,
                            toolCalls = outcome.toolCalls,
                        ),
                    )
                    return@channelFlow
                }
                is AttemptResult.Failed -> {
                    lastFailure = outcome.failure
                    if (outcome.emittedOutput) {
                        // Partial tokens already reached the user — don't retry
                        // with another model and duplicate the response.
                        send(outcome.failure)
                        return@channelFlow
                    }
                    Timber.i(
                        "Model '%s' failed before producing output (%s); trying fallback",
                        modelId, outcome.failure.message,
                    )
                }
            }
        }
        send(lastFailure ?: InferenceResult.Failure("The provider returned no response"))
    }

    /** Ordered model candidates for [role]: the user's configured model first, then defaults. */
    private suspend fun resolveModelCandidates(role: ModelRole): List<String> {
        val chat = (listOf(preferences.openAiModel.first()) + preferences.openAiChatModels.first())
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()
        return when (role) {
            ModelRole.CHAT -> chat
            ModelRole.DECISION -> (listOf(preferences.openAiDecisionModel.first()) + chat)
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinct()
        }
    }

    private sealed interface AttemptResult {
        data class Success(val text: String, val toolCalls: List<ModelToolCall>) : AttemptResult
        data class Failed(
            val failure: InferenceResult.Failure,
            /** True when partial tokens were already streamed to the caller. */
            val emittedOutput: Boolean,
        ) : AttemptResult
    }

    private suspend fun runStreamingAttempt(
        apiKey: String,
        baseUrl: String,
        modelId: String,
        systemPrompt: String,
        userPrompt: String,
        includeTools: Boolean,
        onPartial: suspend (InferenceResult) -> Unit,
    ): AttemptResult {
        val model = LLModel(
            provider = LLMProvider.OpenAI,
            id = modelId,
            capabilities = listOf(
                LLMCapability.Completion,
                LLMCapability.Tools,
                LLMCapability.Temperature,
                LLMCapability.OpenAIEndpoint.Completions,
            ),
            contextLength = 128_000,
        )
        val tools = if (includeTools) AgentToolDeclarations.declarations else emptyList()
        val requestPrompt = prompt("android-copilot") {
            if (systemPrompt.isNotBlank()) system(systemPrompt)
            user(userPrompt)
        }

        var client: OpenAILLMClient? = null
        val accumulatedText = StringBuilder()
        val toolCalls = mutableListOf<ModelToolCall>()
        var emittedOutput = false
        try {
            val openAiClient = OpenAILLMClient(
                apiKey = apiKey,
                settings = OpenAIClientSettings(
                    baseUrl = OpenAIProviderConfig.clientBaseUrl(baseUrl),
                ),
                httpClientFactory = OkHttpKoogHttpClient.Factory(),
            )
            client = openAiClient
            val completed = AgentTracing.span(
                name = "chat $modelId",
                operation = "gen_ai.chat",
                data = mapOf(
                    "gen_ai.operation.name" to "chat",
                    "gen_ai.provider.name" to "openai",
                    "gen_ai.request.model" to modelId,
                    "gen_ai.request.tools" to includeTools,
                    "gen_ai.response.streaming" to true,
                    "gen_ai.input.messages" to inputMessagesJson(systemPrompt, userPrompt),
                ),
            ) { ctx ->
                val requestStartNanos = System.nanoTime()
                var firstDeltaNanos = -1L
                var endFrame: StreamFrame.End? = null
                val finished = withTimeoutOrNull(STREAM_TIMEOUT_MS) {
                    openAiClient.executeStreaming(requestPrompt, model, tools).collect { frame ->
                        when (frame) {
                            is StreamFrame.TextDelta -> {
                                if (firstDeltaNanos < 0) firstDeltaNanos = System.nanoTime()
                                accumulatedText.append(frame.text)
                                emittedOutput = true
                                onPartial(InferenceResult.Partial(frame.text))
                            }
                            is StreamFrame.ToolCallComplete -> frame.toModelToolCall()?.let(toolCalls::add)
                            is StreamFrame.End -> endFrame = frame
                            else -> Unit
                        }
                    }
                    true
                }
                ctx.span?.let { span ->
                    endFrame?.let { end ->
                        end.finishReason?.takeIf { it.isNotBlank() }?.let {
                            span.setData("gen_ai.response.finish_reasons", it)
                        }
                        end.metaInfo.let { meta ->
                            meta.modelId?.takeIf { it.isNotBlank() }?.let {
                                span.setData("gen_ai.response.model", it)
                            }
                            val inputTokens = meta.inputTokensCount
                            val outputTokens = meta.outputTokensCount
                            if (inputTokens != null) {
                                span.setData("gen_ai.usage.input_tokens", inputTokens)
                            }
                            if (outputTokens != null) {
                                span.setData("gen_ai.usage.output_tokens", outputTokens)
                            }
                            meta.totalTokensCount?.let {
                                span.setData("gen_ai.usage.total_tokens", it)
                            }
                            ctx.usage.add(inputTokens, outputTokens)
                        }
                    }
                    if (firstDeltaNanos >= 0) {
                        span.setData(
                            "gen_ai.response.time_to_first_chunk",
                            (firstDeltaNanos - requestStartNanos) / 1_000_000_000.0,
                        )
                    }
                    span.setData(
                        "gen_ai.output.messages",
                        outputMessagesJson(accumulatedText.toString(), toolCalls),
                    )
                }
                finished
            }
            return if (completed == null) {
                AttemptResult.Failed(
                    InferenceResult.Failure("Response timed out — the provider took too long to reply."),
                    emittedOutput,
                )
            } else {
                AttemptResult.Success(accumulatedText.toString(), toolCalls)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Timber.e(e, "Koog inference request failed for model %s", modelId)
            return AttemptResult.Failed(
                InferenceResult.Failure("Provider request failed: ${e.message}", e),
                emittedOutput,
            )
        } finally {
            runCatching { client?.close() }
        }
    }

    /** `gen_ai.input.messages` payload: system + user messages in Sentry's parts format. */
    private fun inputMessagesJson(systemPrompt: String, userPrompt: String): String = buildJsonArray {
        if (systemPrompt.isNotBlank()) {
            addJsonObject {
                put("role", "system")
                putJsonArray("parts") {
                    addJsonObject {
                        put("type", "text")
                        put("content", AgentTracing.truncateForSpan(systemPrompt))
                    }
                }
            }
        }
        addJsonObject {
            put("role", "user")
            putJsonArray("parts") {
                addJsonObject {
                    put("type", "text")
                    put("content", AgentTracing.truncateForSpan(userPrompt))
                }
            }
        }
    }.toString()

    /** `gen_ai.output.messages` payload: assistant text plus tool_call parts. */
    private fun outputMessagesJson(text: String, toolCalls: List<ModelToolCall>): String = buildJsonArray {
        addJsonObject {
            put("role", "assistant")
            putJsonArray("parts") {
                if (text.isNotBlank()) {
                    addJsonObject {
                        put("type", "text")
                        put("content", AgentTracing.truncateForSpan(text))
                    }
                }
                toolCalls.forEachIndexed { index, call ->
                    addJsonObject {
                        put("type", "tool_call")
                        put("id", "call_$index")
                        put("name", call.name)
                        put(
                            "arguments",
                            buildJsonObject {
                                call.args.forEach { (key, value) -> put(key, value) }
                            },
                        )
                    }
                }
            }
        }
    }.toString()

    private fun StreamFrame.ToolCallComplete.toModelToolCall(): ModelToolCall? {
        if (name.isBlank()) return null
        val args = contentJsonResult.getOrNull() ?: return null
        return ModelToolCall(
            name = name,
            args = args.mapNotNull { (key, value) ->
                when {
                    value is JsonNull -> null
                    value is JsonPrimitive -> key to value.content
                    else -> key to value.toString()
                }
            }.toMap(),
        )
    }

    private companion object {
        const val STREAM_TIMEOUT_MS = 90_000L
    }
}