package com.copilot.android.core.inference

import java.net.URI

object OpenAIProviderConfig {
    const val DEFAULT_BASE_URL = "https://integrate.api.nvidia.com/v1"
    const val DEFAULT_MODEL = "thinkingmachines/inkling-2-mini"
    const val DEFAULT_DECISION_MODEL = "perplexity-ai/pplx-decider-v1-3"

    /** Ordered chat-model candidates; the first is the primary, the rest are fallbacks. */
    val DEFAULT_CHAT_MODELS = listOf(
        "thinkingmachines/inkling-2-mini",
        "thinkingmachines/inkling-2-small",
        "moonshotai/kimi-k3_1-pro",
        "nvidia/nemotron-3.5-bolt-e4b",
    )

    fun normalizeBaseUrl(value: String): String? {
        val normalized = value.trim().trimEnd('/')
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
        return normalized
    }

    fun clientBaseUrl(value: String): String {
        val normalized = normalizeBaseUrl(value).orEmpty()
        return if (normalized.endsWith("/v1", ignoreCase = true)) normalized.dropLast(3) else normalized
    }
}