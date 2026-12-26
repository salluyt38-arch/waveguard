package com.waveguard.app

import android.content.Context
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Lightweight command history stored locally (last 30 voice/text commands). */
object CommandHistory {
    private const val PREFS = "waveguard_history"
    private const val KEY = "items"
    private const val MAX = 30

    fun add(context: Context, command: String, result: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY, "[]")) }.getOrDefault(JSONArray())
        val time = SimpleDateFormat("hh:mm a", Locale.getDefault()).format(Date())
        val entry = JSONObject().put("time", time).put("cmd", command.take(120)).put("res", result.take(120))
        val next = JSONArray().put(entry)
        for (i in 0 until minOf(arr.length(), MAX - 1)) next.put(arr.get(i))
        prefs.edit { putString(KEY, next.toString()) }
    }

    fun list(context: Context): List<String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(prefs.getString(KEY, "[]")) }.getOrDefault(JSONArray())
        val out = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val t = o.optString("time")
            val c = o.optString("cmd")
            val r = o.optString("res")
            out.add(if (r.isNotBlank()) "[$t] $c → $r" else "[$t] $c")
        }
        return out
    }

    fun clear(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { clear() }
    }
}
