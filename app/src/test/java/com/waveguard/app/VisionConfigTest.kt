package com.waveguard.app

import com.waveguard.app.VisionConfig.Provider
import org.junit.Assert.assertEquals
import org.junit.Test

class VisionConfigTest {
    @Test fun detectsMajorApiProvidersByKeyPrefix() {
        assertEquals(Provider.GEMINI, VisionConfig.detectProvider("AIzaSyDummyKey123"))
        assertEquals(Provider.HUGGINGFACE, VisionConfig.detectProvider("hf_abcdef123456"))
        assertEquals(Provider.GROK, VisionConfig.detectProvider("xai-123456"))
        assertEquals(Provider.OPENROUTER, VisionConfig.detectProvider("sk-or-v1-123456"))
        assertEquals(Provider.GROQ, VisionConfig.detectProvider("gsk_123456"))
        assertEquals(Provider.ANTHROPIC, VisionConfig.detectProvider("sk-ant-api03-123456"))
        assertEquals(Provider.OPENAI, VisionConfig.detectProvider("sk-proj-abc123"))
        assertEquals(Provider.OPENAI, VisionConfig.detectProvider("sk-svcacct-abc123"))
        assertEquals(Provider.DEEPSEEK, VisionConfig.detectProvider("sk-0123456789abcdef0123456789abcdef"))
        assertEquals(Provider.OPENAI, VisionConfig.detectProvider("sk-nonhex_key_value"))
        assertEquals(Provider.GEMINI, VisionConfig.detectProvider("  unknown-key  "))
    }
}
