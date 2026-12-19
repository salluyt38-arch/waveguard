package com.waveguard.app

import android.content.Context

/** Settings for the Power features (floating dot, voice clean, session length, history).
 *  Additive only: existing setup/login preferences are untouched. */
object PowerPrefs {
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences("power", Context.MODE_PRIVATE)

    /** Floating dot service should be running (24/7). */
    fun dotEnabled(context: Context) = prefs(context).getBoolean("dotEnabled", false)
    fun setDotEnabled(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("dotEnabled", value).apply()

    /** Mic state of the dot: ON = listens for commands, OFF = does nothing. */
    fun micOn(context: Context) = prefs(context).getBoolean("micOn", true)
    fun setMicOn(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("micOn", value).apply()

    /** FFmpeg-style voice cleaning (DSP) before commands are recognised. */
    fun voiceClean(context: Context) = prefs(context).getBoolean("voiceClean", true)
    fun setVoiceClean(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("voiceClean", value).apply()

    /** Wake word ("Hey WaveGuard" / "Sallu") required before a command runs on the dot. */
    fun wakeWord(context: Context) = prefs(context).getBoolean("wakeWord", false)
    fun setWakeWord(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("wakeWord", value).apply()

    /** Hindi (hi-IN) speech recognition for commands. */
    fun hindi(context: Context) = prefs(context).getBoolean("hindi", true)
    fun setHindi(context: Context, value: Boolean) =
        prefs(context).edit().putBoolean("hindi", value).apply()

    /** Session auto-end length in minutes. 0 = no limit. Default keeps the old 10 minutes. */
    fun sessionMinutes(context: Context) = prefs(context).getInt("sessionMinutes", 10)
    fun setSessionMinutes(context: Context, value: Int) =
        prefs(context).edit().putInt("sessionMinutes", value).apply()

    fun dotX(context: Context) = prefs(context).getInt("dotX", -1)
    fun dotY(context: Context) = prefs(context).getInt("dotY", -1)
    fun setDotPosition(context: Context, x: Int, y: Int) =
        prefs(context).edit().putInt("dotX", x).putInt("dotY", y).apply()

    // ---- Command history (newest first, capped) ----
    fun addHistory(context: Context, command: String) {
        val clean = command.trim()
        if (clean.isEmpty()) return
        val old = history(context)
        val next = (listOf("${System.currentTimeMillis()}\t$clean") + old).take(50)
        prefs(context).edit().putString("history", next.joinToString("\n")).apply()
    }

    fun history(context: Context): List<String> =
        prefs(context).getString("history", "").orEmpty()
            .split("\n").filter { it.isNotBlank() }

    fun clearHistory(context: Context) =
        prefs(context).edit().remove("history").apply()
}
