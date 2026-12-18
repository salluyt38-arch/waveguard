package com.waveguard.app.skydive

import android.graphics.Bitmap
import android.util.Base64
import com.waveguard.app.VisionConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

internal class VisionAgent(private val settings: VisionConfig.Settings) {
    private var previousThumb: IntArray? = null
    private val history = mutableListOf<String>()

    fun recordAction(summary: String) {
        history.add(summary)
        if (history.size > 12) history.removeAt(0)
    }

    fun screenChanged(bitmap: Bitmap): Boolean {
        val w = 96
        val h = (bitmap.height * w / bitmap.width.coerceAtLeast(1)).coerceIn(12, 192)
        val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true)
        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        if (scaled !== bitmap) scaled.recycle()
        val thumb = IntArray(pixels.size) { i ->
            val p = pixels[i]
            ((p shr 19 and 31) shl 10) or ((p shr 11 and 31) shl 5) or (p shr 3 and 31)
        }
        val prev = previousThumb
        previousThumb = thumb
        if (prev == null || prev.size != thumb.size) return true
        var diff = 0
        for (i in thumb.indices) if (thumb[i] != prev[i]) diff++
        return diff * 100 >= thumb.size
    }

    fun nextActions(task: String, bitmap: Bitmap, changed: Boolean): JSONArray {
        val jpeg = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 80, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
        val systemPrompt = listOf(
            "You are an Android UI automation agent. Return ONLY minified JSON: {\"actions\":[...]}.",
            "Coordinates are integers 0..1000 relative to image width and height.",
            "Actions: click{x,y}, rightClick{x,y}, doubleClick{x,y}, drag{x,y,x2,y2}, scroll{dy,dx,x,y}, type{text}, key{key}(back|spotlight|enter|home), wait{ms}, done{text}.",
            "Perform one UI step per turn. Emit done only when finished or blocked."
        ).joinToString("\n")
        val userText = buildString {
            append("Task: ").append(task)
            append("\nSize: ").append(bitmap.width).append('x').append(bitmap.height)
            append("\nChanged: ").append(changed)
            if (history.isNotEmpty()) append("\nHistory:\n").append(history.joinToString("\n"))
        }
        val raw = when (settings.provider) {
            VisionConfig.Provider.GEMINI -> callGemini(systemPrompt, userText, jpeg)
            VisionConfig.Provider.OPENAI -> callOpenAi(systemPrompt, userText, jpeg)
        }
        val trimmed = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val s = trimmed.indexOf('{')
        val e = trimmed.lastIndexOf('}')
        val slice = if (s >= 0 && e > s) trimmed.substring(s, e + 1) else trimmed
        return JSONObject(slice).optJSONArray("actions") ?: JSONArray()
    }

    private var resolvedModel: String? = null

    private fun callGemini(system: String, userText: String, jpegBase64: String): String {
        val rawBase = settings.baseUrl.trimEnd('/')
        val base = when {
            !rawBase.contains("generativelanguage.googleapis.com") -> VisionConfig.Provider.GEMINI.defaultUrl
            rawBase == "https://generativelanguage.googleapis.com" -> "$rawBase/v1beta"
            else -> rawBase
        }
        val model = (resolvedModel ?: settings.model.trim().removePrefix("models/"))
        val body = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", JSONArray()
                .put(JSONObject().put("text", userText))
                .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", jpegBase64))))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("temperature", 0.1))
        val res = try {
            postJson("$base/models/$model:generateContent?key=${settings.apiKey}", body, emptyMap())
        } catch (e: Exception) {
            if (e.message?.contains("HTTP 404") != true) throw e
            val fallback = discoverGeminiModel(base) ?: throw e
            resolvedModel = fallback
            postJson("$base/models/$fallback:generateContent?key=${settings.apiKey}", body, emptyMap())
        }
        return res.getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
            .getJSONArray("parts").getJSONObject(0).getString("text")
    }

    private fun discoverGeminiModel(base: String): String? {
        val conn = (URL("$base/models?key=${settings.apiKey}").openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 15_000
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val models = JSONObject(text).optJSONArray("models") ?: return null
            val candidates = mutableListOf<String>()
            for (i in 0 until models.length()) {
                val m = models.getJSONObject(i)
                val methods = m.optJSONArray("supportedGenerationMethods")?.toString().orEmpty()
                val name = m.optString("name").removePrefix("models/")
                if (methods.contains("generateContent") && name.contains("gemini") &&
                    !name.contains("tts") && !name.contains("image") && !name.contains("audio") && !name.contains("exp")) {
                    candidates.add(name)
                }
            }
            listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-1.5-flash").firstOrNull { it in candidates }
                ?: candidates.firstOrNull { it.contains("flash") && !it.contains("lite") && !it.contains("8b") }
                ?: candidates.firstOrNull { it.contains("flash") }
                ?: candidates.firstOrNull()
        } catch (_: Exception) {
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun callOpenAi(system: String, userText: String, jpegBase64: String): String {
        val url = "${settings.baseUrl}/chat/completions"
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "text").put("text", userText))
                .put(JSONObject().put("type", "image_url").put("image_url",
                    JSONObject().put("url", "data:image/jpeg;base64,$jpegBase64")))))
        val body = JSONObject().put("model", settings.model).put("temperature", 0.1).put("messages", messages)
        val headers = if (settings.apiKey.isNotBlank()) mapOf("Authorization" to "Bearer ${settings.apiKey}") else emptyMap()
        val res = postJson(url, body, headers)
        return res.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
    }

    private fun postJson(endpoint: String, body: JSONObject, headers: Map<String, String>): JSONObject {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15_000
            readTimeout = 30_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("User-Agent", "WaveGuard-Android/1")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val bytes = body.toString().toByteArray(Charsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                android.util.Log.w("WaveGuard", "Vision HTTP $code (${settings.provider.id}/${settings.model}): $text")
                val msg = runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }.getOrNull()
                    ?.takeIf { it.isNotBlank() }?.take(120)
                error(if (msg != null) "Vision HTTP $code: $msg" else "Vision HTTP $code (${settings.model})")
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}
