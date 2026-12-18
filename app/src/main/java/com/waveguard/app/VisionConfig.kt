package com.waveguard.app

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

class VisionConfig(context: Context) {
    enum class Provider(val id: String, val defaultUrl: String, val defaultModel: String) {
        GEMINI("gemini", "https://generativelanguage.googleapis.com/v1beta", "gemini-3.5-flash"),
        OPENAI("openai", "https://api.openai.com/v1", "gpt-4o-mini"),
    }

    data class Settings(val provider: Provider, val apiKey: String, val baseUrl: String, val model: String)

    private val prefs: SharedPreferences = context.getSharedPreferences("waveguard_vision", Context.MODE_PRIVATE)

    val configured: Boolean get() = prefs.contains("provider") && !prefs.getString("apiKey", "").isNullOrBlank()

    fun save(provider: Provider, apiKey: String, baseUrl: String, model: String) {
        prefs.edit()
            .putString("provider", provider.id)
            .putString("apiKey", apiKey.replace(Regex("\\s+"), ""))
            .putString("baseUrl", baseUrl.trim().ifEmpty { provider.defaultUrl }.trimEnd('/'))
            .putString("model", model.trim().ifEmpty { provider.defaultModel })
            .apply()
    }

    fun load(): Settings? {
        if (!configured) return null
        val p = Provider.entries.firstOrNull { it.id == prefs.getString("provider", null) } ?: Provider.GEMINI
        return Settings(
            provider = p,
            apiKey = prefs.getString("apiKey", "") ?: "",
            baseUrl = prefs.getString("baseUrl", p.defaultUrl) ?: p.defaultUrl,
            model = prefs.getString("model", p.defaultModel) ?: p.defaultModel
        )
    }

    fun clear() {
        prefs.edit().clear().apply()
    }
}
