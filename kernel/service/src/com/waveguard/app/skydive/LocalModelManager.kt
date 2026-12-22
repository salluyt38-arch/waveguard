package com.waveguard.app.skydive

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Manages the optional ~398 MB quantized offline GGUF model download for LOCAL mode. */
internal object LocalModelManager {
    const val MODEL_NAME = "Qwen2.5-0.5B-Instruct (Q4_K_M, ~398 MB)"
    private const val MODEL_FILE = "qwen2.5-0.5b-instruct-q4_k_m.gguf"
    private const val MODEL_URL =
        "https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf"

    fun modelFile(context: Context): File = File(File(context.filesDir, "models"), MODEL_FILE)

    fun isDownloaded(context: Context): Boolean {
        val f = modelFile(context)
        return f.exists() && f.length() > 100_000_000L
    }

    fun downloadedSizeMb(context: Context): Long = modelFile(context).length() / (1024L * 1024L)

    fun deleteModel(context: Context) {
        modelFile(context).delete()
        File(context.filesDir, "models/$MODEL_FILE.part").delete()
    }

    suspend fun downloadModel(context: Context, onProgress: (Int, Long, Long) -> Unit): Result<File> =
        withContext(Dispatchers.IO) {
            runCatching {
                val target = modelFile(context)
                target.parentFile?.mkdirs()
                val part = File(target.parentFile, "$MODEL_FILE.part")
                val existing = if (part.exists()) part.length() else 0L
                val conn = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299 && code != 206) error("HTTP $code")
                    val append = code == 206 && existing > 0L
                    val total = if (append) existing + conn.contentLengthLong.coerceAtLeast(0L)
                    else conn.contentLengthLong.coerceAtLeast(1L)
                    var done = if (append) existing else 0L
                    conn.inputStream.use { input ->
                        FileOutputStream(part, append).use { out ->
                            val buf = ByteArray(64 * 1024)
                            var lastPct = -1
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                                done += n
                                val pct = ((done * 100) / total.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct, done, total)
                                }
                            }
                        }
                    }
                    if (!part.renameTo(target)) {
                        part.copyTo(target, overwrite = true)
                        part.delete()
                    }
                    target
                } finally {
                    conn.disconnect()
                }
            }
        }

    /** Calls a local OpenAI-compatible runtime on 127.0.0.1:8080 if running alongside the downloaded model. */
    fun tryLocalRuntime(system: String, userText: String): String? = runCatching {
        val conn = (URL("http://127.0.0.1:8080/v1/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 600
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            val body = JSONObject()
                .put("model", MODEL_FILE)
                .put("temperature", 0.1)
                .put("messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", userText)))
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            val res = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            res.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        } finally {
            conn.disconnect()
        }
    }.getOrNull()
}
