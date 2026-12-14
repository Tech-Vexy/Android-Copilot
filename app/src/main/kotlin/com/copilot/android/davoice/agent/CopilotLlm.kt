package com.copilot.android.davoice.agent

import android.content.Context
import android.util.Log
import com.copilot.android.agent.device.DeviceActionExecutor
import com.copilot.android.agent.device.DeviceCapabilityRegistry
import com.copilot.android.agent.memory.MemoryAgent
import com.copilot.android.agent.workflow.WorkflowAgent
import com.copilot.android.core.inference.InferenceEngine
import com.copilot.android.core.inference.InferenceResult
import com.copilot.android.davoice.util.Obj
import com.copilot.android.davoice.util.asList
import com.copilot.android.davoice.util.asObj
import com.copilot.android.davoice.util.str
import com.davoice.llm.LocalLLMEngine
import com.davoice.llm.LocalLLMLoadOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// The agent side of the DaVoice pipeline (port of the DaVoice example's CarLlm):
// downloads and loads the on-device model, configures the shared native agent
// core with Copilot's agent pack + device tools, and runs turns. History uses
// the agent's shape: role user / model, text, and a model reply's toolMessages.

/** e.g. "Saturday, October 17, 2026". */
fun currentDateText(now: Date = Date()): String =
    SimpleDateFormat("EEEE, MMMM d, yyyy", Locale.US).format(now)

