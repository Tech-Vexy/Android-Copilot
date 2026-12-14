package com.copilot.android.core.telemetry

import io.sentry.ITransaction
import io.sentry.ISpan
import io.sentry.Sentry
import io.sentry.SpanStatus
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/**
 * Thin wrapper around the Sentry tracing API for agent instrumentation, aligned
 * with Sentry's `gen_ai.*` span conventions so traces show up in Agent
 * Monitoring, Conversations, and the LLM Calls views.
 *
 * Span hierarchy:
 *  - `gen_ai.invoke_agent` transaction per agent turn (chat message)
 *    └─ `gen_ai.chat` child span per model request (tokens, latency, TTFT)
 *    └─ `gen_ai.execute_tool` child span per device action
 *    └─ `workflow.execute` child span when a workflow runs inside a turn
 *
 * [AgentTraceContext] travels in the coroutine context, so child spans attach
 * to the active agent span across flow collection and `withContext` hops.
 * Calls made outside an agent turn fall back to standalone transactions.
 *
 * Prompts and tool payloads ARE recorded on `gen_ai.input.messages`,
 * `gen_ai.output.messages`, `gen_ai.tool.call.arguments`, and
 * `gen_ai.tool.call.result` (truncated) — required for the Conversations
 * transcript view. This data goes only to the project's own Sentry org.
 */
object AgentTracing {

    const val DEFAULT_AGENT_NAME = "Copilot"

    /** Max characters of prompt/tool payload attached to a single span attribute. */
    const val MAX_SPAN_VALUE_CHARS = 8_000

    /** Truncates a payload for attachment to a span attribute. */
    fun truncateForSpan(content: String, maxChars: Int = MAX_SPAN_VALUE_CHARS): String =
        if (content.length <= maxChars) content
        else content.take(maxChars) + "…[truncated ${content.length - maxChars} chars]"

    /** Token totals aggregated across every model call in one agent run. */
    class TokenUsage {
        @Volatile var inputTokens: Int = 0
            private set
        @Volatile var outputTokens: Int = 0
            private set
        val totalTokens: Int get() = inputTokens + outputTokens

        @Synchronized
        fun add(input: Int?, output: Int?) {
            if (input != null) inputTokens += input
            if (output != null) outputTokens += output
        }
    }

    /**
     * Coroutine-context element carrying the active agent span plus shared
     * conversation metadata. Child spans reuse the same [usage] accumulator so
     * the root `invoke_agent` span can report per-run token totals.
     */
    class AgentTraceContext(
        val span: ISpan?,
        val conversationId: String?,
        val agentName: String,
        val usage: TokenUsage = TokenUsage(),
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<AgentTraceContext>
    }

    /** Starts a transaction, or returns null when Sentry is disabled. */
    fun startTransaction(
        name: String,
        operation: String,
        data: Map<String, Any> = emptyMap(),
    ): ITransaction? {
        if (!Sentry.isEnabled()) return null
        return try {
            Sentry.startTransaction(name, operation).also { tx ->
                data.forEach { (key, value) -> tx.setData(key, value) }
            }
        } catch (e: Exception) {
            Timber.w(e, "Failed to start Sentry transaction %s", name)
            null
        }
    }

    /**
     * Runs [block] inside a new transaction. The transaction becomes the active
     * agent span for the duration of [block], so nested [span] calls attach as
     * children in the same trace. Token usage accumulated by children is
     * written to the transaction as `gen_ai.usage.*` totals on finish.
     */
    suspend fun <T> trace(
        name: String,
        operation: String,
        data: Map<String, Any> = emptyMap(),
        conversationId: String? = null,
        agentName: String = DEFAULT_AGENT_NAME,
        block: suspend (AgentTraceContext) -> T,
    ): T {
        val autoData = buildMap {
            conversationId?.let { put("gen_ai.conversation.id", it) }
            put("gen_ai.agent.name", agentName)
        }
        val tx = startTransaction(name, operation, autoData + data)
        val ctx = AgentTraceContext(span = tx, conversationId = conversationId, agentName = agentName)
        return try {
            withContext(ctx) {
                try {
                    block(ctx)
                } catch (e: Throwable) {
                    tx?.throwable = e
                    tx?.status = SpanStatus.INTERNAL_ERROR
                    throw e
                }
            }
        } finally {
            tx?.let {
                val usage = ctx.usage
                if (usage.totalTokens > 0) {
                    it.setData("gen_ai.usage.input_tokens", usage.inputTokens)
                    it.setData("gen_ai.usage.output_tokens", usage.outputTokens)
                    it.setData("gen_ai.usage.total_tokens", usage.totalTokens)
                }
                it.finish()
            }
        }
    }

    /**
     * Runs [block] inside a child span of the active agent span (same trace),
     * or inside a standalone transaction when no agent span is active — e.g.
     * model calls made by memory distillation or standalone inference.
     */
    suspend fun <T> span(
        name: String,
        operation: String,
        data: Map<String, Any> = emptyMap(),
        block: suspend (AgentTraceContext) -> T,
    ): T {
        val parentCtx = coroutineContext[AgentTraceContext.Key]
        val parent = parentCtx?.span
        if (parentCtx == null || parent == null || parent.isNoOp || parent.isFinished) {
            return trace(
                name = name,
                operation = operation,
                data = data,
                conversationId = parentCtx?.conversationId,
                agentName = parentCtx?.agentName ?: DEFAULT_AGENT_NAME,
                block = block,
            )
        }

        val childData = buildMap {
            parentCtx.conversationId?.let { put("gen_ai.conversation.id", it) }
            put("gen_ai.agent.name", parentCtx.agentName)
            putAll(data)
        }
        val child = try {
            parent.startChild(operation, name)
        } catch (e: Exception) {
            Timber.w(e, "Failed to start Sentry child span %s", name)
            null
        }
        if (child == null || child.isNoOp) {
            return block(parentCtx)
        }
        childData.forEach { (key, value) -> child.setData(key, value) }

        val childCtx = AgentTraceContext(
            span = child,
            conversationId = parentCtx.conversationId,
            agentName = parentCtx.agentName,
            usage = parentCtx.usage,
        )
        return try {
            withContext(childCtx) {
                try {
                    block(childCtx)
                } catch (e: Throwable) {
                    child.throwable = e
                    child.status = SpanStatus.INTERNAL_ERROR
                    throw e
                }
            }
        } finally {
            child.finish()
        }
    }
}
