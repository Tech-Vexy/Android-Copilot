package com.copilot.android.davoice.agent

import android.util.Log
import com.copilot.android.davoice.util.Obj
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

// The on-device agent model: DaVoice Personal Agent 0.6B (Qwen3-0.6B fine-tuned for voice
// agents, q4_0, ~382 MB), downloaded on first use and sha256-checked — the same file the
// DaVoice React Native / Flutter examples use for their default voice agent.

data class PrebuiltState(val url: String, val sha256: String, val sizeBytes: Long)

/** One downloadable model and its load settings. */
class DavoiceModelConfig(
    val id: String,
    val displayName: String,
    val filename: String,
    val url: String,
    val sizeBytes: Long,
    val sha256: String,
    val contextSize: Int = 8192,
    /** Qwen3 chat template (thinking off); sent to the agent core as "chatTemplate". */
    val chatTemplate: Obj = CopilotModels.qwen3Template,
    val prebuiltStates: Map<String, PrebuiltState> = emptyMap(),
)

object CopilotModels {
    private const val R2 = "https://pub-27f94b1602c647ab95a601086cf52820.r2.dev/agent-llm"

    /** Qwen3's chat format, thinking off. */
    val qwen3Template: Obj = mapOf(
        "systemPrefix" to "<|im_start|>system\n",
        "userPrefix" to "<|im_start|>user\n",
        "assistantPrefix" to "<|im_start|>assistant\n",
        "turnSuffix" to "<|im_end|>\n",
        "systemMode" to "role",
        "stopSequences" to listOf("<|im_end|>"),
        "generationPrefix" to "<think>\n\n</think>\n\n",
        "spacedToolJson" to true,
    )

    /** DaVoice Personal Agent 0.6B — the voice-agent default in the DaVoice examples. */
    val personalAgent = DavoiceModelConfig(
        id = "davoice-personal-agent-0.6b",
        displayName = "DaVoice Personal Agent 0.6B",
        filename = "davoice-agent-qwen3-0.6b-vw-ft7f2-it900-q4_0.gguf",
        url = "$R2/ft7f2_it900-q4_0.gguf",
        sizeBytes = 381_565_920L,
        sha256 = "2826a24b9391a40c2933370a15deb342d530ddee904687c649a898738bdbcf6b",
        contextSize = 8192,
    )

    val default: DavoiceModelConfig = personalAgent
}

class ModelStore(baseDir: File, private val model: DavoiceModelConfig = CopilotModels.default) {
    private val dir = File(baseDir, "local_llm/models")
    private val http = OkHttpClient.Builder().connectTimeout(30, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    val modelFile get() = File(dir, model.filename)
    fun isDownloaded() = modelFile.exists()

    private val kvPrefix = "${model.filename}.${model.sha256.take(12)}.ctx${model.contextSize}."

    /** A saved KV state for the prompt's system part ([promptKey], see [stablePromptKey]). */
    fun kvStatePath(promptKey: String) = File(dir, "$kvPrefix$promptKey.kvstate").path
    private fun prebuiltStatePath(language: String) = File(dir, "${kvPrefix}prebuilt-$language.kvstate")

    /** Downloads the model (sha256 checked; a temporary file renamed when complete). */
    suspend fun download(onProgress: (Double) -> Unit) = withContext(Dispatchers.IO) {
        if (modelFile.exists()) return@withContext
        fetch(model.url, modelFile, model.sha256, model.sizeBytes, onProgress)
    }

    /** The pre-warmed state of [language], downloaded if there is one and the phone has not saved its own; null when none. A failure
     *  only logs: the phone then warms up itself. */
    suspend fun downloadPrebuiltState(language: String, onProgress: (Double) -> Unit): String? = withContext(Dispatchers.IO) {
        val entry = model.prebuiltStates[language] ?: return@withContext null
        val dest = prebuiltStatePath(language)
        if (dest.exists()) return@withContext dest.path
        // the phone already saved its own state for this language (states are named "<language>-<prompt hash>")
        if (dir.listFiles()?.any { it.name.startsWith("$kvPrefix$language-") && it.name.endsWith(".kvstate") } == true) return@withContext null
        try {
            fetch(entry.url, dest, entry.sha256, entry.sizeBytes, onProgress)
            dest.path
        } catch (t: Throwable) {
            Log.w("LocalLLM", "pre-warmed state not downloaded (the phone warms up itself): $t")
            null
        }
    }

    private fun fetch(url: String, dest: File, sha256: String, size: Long, onProgress: (Double) -> Unit) {
        dir.mkdirs()
        val temp = File(dest.path + ".download")
        try {
            http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) throw IllegalStateException("download failed: HTTP ${response.code}")
                val body = response.body ?: throw IllegalStateException("download failed: no body")
                val total = if (body.contentLength() > 0) body.contentLength() else size
                val digest = MessageDigest.getInstance("SHA-256")
                var received = 0L
                var lastReport = 0L
                body.byteStream().use { input ->
                    temp.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            received += n
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 100) {
                                lastReport = now
                                onProgress(received.toDouble() / total)
                            }
                        }
                    }
                }
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                if (hex != sha256.lowercase()) throw IllegalStateException("download failed: checksum mismatch")
            }
            if (!temp.renameTo(dest)) throw IllegalStateException("could not save ${dest.name}")
            onProgress(1.0)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** Saved states: the newest [KV_STATES_KEPT] are kept, the others deleted (each is ~430 MB). */
    fun deleteOldStates() {
        val states = dir.listFiles()?.filter { it.name.endsWith(".kvstate") || it.name.endsWith(".kvstate.tmp") }?.sortedByDescending { it.lastModified() } ?: return
        var kept = 0
        for (f in states) {
            if (f.name.startsWith(kvPrefix) && !f.name.endsWith(".tmp") && kept < KV_STATES_KEPT) {
                kept++
                continue
            }
            f.delete()
        }
    }

    companion object {
        const val KV_STATES_KEPT = 2
    }
}

/** Which saved state fits this prompt: a hash of its system part WITHOUT the date line (which changes every day). FNV-1a, 32 bits. */
fun stablePromptKey(prompt: String, dateText: String): String {
    val userAt = prompt.indexOf("<|im_start|>user")
    val system = (if (userAt >= 0) prompt.substring(0, userAt) else prompt).split(dateText).joinToString("")
    var h = 0x811c9dc5L
    for (unit in system) {
        h = h xor unit.code.toLong()
        h = (h * 0x01000193L) and 0xffffffffL
    }
    return h.toString(16).padStart(8, '0')
}
