package com.copilot.android.agent.content

import android.graphics.Bitmap
import android.content.Context
import com.copilot.android.core.context.DeviceContextProvider
import com.copilot.android.core.inference.InferenceEngine
import com.copilot.android.core.inference.InferenceResult
import com.copilot.android.core.security.AdvancedProtectionPolicy
import com.copilot.android.core.security.SensitiveAppGuard
import com.copilot.android.service.CopilotAccessibilityService
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.suspendCancellableCoroutine
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Content enrichment tools backed by the [InferenceEngine].
 *
 * Features:
 *  - [proofreadText] — grammar/spelling correction via a constrained prompt
 *  - [describeImage] — Bitmap description (vision-capable backends only)
 *  - [describeScreen] — Takes a screenshot via AccessibilityService then describes it
 *  - [summariseText] — Free-form summarisation
 *
 * When the backend cannot handle a request (e.g. no vision support), each
 * function degrades gracefully and returns the original input or an
 * explanatory message.
 */
@Singleton
class ContentAgent @Inject constructor(
    @ApplicationContext private val context: Context,
    private val inferenceEngine: InferenceEngine,
    private val contextProvider: DeviceContextProvider,
) {
    // -----------------------------------------------------------------------
    // Proofreading
    // -----------------------------------------------------------------------

    suspend fun proofreadText(input: String): ProofreadResult {
        if (input.isBlank()) return ProofreadResult(input, false)

        return when (val result = inferenceEngine.generateText(
            systemPrompt = "You are a proofreader. Correct grammar and spelling only. " +
                "Return ONLY the corrected text, no commentary, no quotes.",
            userPrompt = input,
        )) {
            is InferenceResult.Complete -> {
                val corrected = result.fullText.trim()
                ProofreadResult(corrected, corrected != input.trim())
            }
            else -> ProofreadResult(input, false)
        }
    }

    // -----------------------------------------------------------------------
    // Image Description
    // -----------------------------------------------------------------------

    suspend fun describeImage(bitmap: Bitmap): String {
        val description = inferenceEngine.describeImage(
            image = bitmap,
            prompt = "Describe this screenshot concisely: what app or content is shown, " +
                "key text, buttons, and anything the user would want to know. " +
                "Ignore status bar icons unless relevant.",
        )
        return description ?: "Image description not available on this backend"
    }

    // -----------------------------------------------------------------------
    // Screen Description
    // -----------------------------------------------------------------------

    suspend fun describeScreen(): String {
        AdvancedProtectionPolicy.automationUnavailableMessage(context)?.let { return it }
        val snapshot = contextProvider.snapshot.value
        val foregroundPackage = snapshot.foregroundApp?.packageName
        if (snapshot.privacyShield?.active == true || SensitiveAppGuard.isProtected(foregroundPackage)) {
            return "Screen description blocked by Privacy Shield for ${snapshot.privacyShield?.appLabel ?: foregroundPackage ?: "protected app"}."
        }

        val service = CopilotAccessibilityService.instance
            ?: return "Accessibility Service not connected — cannot take screenshot"

        val bitmap = suspendCancellableCoroutine<Bitmap?> { cont ->
            service.takeScreenshotCompat { cont.resume(it) }
        } ?: return "Screenshot not available (requires Android 11+). " +
            "Current screen: see device context for text content."

        return try {
            describeImage(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    // -----------------------------------------------------------------------
    // Web grounding (Google Search + URL context, cloud backend)
    // -----------------------------------------------------------------------

    suspend fun webSearch(query: String): String {
        return when (val result = inferenceEngine.googleSearch(query)) {
            is InferenceResult.Complete -> result.fullText
            is InferenceResult.Failure -> "Web search failed: ${result.message}"
            else -> ""
        }
    }

    suspend fun readWebPage(url: String): String {
        return when (val result = inferenceEngine.readUrl(url)) {
            is InferenceResult.Complete -> result.fullText
            is InferenceResult.Failure -> "Could not read page: ${result.message}"
            else -> ""
        }
    }

    // -----------------------------------------------------------------------
    // Code execution (Gemini code-execution tool)
    // -----------------------------------------------------------------------

    suspend fun executeCode(task: String): String {
        return when (val result = inferenceEngine.executeCode(task)) {
            is InferenceResult.Complete -> result.fullText
            is InferenceResult.Failure -> "Code execution failed: ${result.message}"
            else -> ""
        }
    }

    // -----------------------------------------------------------------------
    // Generic summarisation / free-form
    // -----------------------------------------------------------------------

    suspend fun summariseText(text: String, instruction: String = "Summarise concisely:"): String {
        return when (val result = inferenceEngine.generateText(
            systemPrompt = "You are a helpful assistant that summarises and processes text.",
            userPrompt = "$instruction\n\n$text",
        )) {
            is InferenceResult.Complete -> result.fullText
            is InferenceResult.Failure -> "Summarisation failed: ${result.message}"
            else -> ""
        }
    }
}

data class ProofreadResult(
    val correctedText: String,
    val wasChanged: Boolean,
) {
    fun diff(original: String): String {
        if (!wasChanged) return ""
        return "Original: $original\nSuggested: $correctedText"
    }
}
