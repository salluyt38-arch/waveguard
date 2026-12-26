package com.waveguard.app

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

class VisionConfig(context: Context) {
    enum class Provider(val id: String, val label: String, val defaultUrl: String, val defaultModel: String) {
        LOCAL("local", "Free Built-in (No API Key)", "", "on-device"),
        AUTO("auto", "Auto-Detect (Paste API Key)", "", ""),
        GEMINI("gemini", "Google Gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-3.5-flash"),
        GROK("grok", "xAI Grok", "https://api.x.ai/v1", "grok-2-vision-1212"),
        OPENAI("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"),
        DEEPSEEK("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
        OPENROUTER("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", "google/gemma-4-31b-it:free"),
        HUGGINGFACE("huggingface", "Hugging Face (hf_...)", "https://router.huggingface.co/v1", "Qwen/Qwen3-VL-8B-Instruct"),
        GROQ("groq", "Groq", "https://api.groq.com/openai/v1", "meta-llama/llama-4-scout-17b-16e-instruct"),
        ANTHROPIC("anthropic", "Anthropic Claude", "https://api.anthropic.com/v1", "claude-sonnet-4-5"),
        CUSTOM("custom", "Custom OpenAI-Compatible", "", ""),
    }

    data class Settings(val provider: Provider, val apiKey: String, val baseUrl: String, val model: String)

    private val prefs: SharedPreferences = context.getSharedPreferences("waveguard_vision", Context.MODE_PRIVATE)

    val configured: Boolean
        get() = prefs.getString("provider", null) == Provider.LOCAL.id ||
            (prefs.contains("provider") && !prefs.getString("apiKey", "").isNullOrBlank())

    fun save(provider: Provider, apiKey: String, baseUrl: String, model: String) {
        val cleanKey = apiKey.trim().removePrefix("Bearer ").removePrefix("bearer ").replace(Regex("\\s+"), "")
        val effectiveProvider = if (provider == Provider.AUTO && cleanKey.isEmpty()) Provider.LOCAL else provider
        val resolved = if (effectiveProvider == Provider.AUTO) detectProvider(cleanKey) else effectiveProvider
        prefs.edit {
            putString("provider", effectiveProvider.id)
            putString("apiKey", cleanKey)
            putString("baseUrl", baseUrl.trim().ifEmpty { resolved.defaultUrl }.trimEnd('/'))
            putString("model", model.trim().ifEmpty { resolved.defaultModel })
        }
    }

    fun load(): Settings? {
        if (!configured) return null
        val saved = Provider.entries.firstOrNull { it.id == prefs.getString("provider", null) } ?: Provider.AUTO
        val key = prefs.getString("apiKey", "") ?: ""
        val effective = if (saved == Provider.AUTO) detectProvider(key) else saved
        return Settings(
            provider = saved,
            apiKey = key,
            baseUrl = prefs.getString("baseUrl", "").orEmpty().ifBlank { effective.defaultUrl },
            model = prefs.getString("model", "").orEmpty().ifBlank { effective.defaultModel }
        )
    }

    fun clear() {
        prefs.edit { clear() }
    }

    companion object {
        fun detectProvider(apiKey: String): Provider {
            val k = apiKey.trim()
            return when {
                k.startsWith("AIza") -> Provider.GEMINI
                k.startsWith("hf_") -> Provider.HUGGINGFACE
                k.startsWith("xai-") -> Provider.GROK
                k.startsWith("sk-or-") -> Provider.OPENROUTER
                k.startsWith("gsk_") -> Provider.GROQ
                k.startsWith("sk-ant-") -> Provider.ANTHROPIC
                k.startsWith("sk-proj-") || k.startsWith("sk-svcacct-") -> Provider.OPENAI
                k.startsWith("sk-") && k.length >= 20 && k.substring(3).all { it in '0'..'9' || it in 'a'..'f' } -> Provider.DEEPSEEK
                k.startsWith("sk-") -> Provider.OPENAI
                else -> Provider.GEMINI
            }
        }
    }
}