class CopilotLlm(
    private val context: Context,
    private val licenseKey: String,
    private val capabilityRegistry: DeviceCapabilityRegistry,
    private val actionExecutor: DeviceActionExecutor,
    private val memoryAgent: MemoryAgent,
    private val workflowAgent: WorkflowAgent,
    private val inferenceEngine: InferenceEngine,
) {
    private val engine = LocalLLMEngine()
    private val layer2 = LocalLLMEngine()
    private val model = CopilotModels.default
    val store = ModelStore(context.filesDir, model)

    private val agentLock = Mutex()
    private var agent: AgentClient? = null
    private var configuredFor: AgentClient? = null
    private val loadLock = Mutex()
    @Volatile private var loaded = false
    val isModelReady get() = loaded

    // The chat, in the agent core's history shape. Kept here so a restarted app
    // can re-seed it if we later persist transcripts.
    private val history = mutableListOf<Obj>()
    val chatHistory: List<Obj> get() = history.toList()

    private suspend fun agent(): AgentClient = agentLock.withLock {
        agent?.let { return it }
        val dir = context.filesDir
        val created = withContext(Dispatchers.IO) {
            AgentClient.create(
                engine, layer2,
                mapOf(
                    "pack" to mapOf("agent" to CopilotAgentPack.load(context), "skills" to emptyList<Any?>()),
                    "databasePath" to File(dir, "davoice_agent_copilot.db").path,
                    "chatLogPath" to File(dir, "davoice_chat.log").path,
                    "webSearch" to mapOf("engine" to "wikipedia", "wikipediaLanguage" to "en"),
                ),
                onEvent = { e -> if (e.type == "log") Log.i("DavoiceAgent", "${str(e.json["level"])}: ${str(e.json["message"])}") },
                onRequest = { request -> answerRequest(request) },
            )
        }
        created.setTools(
            CopilotAgentTools.build(
                capabilityRegistry, actionExecutor, memoryAgent, workflowAgent,
                onProgress = { _, _, _ -> },
            ),
        )
        agent = created
        configuredFor = null
        created
    }

    /** The agent's requests to the app: confirmTool for risky device actions, remote hand-over for the cloud model. */
    private fun answerRequest(request: Obj): Any? = when (request["type"]) {
        "confirmTool" -> {
            // handled by DavoiceVoiceManager through a callback set before turns;
            // never blocks here — the manager supplies the answer via confirmToolHandler.
            confirmToolHandler?.invoke(request) ?: mapOf("confirmed" to false)
        }
        "remote" -> remoteAnswer(request)
        else -> throw IllegalStateException("The app does not answer \"${str(request["type"])}\" requests.")
    }

    /** Set by DavoiceVoiceManager; returns {"confirmed": true/false}. */
    @Volatile var confirmToolHandler: ((Obj) -> Any?)? = null

    /** The agent, configured for the Personal Agent model. */
    private suspend fun agentForModel(): AgentClient {
        val a = agent()
        if (configuredFor !== a) {
            configuredFor = a
            a.configure(
                mapOf(
                    "chatTemplate" to model.chatTemplate,
                    "remote" to mapOf("enabled" to true, "timeoutMs" to 20000),
                    "intentRouter" to false,
                    "webSearchTool" to true,
                    "timeTool" to true,
                    "memory" to mapOf("profile" to "small"),
                    "sampling" to mapOf("temperature" to 0),
                ),
            )
        }
        return a
    }

    /** Questions the local model can't answer go to Copilot's cloud inference provider. */
    private fun remoteAnswer(request: Obj): Any? {
        val query = str(request["query"]) .ifBlank { str(request["userText"]) }
        val historyText = request["history"].asList().joinToString("\n") { h ->
            val o = h.asObj()
            val role = str(o["role"]).ifBlank { "user" }
            "$role: ${str(o["text"])}"
        }
        val prompt = buildString {
            append("You are Copilot, a helpful voice assistant on the user's phone. ")
            append("Answer briefly and conversationally — your reply is spoken aloud.\n")
            if (historyText.isNotBlank()) append("\nRecent conversation:\n$historyText\n")
            append("\nQuestion: $query")
        }
        return try {
            val result = kotlinx.coroutines.runBlocking {
                withTimeoutOrNullRemote { inferenceEngine.generateText(REMOTE_SYSTEM, prompt) }
            }
            when (result) {
                is InferenceResult.Complete -> mapOf("text" to result.fullText)
                is InferenceResult.Failure -> mapOf("failure" to (result.message.ifBlank { "remote failed" }))
                else -> mapOf("failure" to "remote unavailable")
            }
        } catch (t: Throwable) {
            mapOf("failure" to (t.message ?: "remote failed"))
        }
    }

    private suspend fun <T> withTimeoutOrNullRemote(block: suspend () -> T): T? =
        kotlinx.coroutines.withTimeoutOrNull(25_000) { block() }

    /** Downloads (if needed) and loads the model. Call when the voice session opens, never mid-turn. */
    suspend fun ensureLoaded(onDownloadProgress: (Double) -> Unit) = loadLock.withLock {
        if (loaded) return@withLock
        if (!store.isDownloaded()) store.download(onDownloadProgress)
        withContext(Dispatchers.IO) {
            check(engine.setLicense(licenseKey)) { "The DaVoice license was rejected" }
            engine.loadModel(store.modelFile.path, LocalLLMLoadOptions(model.contextSize))
        }
        loaded = true
    }

    /** Warms the agent: model load + one brief generation so the first real turn is fast. */
    suspend fun warmUp(onDownloadProgress: (Double) -> Unit = {}) = coroutineScope {
        ensureLoaded(onDownloadProgress)
        try {
            val a = agentForModel()
            val prompt = a.call("prompt", mapOf("text" to "Hello", "history" to emptyList<Obj>(), "date" to currentDateText())) as? String ?: return@coroutineScope
            val statePath = store.kvStatePath("${model.id}-${stablePromptKey(prompt, currentDateText())}")
            if (File(statePath).exists()) {
                try {
                    withContext(Dispatchers.IO) { engine.loadState(statePath) }
                } catch (t: Throwable) {
                    Log.w("LocalLLM", "KV state not usable: $t")
                    File(statePath).delete()
                }
            }
            val done = CompletableDeferred<Int>()
            var tokens = 0
            engine.generateStream(prompt, { _, finished ->
                if (finished) done.complete(tokens) else if (++tokens == 4) engine.cancel()
            }, { error -> done.completeExceptionally(error) })
            done.await()
        } catch (t: Throwable) {
            Log.w("LocalLLM", "warm-up skipped: $t")
        }
    }

    /** One turn. Reply text streams to [onDelta]; everything else goes to [onEvent]. */
    suspend fun turn(userText: String, onDelta: (String) -> Unit, onEvent: (AgentEvent) -> Unit): TurnResult {
        ensureLoaded {}
        val a = agentForModel()
        history += mapOf("role" to "user", "text" to userText)
        return try {
            val result = a.turn(
                mapOf("text" to userText, "history" to history.toList(), "date" to currentDateText()),
            ) { e -> if (e.type == "text") onDelta(e.text) else onEvent(e) }
            history += mapOf("role" to "model", "text" to result.text, "toolMessages" to result.toolMessages)
            result
        } finally {
            if (history.size > MAX_HISTORY * 2) history.subList(0, history.size - MAX_HISTORY * 2).clear()
        }
    }

    suspend fun cancel() {
        agent?.cancel()
    }

    suspend fun shutdown() {
        agent?.close()
        agent = null
        configuredFor = null
        withContext(Dispatchers.IO) {
            engine.unloadModel()
            layer2.unloadModel()
        }
        loaded = false
    }

    companion object {
        private const val MAX_HISTORY = 30
        private const val REMOTE_SYSTEM =
            "You are Copilot, a helpful voice assistant on the user's Android phone. " +
                "Answer briefly and conversationally — your reply is spoken aloud."
    }
}
