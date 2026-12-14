package com.copilot.android.core.inference

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenAIProviderConfigTest {

    @Test
    fun `NVIDIA defaults use an OpenAI compatible endpoint and model`() {
        assertEquals("https://integrate.api.nvidia.com/v1", OpenAIProviderConfig.DEFAULT_BASE_URL)
        assertEquals("thinkingmachines/inkling-2-mini", OpenAIProviderConfig.DEFAULT_MODEL)
        assertEquals(
            "https://integrate.api.nvidia.com",
            OpenAIProviderConfig.clientBaseUrl(OpenAIProviderConfig.DEFAULT_BASE_URL),
        )
    }

    @Test
    fun `normalizes trailing slash and strips v1 for Koog endpoint joining`() {
        val url = OpenAIProviderConfig.normalizeBaseUrl(" https://api.example.com/openai/v1/ ")

        assertEquals("https://api.example.com/openai/v1", url)
        assertEquals("https://api.example.com/openai", OpenAIProviderConfig.clientBaseUrl(url.orEmpty()))
    }

    @Test
    fun `accepts only HTTPS endpoints without embedded credentials or query`() {
        assertTrue(OpenAIProviderConfig.normalizeBaseUrl("https://api.example.com/v1") != null)
        assertNull(OpenAIProviderConfig.normalizeBaseUrl("http://api.example.com/v1"))
        assertNull(OpenAIProviderConfig.normalizeBaseUrl("https://user:pass@api.example.com/v1"))
        assertNull(OpenAIProviderConfig.normalizeBaseUrl("https://api.example.com/v1?token=secret"))
    }
}