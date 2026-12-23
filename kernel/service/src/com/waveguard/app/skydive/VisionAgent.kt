package com.waveguard.app.skydive

import android.graphics.Bitmap
import android.util.Base64
import com.waveguard.app.VisionConfig
import com.waveguard.app.VisionConfig.Provider
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

internal class VisionAgent(private val settings: VisionConfig.Settings) {
    private var previousThumb: IntArray? = null
    private val history = mutableListOf<String>()
    private var resolvedModel: String? = null
    @Volatile private var activeConn: HttpURLConnection? = null

    fun cancelActiveRequest() {
        runCatching { activeConn?.disconnect() }
        activeConn = null
    }

    fun recordAction(summary: String) {
        history.add(summary)
        if (history.size > 24) history.removeAt(0)
    }

    fun clearHistory() {
        history.clear()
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

    fun nextActions(task: String, bitmap: Bitmap, changed: Boolean, uiTree: String = "", apps: String = ""): JSONArray {
        val maxW = 540
        val scaled = if (bitmap.width > maxW) {
            val sh = (bitmap.height * maxW / bitmap.width.coerceAtLeast(1)).coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, maxW, sh, true)
        } else bitmap
        val jpeg = ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, 60, out)
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        }
        if (scaled !== bitmap) scaled.recycle()
        val systemPrompt = listOf(
            "You are a relentless, autonomous Android & Web agent. Complete the user's goal end-to-end from scratch across as many screens as needed.",
            "Example flow: to send a WhatsApp message, first launch WhatsApp, then click Search or the contact, then click the message box, type the message, and click Send.",
            "Return ONLY valid minified JSON with an actions array of objects: {\"actions\":[{\"name\":\"click\",\"x\":500,\"y\":300}]}",
            "Coordinates are integers 0..1000 relative to image width and height. Prefer click_text for labeled buttons (like Send, Search, Allow) or [input] / [click] coords from Visible UI Elements.",
            "Action objects: {\"name\":\"open_url\",\"url\":\"https://...\"}, {\"name\":\"launch\",\"app\":\"...\"}, {\"name\":\"call\",\"target\":\"Papa or +91...\"}, {\"name\":\"cursor\",\"x\":500,\"y\":300}, {\"name\":\"ink\",\"x\":400,\"y\":250,\"x2\":600,\"y2\":350}, {\"name\":\"click\",\"x\":500,\"y\":300}, {\"name\":\"click_text\",\"text\":\"Send\"}, {\"name\":\"rightClick\",\"x\":500,\"y\":300}, {\"name\":\"doubleClick\",\"x\":500,\"y\":300}, {\"name\":\"drag\",\"x\":500,\"y\":700,\"x2\":500,\"y2\":300}, {\"name\":\"scroll\",\"dy\":400,\"dx\":0,\"x\":500,\"y\":500}, {\"name\":\"type\",\"text\":\"hi\"}, {\"name\":\"key\",\"key\":\"back\"}, {\"name\":\"wait\",\"ms\":800}, {\"name\":\"done\",\"text\":\"ok\"}.",
            "Emit only 1-2 immediate actions per step when a screen/app/keyboard transition is needed so you can see the updated screen next.",
            "If Changed is false after a click, try scrolling or an alternate element—never give up early.",
            "ONLY for financial/money actions (Pay, UPI, Bank Transfer, Checkout, Place Order, Buy Now), add \"confirm\":\"<short description>\" on that action object. Do NOT add confirm for normal messages, searches, or apps.",
            "Navigation: 'bahar niklo'/'peeche' -> key back (or home); 'idhar'/'udhar'/'upar'/'neeche' -> drag or scroll; 'wahan jaao' -> click_text or click; 'ye kholo'/'wo kholo'/'open this' -> click main/center item on screen.",
            "Allowed keys: back, home, recents, notifications, spotlight, enter. Emit done ONLY after the final action (e.g. Send/Submit/Play) is visibly completed."
        ).joinToString("\n")
        val userText = buildString {
            append("Task: ").append(task)
            append("\nSize: ").append(bitmap.width).append('x').append(bitmap.height)
            append("\nChanged: ").append(changed)
            if (apps.isNotBlank()) append("\nInstalled Apps: ").append(apps)
            if (uiTree.isNotBlank()) append("\nVisible UI Elements (0..1000 coords):\n").append(uiTree)
            if (history.isNotEmpty()) append("\nHistory:\n").append(history.joinToString("\n"))
        }
        val active = if (settings.provider == Provider.AUTO) VisionConfig.detectProvider(settings.apiKey) else settings.provider
        if (active == Provider.DEEPSEEK && uiTree.isBlank()) {
            return JSONArray().put(JSONObject().put("name", "done")
                .put("text", "Is screen par UI text nahi hai; visual control ke liye Gemini, OpenRouter ya Groq use karein."))
        }
        val raw = when (active) {
            Provider.GEMINI -> callGemini(systemPrompt, userText, jpeg)
            Provider.ANTHROPIC -> callAnthropic(systemPrompt, userText, jpeg)
            Provider.DEEPSEEK -> callDeepSeekText(systemPrompt, userText)
            else -> callOpenAiWithFallback(active, systemPrompt, userText, jpeg)
        }
        val cleaned = raw
            .replace(Regex("(?s)<think>.*?</think>"), "")
            .trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
        val objStart = cleaned.indexOf('{')
        val arrStart = cleaned.indexOf('[')
        if (arrStart >= 0 && (objStart < 0 || arrStart < objStart)) {
            val arrEnd = cleaned.lastIndexOf(']')
            if (arrEnd > arrStart) {
                runCatching { return JSONArray(cleaned.substring(arrStart, arrEnd + 1)) }
            }
        }
        val slice = if (objStart >= 0 && cleaned.lastIndexOf('}') > objStart) {
            cleaned.substring(objStart, cleaned.lastIndexOf('}') + 1)
        } else cleaned
        return runCatching {
            val obj = JSONObject(slice)
            obj.optJSONArray("actions") ?: if (obj.has("name")) JSONArray().put(obj) else null
        }.getOrNull() ?: JSONArray()
    }

    fun nextBackgroundActions(task: String, dom: String): JSONArray {
        val sys = "You control a background web page via DOM indices. Return ONLY JSON {\"actions\":[...]} using: " +
            "{\"name\":\"open_url\",\"url\":\"https://...\"}, {\"name\":\"js_type\",\"idx\":0,\"text\":\"...\"}, " +
            "{\"name\":\"js_click\",\"idx\":1}, {\"name\":\"wait\",\"ms\":1000}, {\"name\":\"done\",\"text\":\"summary\"}."
        val usr = "Task: $task\nDOM:\n$dom"
        val active = if (settings.provider == Provider.AUTO) VisionConfig.detectProvider(settings.apiKey) else settings.provider
        val raw = if (active == Provider.DEEPSEEK) callDeepSeekText(sys, usr) else callDeepSeekCompatible(active, sys, usr)
        val s = raw.indexOf('{')
        val e = raw.lastIndexOf('}')
        val slice = if (s >= 0 && e > s) raw.substring(s, e + 1) else raw
        return runCatching { JSONObject(slice).optJSONArray("actions") }.getOrNull() ?: JSONArray()
    }

    private fun callDeepSeekCompatible(active: Provider, sys: String, usr: String): String {
        val base = settings.baseUrl.ifBlank { active.defaultUrl }.trimEnd('/')
        val model = resolvedModel ?: settings.model.ifBlank { active.defaultModel }
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", sys))
            .put(JSONObject().put("role", "user").put("content", usr))
        val body = JSONObject().put("model", model).put("temperature", 0.1).put("messages", messages)
        val headers = if (settings.apiKey.isNotBlank()) mapOf("Authorization" to "Bearer ${settings.apiKey}") else emptyMap()
        return postJson("$base/chat/completions", body, headers)
            .getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
    }

    private fun callGemini(system: String, userText: String, jpegBase64: String): String {
        val rawBase = settings.baseUrl.trimEnd('/')
        val base = when {
            !rawBase.contains("generativelanguage.googleapis.com") -> Provider.GEMINI.defaultUrl
            rawBase == "https://generativelanguage.googleapis.com" -> "$rawBase/v1beta"
            else -> rawBase
        }
        val model = (resolvedModel ?: settings.model.ifBlank { Provider.GEMINI.defaultModel }.trim().removePrefix("models/"))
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
            val fallback = discoverGeminiModel(base, model) ?: throw e
            resolvedModel = fallback
            postJson("$base/models/$fallback:generateContent?key=${settings.apiKey}", body, emptyMap())
        }
        return res.getJSONArray("candidates").getJSONObject(0).getJSONObject("content")
            .getJSONArray("parts").getJSONObject(0).getString("text")
    }

    private fun discoverGeminiModel(base: String, exclude: String): String? {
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
                if (name != exclude && methods.contains("generateContent") && name.contains("gemini") &&
                    !name.contains("tts") && !name.contains("image") && !name.contains("audio") && !name.contains("exp")) {
                    candidates.add(name)
                }
            }
            candidates.sortedDescending().firstOrNull { it.contains("flash") && !it.contains("lite") && !it.contains("8b") }
                ?: candidates.sortedDescending().firstOrNull { it.contains("flash") }
                ?: candidates.sortedDescending().firstOrNull()
        } catch (_: Exception) {
            null
        } finally {
            if (activeConn === conn) activeConn = null
            conn.disconnect()
        }
    }

    private fun callAnthropic(system: String, userText: String, jpegBase64: String): String {
        val base = settings.baseUrl.ifBlank { Provider.ANTHROPIC.defaultUrl }.trimEnd('/')
        val model = settings.model.ifBlank { Provider.ANTHROPIC.defaultModel }
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", 1024)
            .put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "image").put("source", JSONObject()
                    .put("type", "base64").put("media_type", "image/jpeg").put("data", jpegBase64)))
                .put(JSONObject().put("type", "text").put("text", userText)))))
        val headers = mapOf("x-api-key" to settings.apiKey, "anthropic-version" to "2023-06-01")
        val res = postJson("$base/messages", body, headers)
        return res.getJSONArray("content").getJSONObject(0).getString("text")
    }

    private fun callDeepSeekText(system: String, userText: String): String {
        val base = settings.baseUrl.takeIf { it.contains("deepseek") }?.trimEnd('/') ?: Provider.DEEPSEEK.defaultUrl
        val model = settings.model.takeIf { it.contains("deepseek") } ?: Provider.DEEPSEEK.defaultModel
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", userText))
        val body = JSONObject().put("model", model).put("temperature", 0.1).put("messages", messages)
        val res = postJson("$base/chat/completions", body, mapOf("Authorization" to "Bearer ${settings.apiKey}"))
        return res.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
    }

    private fun callOpenAiWithFallback(active: Provider, system: String, userText: String, jpegBase64: String): String {
        val base = settings.baseUrl.ifBlank { active.defaultUrl }.trimEnd('/')
        val model = resolvedModel ?: settings.model.ifBlank { active.defaultModel }
        if (active == Provider.HUGGINGFACE) {
            val candidates = listOf(
                model,
                "Qwen/Qwen3-VL-8B-Instruct",
                "google/gemma-4-31B-it",
                "google/gemma-4-26B-A4B-it",
                "google/gemma-3-4b-it",
                "Qwen/Qwen3.5-9B"
            ).distinct()
            var lastError: Exception? = null
            for (m in candidates) {
                try {
                    val out = callOpenAi(base, m, system, userText, jpegBase64)
                    resolvedModel = m
                    return out
                } catch (e: Exception) {
                    lastError = e
                    val msg = e.message.orEmpty()
                    if (!msg.contains("HTTP 400") && !msg.contains("HTTP 404") &&
                        !msg.contains("HTTP 429") && !msg.contains("HTTP 502") && !msg.contains("HTTP 503")) {
                        throw e
                    }
                }
            }
            throw lastError ?: error("Hugging Face vision models unavailable")
        }
        if (active == Provider.OPENROUTER) {
            val candidates = listOf(
                model,
                "google/gemma-4-31b-it:free",
                "google/gemma-4-26b-a4b-it:free",
                "nvidia/nemotron-3.5-super-vl:free",
                "nvidia/nemotron-3-nano-omni-30b-a3b-reasoning:free"
            ).distinct()
            var lastError: Exception? = null
            for (m in candidates) {
                if (m == "openrouter/free") continue
                try {
                    val out = callOpenAi(base, m, system, userText, jpegBase64)
                    resolvedModel = m
                    return out
                } catch (e: Exception) {
                    lastError = e
                    val msg = e.message.orEmpty()
                    if (!msg.contains("HTTP 400") && !msg.contains("HTTP 404") &&
                        !msg.contains("HTTP 429") && !msg.contains("HTTP 502") && !msg.contains("HTTP 503")) {
                        throw e
                    }
                }
            }
            throw lastError ?: error("OpenRouter free vision models unavailable")
        }
        return try {
            callOpenAi(base, model, system, userText, jpegBase64)
        } catch (e: Exception) {
            if (settings.provider == Provider.AUTO && active == Provider.OPENAI && e.message?.contains("HTTP 401") == true) {
                callDeepSeekText(system, userText)
            } else throw e
        }
    }

    private fun callOpenAi(base: String, model: String, system: String, userText: String, jpegBase64: String): String {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", JSONArray()
                .put(JSONObject().put("type", "text").put("text", userText))
                .put(JSONObject().put("type", "image_url").put("image_url",
                    JSONObject().put("url", "data:image/jpeg;base64,$jpegBase64")))))
        val body = JSONObject().put("model", model).put("temperature", 0.1).put("messages", messages)
        val headers = if (settings.apiKey.isNotBlank()) mapOf("Authorization" to "Bearer ${settings.apiKey}") else emptyMap()
        val res = postJson("$base/chat/completions", body, headers)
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
        activeConn = conn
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
            if (activeConn === conn) activeConn = null
            conn.disconnect()
        }
    }
}
