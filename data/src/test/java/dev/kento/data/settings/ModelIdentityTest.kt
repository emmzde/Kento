package dev.kento.data.settings

import org.junit.Assert.*
import org.junit.Test

class ModelIdentityTest {
    @Test fun orderAndAmbiguity() {
        val ids = setOf("openai/gpt-4o", "alibaba/qwen3-8b", "groq/llama-3", "host/llama-3")
        fun hint(raw: String) = ModelIdentity.find("openai", raw, ids)?.confidence
        assertEquals(ModelIdentity.Confidence.EXACT, hint("models/GPT-4o"))
        assertEquals(ModelIdentity.Confidence.CANONICAL, hint("alibaba/qwen3-8b"))
        assertEquals(ModelIdentity.Confidence.NORMALIZED, hint("Qwen/Qwen3-8B-Instruct-2026-09-25:free"))
        assertEquals(ModelIdentity.Confidence.FAMILY, hint("llama-3"))
        assertEquals(ModelIdentity.Confidence.FAMILY, hint("deepseek-ai/deepseek-new-20261022"))
        assertNull(hint("unlisted/unknown"))
        assertNull(hint("gptwrong"))
    }
}
