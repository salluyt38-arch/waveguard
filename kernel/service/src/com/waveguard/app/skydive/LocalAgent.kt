package com.waveguard.app.skydive

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.app.ActivityManager
import android.provider.MediaStore
import android.telecom.TelecomManager
import com.waveguard.app.PowerPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Zero-API-key local command engine using PackageManager + Android APIs + Accessibility tree. */
internal object LocalAgent {
    private val doneSteps = mutableSetOf<String>()

    fun reset() {
        doneSteps.clear()
    }

    fun listInstalledAppNames(context: Context): String {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            .map { it.loadLabel(pm).toString().trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .take(80)
            .joinToString(", ")
    }

    fun nextActions(context: Context, rawTask: String, screenW: Int, screenH: Int): JSONArray {
        val task = rawTask.trim()
        val lower = task.lowercase()
        val out = JSONArray()

        val parts = lower.split(Regex("\\s+(?:and|then|aur|phir)\\s+"))
        for (part in parts) {
            if (part in doneSteps) continue
            val actions = handleSingle(context, part.trim(), task, screenW, screenH)
            if (actions.length() > 0) {
                doneSteps.add(part)
                for (i in 0 until actions.length()) out.put(actions.get(i))
                return out
            }
        }
        val msg = if (doneSteps.isEmpty()) "Not found: $task" else "Done"
        out.put(JSONObject().put("name", "done").put("text", msg))
        return out
    }

    fun tryInstant(context: Context, rawTask: String, screenW: Int, screenH: Int): JSONArray? {
        val lower = rawTask.trim().lowercase()
        val instantKeywords = listOf(
            "flashlight", "torch", "light on", "light off", "volume", "awaaz", "mute", "unmute",
            "next song", "previous song", "pause", "play music", "screenshot", "lock", "recent",
            "notification", "battery", "time", "samay", "date", "tarikh", "wifi", "wi-fi",
            "bluetooth", "timer", "alarm", "vibrate", "ringtone", "paste", "back", "home",
            "peeche", "ghar", "scroll down", "scroll up", "driving mode", "good night",
            "screen padho", "kya likha hai",
            "call uthao", "call kaato", "answer call", "end call", "band karo",
            "reminder", "yaad dilao", "photo kheecho", "take photo", "soundwave",
            "sms", "history", "session"
        )
        val looksLikeMath = Regex("\\d+\\s*(?:\\+|\\-|\\*|x|into|by|/|plus|minus|times)\\s*\\d+").containsMatchIn(lower)
        if (!looksLikeMath && instantKeywords.none { lower.contains(it) }) return null
        val res = handleSingle(context, lower, rawTask, screenW, screenH)
        return if (res.length() > 0) res else null
    }

    private fun handleSingle(context: Context, lower: String, original: String, w: Int, h: Int): JSONArray {
        val out = JSONArray()
        when {
            lower.contains("driving mode") -> {
                adjustVolume(context, AudioManager.ADJUST_RAISE)
                runCatching {
                    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                out.put(JSONObject().put("name", "done").put("text", "Driving mode on"))
                return out
            }
            lower.contains("good night") -> {
                adjustVolume(context, AudioManager.ADJUST_MUTE)
                runCatching { context.getSystemService(AudioManager::class.java)?.ringerMode = AudioManager.RINGER_MODE_VIBRATE }
                out.put(JSONObject().put("name", "done").put("text", "Good night, volume muted"))
                return out
            }
            lower.contains("screen padho") || lower.contains("read screen") || lower.contains("kya likha hai") -> {
                val text = SkydiveWindows.instance?.dumpVisibleText().orEmpty()
                val msg = if (text.isNotBlank()) text else "Nothing readable on screen"
                out.put(JSONObject().put("name", "done").put("text", msg))
                return out
            }
            lower.contains("notifications padho") || lower.contains("read notification") -> {
                out.put(JSONObject().put("name", "key").put("key", "notifications"))
                out.put(JSONObject().put("name", "wait").put("ms", 700))
                val text = SkydiveWindows.instance?.dumpVisibleText().orEmpty()
                out.put(JSONObject().put("name", "done").put("text", text.ifBlank { "Opened notifications" }))
                return out
            }
            lower.contains("screenshot") -> {
                out.put(JSONObject().put("name", "key").put("key", "screenshot"))
                return out
            }
            lower.contains("lock screen") || lower.contains("phone lock") || lower == "lock" -> {
                out.put(JSONObject().put("name", "key").put("key", "lock"))
                return out
            }
            lower.contains("recent") -> {
                out.put(JSONObject().put("name", "key").put("key", "recents"))
                return out
            }
            lower.contains("notification") -> {
                out.put(JSONObject().put("name", "key").put("key", "notifications"))
                return out
            }
            lower.contains("battery") -> {
                val bm = context.getSystemService(BatteryManager::class.java)
                val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
                val msg = if (pct >= 0) "Battery is $pct percent" else "Battery info unavailable"
                out.put(JSONObject().put("name", "done").put("text", msg))
                return out
            }
            lower.contains("time") || lower.contains("samay") || lower.contains("kitne baje") -> {
                val now = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                out.put(JSONObject().put("name", "done").put("text", "Time is $now"))
                return out
            }
            lower.contains("date") || lower.contains("tarikh") || lower.contains("aaj kya") -> {
                val today = SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date())
                out.put(JSONObject().put("name", "done").put("text", "Today is $today"))
                return out
            }
            lower.contains("wifi") || lower.contains("wi-fi") -> {
                context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                out.put(JSONObject().put("name", "done").put("text", "Opening Wi-Fi settings"))
                return out
            }
            lower.contains("bluetooth") -> {
                context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                out.put(JSONObject().put("name", "done").put("text", "Opening Bluetooth settings"))
                return out
            }
            lower.contains("flashlight") || lower.contains("torch") || lower.contains("light on") || lower.contains("light off") -> {
                val on = !lower.contains("off") && !lower.contains("band")
                if (setTorch(context, on)) {
                    out.put(JSONObject().put("name", "done").put("text", if (on) "Flashlight on" else "Flashlight off"))
                    return out
                }
            }
            lower.contains("volume up") || lower.contains("awaaz badhao") || lower.contains("sound up") -> {
                adjustVolume(context, AudioManager.ADJUST_RAISE)
                out.put(JSONObject().put("name", "done").put("text", "Volume up"))
                return out
            }
            lower.contains("volume down") || lower.contains("awaaz kam") || lower.contains("sound down") -> {
                adjustVolume(context, AudioManager.ADJUST_LOWER)
                out.put(JSONObject().put("name", "done").put("text", "Volume down"))
                return out
            }
            lower.contains("mute") || lower.contains("silent") -> {
                adjustVolume(context, AudioManager.ADJUST_MUTE)
                out.put(JSONObject().put("name", "done").put("text", "Muted"))
                return out
            }
            lower.contains("unmute") -> {
                adjustVolume(context, AudioManager.ADJUST_UNMUTE)
                out.put(JSONObject().put("name", "done").put("text", "Unmuted"))
                return out
            }
            lower.contains("vibrate") -> {
                runCatching { context.getSystemService(AudioManager::class.java)?.ringerMode = AudioManager.RINGER_MODE_VIBRATE }
                out.put(JSONObject().put("name", "done").put("text", "Vibrate mode"))
                return out
            }
            lower.contains("ringtone normal") || lower.contains("ringer normal") -> {
                runCatching { context.getSystemService(AudioManager::class.java)?.ringerMode = AudioManager.RINGER_MODE_NORMAL }
                out.put(JSONObject().put("name", "done").put("text", "Normal ringer mode"))
                return out
            }
            lower.contains("next song") || lower.contains("next track") || lower.contains("agla gaana") || lower.contains("agla gana") -> {
                mediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
                out.put(JSONObject().put("name", "done").put("text", "Next track"))
                return out
            }
            lower.contains("previous song") || lower.contains("pichla gaana") || lower.contains("pichla gana") -> {
                mediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                out.put(JSONObject().put("name", "done").put("text", "Previous track"))
                return out
            }
            lower.contains("pause") || lower.contains("rok") -> {
                mediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
                out.put(JSONObject().put("name", "done").put("text", "Paused"))
                return out
            }
            (lower.contains("gana") || lower.contains("gaana") || lower.contains("song") || lower.contains("music")) &&
                (lower.contains("play") || lower.contains("bajao") || lower.contains("chalao") || lower.contains("chala") || lower.contains("lagao") || lower.contains("sunao")) -> {
                val cleaned = lower.replace(Regex("\\b(?:gana|gaana|song|music|play|bajao|chalao|chala|lagao|sunao|karo|ek|koi|ka|ki|ke|mere|liye)\\b"), " ")
                    .replace(Regex("\\s+"), " ").trim()
                if (cleaned.isEmpty()) {
                    mediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY)
                    out.put(JSONObject().put("name", "done").put("text", "Playing music"))
                } else {
                    val uri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(cleaned))
                    context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    out.put(JSONObject().put("name", "done").put("text", "Playing $cleaned"))
                }
                return out
            }
            (lower.contains("whatsapp") || lower.contains("message") || lower.contains("msg")) &&
                (lower.contains("bhejo") || lower.contains("send") || lower.contains("likho") || lower.contains("karo")) -> {
                val msgMatch = Regex("(?:^|\\s)([a-z0-9]+)\\s+(?:ko|to)\\s+(.+?)\\s+(?:bhejo|send|likho|karo)$").find(lower)
                if (msgMatch != null) {
                    val who = msgMatch.groupValues[1].trim()
                    val text = msgMatch.groupValues[2].trim()
                    val number = lookupContactNumber(context, who)
                    if (number != null) {
                        val digits = number.replace(Regex("[^0-9+]"), "")
                        val uri = Uri.parse("https://wa.me/$digits?text=" + Uri.encode(text))
                        context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        out.put(JSONObject().put("name", "done").put("text", "WhatsApp ready for $who"))
                        return out
                    }
                }
            }
            lower.contains("paste") -> {
                val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip
                val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                if (text.isNotEmpty()) {
                    out.put(JSONObject().put("name", "type").put("text", text))
                    return out
                }
            }
            lower.contains("timer") -> {
                val sec = parseTimerSeconds(lower)
                if (sec > 0) {
                    val intent = Intent(AlarmClock.ACTION_SET_TIMER)
                        .putExtra(AlarmClock.EXTRA_LENGTH, sec)
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                    out.put(JSONObject().put("name", "done").put("text", "Timer set"))
                    return out
                }
            }
            lower.contains("alarm") -> {
                val m = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?").find(lower)
                if (m != null) {
                    var hr = m.groupValues[1].toIntOrNull() ?: 7
                    val min = m.groupValues[2].toIntOrNull() ?: 0
                    val ampm = m.groupValues[3]
                    if (ampm == "pm" && hr < 12) hr += 12
                    if (ampm == "am" && hr == 12) hr = 0
                    val intent = Intent(AlarmClock.ACTION_SET_ALARM)
                        .putExtra(AlarmClock.EXTRA_HOUR, hr.coerceIn(0, 23))
                        .putExtra(AlarmClock.EXTRA_MINUTES, min.coerceIn(0, 59))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                    out.put(JSONObject().put("name", "done").put("text", "Alarm set"))
                    return out
                }
            }
            lower.contains("call") || lower.contains("phone lagao") || lower.contains("call lagao") -> {
                val digits = lower.replace(Regex("[^0-9+]"), "")
                if (digits.length >= 3) {
                    context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:$digits"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    out.put(JSONObject().put("name", "done").put("text", "Opening dialer"))
                    return out
                }
                val who = lower.replace(Regex("\\b(?:call|phone|lagao|lgao|karo|milaao|milao|ko|par|per|pe|please)\\b"), " ")
                    .replace(Regex("\\s+"), " ").trim()
                if (who.isNotEmpty()) {
                    val number = lookupContactNumber(context, who)
                    if (number != null) {
                        context.startActivity(Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(number)))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        out.put(JSONObject().put("name", "done").put("text", "Dialing $who"))
                        return out
                    }
                }
            }
            lower in listOf("back", "go back", "peeche", "piche", "wapas") -> {
                out.put(JSONObject().put("name", "key").put("key", "back"))
                return out
            }
            lower in listOf("home", "go home", "ghar", "home screen") -> {
                out.put(JSONObject().put("name", "key").put("key", "home"))
                return out
            }
            lower.contains("scroll down") || lower.contains("swipe up") || lower == "down" || lower.contains("neeche") -> {
                out.put(JSONObject().put("name", "scroll").put("dy", 450).put("dx", 0).put("x", 500).put("y", 500))
                return out
            }
            lower.contains("scroll up") || lower.contains("swipe down") || lower == "up" || lower.contains("upar") -> {
                out.put(JSONObject().put("name", "scroll").put("dy", -450).put("dx", 0).put("x", 500).put("y", 500))
                return out
            }
            lower.contains("swipe left") -> {
                out.put(JSONObject().put("name", "drag").put("x", 800).put("y", 500).put("x2", 200).put("y2", 500))
                return out
            }
            lower.contains("swipe right") -> {
                out.put(JSONObject().put("name", "drag").put("x", 200).put("y", 500).put("x2", 800).put("y2", 500))
                return out
            }
        }

        // ---- Power additions (2026-12-19): extra voice commands, nothing removed above ----
        when {
            // Answer / end a ringing call by voice (needs ANSWER_PHONE_CALLS permission).
            lower.contains("call uthao") || lower.contains("answer call") ||
                lower.contains("phone uthao") || lower == "uthao" -> {
                val ok = runCatching {
                    context.getSystemService(TelecomManager::class.java)?.acceptRingingCall(); true
                }.getOrDefault(false)
                out.put(JSONObject().put("name", "done")
                    .put("text", if (ok) "Call utha liya" else "Call uthane ki permission nahi mili"))
                return out
            }
            lower.contains("call kaato") || lower.contains("call kato") ||
                lower.contains("end call") || lower.contains("phone kaato") -> {
                val ok = runCatching {
                    context.getSystemService(TelecomManager::class.java)?.endCall() == true
                }.getOrDefault(false)
                out.put(JSONObject().put("name", "done")
                    .put("text", if (ok) "Call kaat diya" else "Call kaatne ki permission nahi mili"))
                return out
            }
            // Close an app by voice: kill its background process, then go home.
            Regex("^(?:close|band karo|band)\\s+(.+)$").find(lower) != null ||
                Regex("^(.+?)\\s+(?:band karo|close karo|band)$").find(lower) != null -> {
                val target = (Regex("^(?:close|band karo|band)\\s+(.+)$").find(lower)
                    ?: Regex("^(.+?)\\s+(?:band karo|close karo|band)$").find(lower))
                    ?.groupValues?.get(1)?.trim().orEmpty()
                val closed = closeApp(context, target)
                out.put(JSONObject().put("name", "key").put("key", "home"))
                out.put(JSONObject().put("name", "done")
                    .put("text", if (closed) "$target band kar diya" else "Home bhej diya"))
                return out
            }
            // Reminder by voice (opens the clock app's alarm, labelled as reminder).
            lower.contains("reminder") || lower.contains("yaad dilao") -> {
                val m = Regex("(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?").find(lower)
                if (m != null) {
                    var hr = m.groupValues[1].toIntOrNull() ?: 9
                    val min = m.groupValues[2].toIntOrNull() ?: 0
                    if (m.groupValues[3] == "pm" && hr < 12) hr += 12
                    if (m.groupValues[3] == "am" && hr == 12) hr = 0
                    val intent = Intent(AlarmClock.ACTION_SET_ALARM)
                        .putExtra(AlarmClock.EXTRA_HOUR, hr.coerceIn(0, 23))
                        .putExtra(AlarmClock.EXTRA_MINUTES, min.coerceIn(0, 59))
                        .putExtra(AlarmClock.EXTRA_MESSAGE, "WaveGuard Reminder")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }
                    out.put(JSONObject().put("name", "done").put("text", "Reminder laga diya"))
                    return out
                }
            }
            // Take a photo by voice: open the camera ready to shoot.
            lower.contains("photo kheecho") || lower.contains("photo khicho") ||
                lower.contains("take photo") || lower.contains("tasveer") -> {
                val ok = runCatching {
                    context.startActivity(
                        Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    ); true
                }.getOrDefault(false)
                out.put(JSONObject().put("name", "done")
                    .put("text", if (ok) "Camera khul gaya, photo kheecho" else "Camera nahi khula"))
                return out
            }
            // Play music on Sallu's SoundWave.
            lower.contains("soundwave") -> {
                val query = lower.replace(Regex("\\b(?:soundwave|par|per|pe|gana|gaana|song|music|chalao|chala|bajao|lagao|kholo|open)\\b"), " ")
                    .replace(Regex("\\s+"), " ").trim()
                val url = if (query.isEmpty()) "https://soundwaveapp.pages.dev/"
                    else "https://soundwaveapp.pages.dev/?q=" + Uri.encode(query)
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                out.put(JSONObject().put("name", "done").put("text", "SoundWave khul gaya"))
                return out
            }
            // SMS by voice (opens the SMS app with the message ready; user taps send).
            (lower.contains("sms") || lower.contains("text message")) &&
                (lower.contains("bhejo") || lower.contains("send") || lower.contains("karo")) -> {
                val msgMatch = Regex("(?:^|\\s)([a-z0-9]+)\\s+(?:ko|to)\\s+(.+?)\\s+(?:bhejo|send|karo)$").find(lower)
                if (msgMatch != null) {
                    val who = msgMatch.groupValues[1].trim()
                    val text = msgMatch.groupValues[2].trim()
                    val number = lookupContactNumber(context, who)
                    if (number != null) {
                        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number)))
                            .putExtra("sms_body", text)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                        out.put(JSONObject().put("name", "done").put("text", "SMS ready hai $who ke liye"))
                        return out
                    }
                }
            }
            // Command history by voice.
            lower.contains("history") || lower.contains("pichhle command") ||
                lower.contains("purane command") -> {
                val items = PowerPrefs.history(context).take(5)
                    .map { it.substringAfter("\t") }
                val msg = if (items.isEmpty()) "History khaali hai"
                    else "Pichhle commands: " + items.joinToString(", ")
                out.put(JSONObject().put("name", "done").put("text", msg))
                return out
            }
            // Session length by voice.
            lower.contains("session") && Regex("(\\d+)\\s*(minute|min)").containsMatchIn(lower) -> {
                val mins = Regex("(\\d+)\\s*(minute|min)").find(lower)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: 10
                PowerPrefs.setSessionMinutes(context, mins.coerceIn(1, 480))
                out.put(JSONObject().put("name", "done")
                    .put("text", "Session time $mins minute kar diya"))
                return out
            }
        }

        evalMath(lower)?.let { ans ->
            out.put(JSONObject().put("name", "done").put("text", "Answer is $ans"))
            return out
        }

        // Maps / YouTube / Google quick search
        val ytMatch = Regex("(?:youtube\\s+(?:par|per|pe|on)?\\s*(.+?)(?:\\s+(?:chalao|play|search|dikhao))?$|play\\s+(.+?)\\s+on\\s+youtube)").find(lower)
        if (ytMatch != null && lower.contains("youtube")) {
            val q = (ytMatch.groupValues[1].ifEmpty { ytMatch.groupValues[2] }).trim()
            if (q.isNotEmpty() && !listOf("open", "kholo", "chalaao", "per jao", "par jao").contains(q)) {
                val uri = Uri.parse("https://www.youtube.com/results?search_query=" + Uri.encode(q))
                context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                out.put(JSONObject().put("name", "done").put("text", "Searching YouTube"))
                return out
            }
        }

        val mapMatch = Regex("^(.+?)\\s+(?:ka rasta|directions|navigation|navigate)").find(lower)
            ?: Regex("^navigate\\s+to\\s+(.+)$").find(lower)
        if (mapMatch != null) {
            val place = mapMatch.groupValues[1].trim()
            val uri = Uri.parse("google.navigation:q=" + Uri.encode(place))
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com/?q=" + Uri.encode(place)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            out.put(JSONObject().put("name", "done").put("text", "Opening maps"))
            return out
        }

        val googleMatch = Regex("^(?:google\\s+(?:par|per|pe)?\\s*|search\\s+)(.+?)(?:\\s+search(?:\\s+karo)?)?$").find(lower)
        if (googleMatch != null && (lower.contains("google") || lower.startsWith("search "))) {
            val q = googleMatch.groupValues[1].trim()
            if (q.isNotEmpty()) {
                val uri = Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))
                context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                out.put(JSONObject().put("name", "done").put("text", "Searching Google"))
                return out
            }
        }

        val urlMatch = Regex("\\b([a-z0-9-]+\\.(?:com|in|org|net|io|ai|co|gov|edu)(?:/[^\\s]*)?)\\b").find(lower)
        if (urlMatch != null) {
            val rawUrl = urlMatch.groupValues[1]
            val fullUrl = if (rawUrl.startsWith("http")) rawUrl else "https://$rawUrl"
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(fullUrl)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            out.put(JSONObject().put("name", "wait").put("ms", 1200))
            return out
        }

        val openMatch = Regex("^(?:open|launch|start|chalaao|kholo)\\s+(.+)$").find(lower)
            ?: Regex("^(.+?)\\s+(?:kholo|open|chalaao|per jao|par jao|pe jao|me jao|mein jao|jao|lagao|dikhao)$").find(lower)
        if (openMatch != null) {
            val target = openMatch.groupValues[1].replace(Regex("\\b(?:the|my|app|please|bhai)\\b"), "").trim()
            if (launchApp(context, target)) {
                out.put(JSONObject().put("name", "wait").put("ms", 900))
                return out
            }
            findNodeCenter(target, w, h)?.let { (x, y) ->
                out.put(JSONObject().put("name", "click").put("x", x).put("y", y))
                return out
            }
        }

        if (lower.contains("photo") || lower.contains("capture") || lower.contains("selfie") || lower.contains("shutter")) {
            findNodeCenter("shutter", w, h)?.let { (x, y) ->
                out.put(JSONObject().put("name", "click").put("x", x).put("y", y))
                return out
            }
        }

        val typeMatch = Regex("^(?:type|write|enter|likho)\\s+(.+)$", RegexOption.IGNORE_CASE).find(original.trim())
        if (typeMatch != null) {
            out.put(JSONObject().put("name", "type").put("text", typeMatch.groupValues[1].trim()))
            return out
        }

        val tapMatch = Regex("^(?:tap|click|press|select|hit|dabaao)\\s+(?:on\\s+)?(.+)$").find(lower)
        val query = tapMatch?.groupValues?.get(1)?.trim() ?: lower
        findNodeCenter(query, w, h)?.let { (x, y) ->
            out.put(JSONObject().put("name", "click").put("x", x).put("y", y))
            return out
        }

        if (launchApp(context, lower) || launchMentionedApp(context, lower)) {
            out.put(JSONObject().put("name", "wait").put("ms", 900))
            return out
        }
        // Broken-word fallback: try matching any meaningful word (len >= 3) against visible buttons on screen
        val words = lower.split(Regex("[^a-z0-9]+")).filter {
            it.length >= 3 && it !in setOf("per", "par", "karo", "kholo", "jao", "the", "and", "for", "bhai", "please")
        }
        for (word in words) {
            findNodeCenter(word, w, h)?.let { (x, y) ->
                out.put(JSONObject().put("name", "click").put("x", x).put("y", y))
                return out
            }
        }
        return out
    }

    private fun lookupContactNumber(context: Context, nameQuery: String): String? {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return null
        val q = nameQuery.lowercase().trim()
        if (q.isEmpty()) return null
        return runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null, null
            )?.use { cursor ->
                var partial: String? = null
                while (cursor.moveToNext()) {
                    val name = cursor.getString(0)?.lowercase()?.trim() ?: continue
                    val num = cursor.getString(1)?.trim() ?: continue
                    if (name == q) return num
                    if (partial == null && (name.contains(q) || q.contains(name))) partial = num
                }
                partial
            }
        }.getOrNull()
    }

    private fun parseTimerSeconds(lower: String): Int {
        val m = Regex("(\\d+)\\s*(hour|hr|ghanta|minute|min|second|sec)").find(lower) ?: return 0
        val n = m.groupValues[1].toIntOrNull() ?: return 0
        return when {
            m.groupValues[2].startsWith("h") || m.groupValues[2].startsWith("g") -> n * 3600
            m.groupValues[2].startsWith("m") -> n * 60
            else -> n
        }
    }

    private fun evalMath(lower: String): String? {
        val m = Regex("(\\d+(?:\\.\\d+)?)\\s*(\\+|\\-|\\*|x|into|times|/|by|plus|minus)\\s*(\\d+(?:\\.\\d+)?)").find(lower)
            ?: return null
        val a = m.groupValues[1].toDoubleOrNull() ?: return null
        val b = m.groupValues[3].toDoubleOrNull() ?: return null
        val res = when (m.groupValues[2]) {
            "+", "plus" -> a + b
            "-", "minus" -> a - b
            "*", "x", "into", "times" -> a * b
            "/", "by" -> if (b != 0.0) a / b else return null
            else -> return null
        }
        return if (res % 1.0 == 0.0) res.toLong().toString() else String.format(Locale.US, "%.2f", res)
    }

    fun launchApp(context: Context, query: String): Boolean {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val q = query.lowercase().replace(Regex("[^a-z0-9]"), "")
        if (q.isEmpty()) return false
        val aliases = mapOf(
            "yt" to "youtube", "wa" to "whatsapp", "fb" to "facebook",
            "ig" to "instagram", "insta" to "instagram", "cam" to "camera",
            "photo" to "camera", "setting" to "settings", "msg" to "messages",
            "call" to "phone", "dialer" to "phone", "playstore" to "playstore"
        )
        val expanded = aliases[q] ?: q
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase().replace(Regex("[^a-z0-9]"), "") == expanded
        } ?: apps.firstOrNull {
            it.loadLabel(pm).toString().lowercase().replace(Regex("[^a-z0-9]"), "").contains(expanded)
        } ?: apps.firstOrNull {
            it.activityInfo.packageName.lowercase().contains(expanded)
        } ?: return false
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return true
    }

    private fun launchMentionedApp(context: Context, sentence: String): Boolean {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val words = sentence.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 3 }.toSet()
        if (words.isEmpty()) return false
        val match = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL).firstOrNull { info ->
            val label = info.loadLabel(pm).toString().lowercase().replace(Regex("[^a-z0-9]"), "")
            label.length >= 3 && words.any { label == it || label.contains(it) }
        } ?: return false
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return true
    }

    /** Close an app by name: kill its background process (Android may still keep it cached). */
    private fun closeApp(context: Context, query: String): Boolean {
        val q = query.lowercase().replace(Regex("[^a-z0-9]"), "")
        if (q.isEmpty()) return false
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val match = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL).firstOrNull {
            it.loadLabel(pm).toString().lowercase().replace(Regex("[^a-z0-9]"), "").contains(q)
        } ?: return false
        val pkg = match.activityInfo.packageName
        if (pkg == context.packageName) return false
        return runCatching {
            context.getSystemService(ActivityManager::class.java)?.killBackgroundProcesses(pkg)
            true
        }.getOrDefault(false)
    }

    private fun setTorch(context: Context, on: Boolean): Boolean = runCatching {
        val cm = context.getSystemService(CameraManager::class.java) ?: return false
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        } ?: return false
        cm.setTorchMode(id, on)
        true
    }.getOrDefault(false)

    private fun adjustVolume(context: Context, direction: Int) {
        context.getSystemService(AudioManager::class.java)
            ?.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
    }

    private fun mediaKey(context: Context, code: Int) {
        val am = context.getSystemService(AudioManager::class.java) ?: return
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun findNodeCenter(query: String, w: Int, h: Int): Pair<Int, Int>? {
        val ax = SkydiveWindows.instance ?: return null
        val root = ax.windows.firstOrNull { it.isFocused }?.root ?: ax.rootInActiveWindow ?: return null
        val q = query.lowercase()
        val rect = Rect()
        var best: Pair<Int, Int>? = null
        var bestScore = Int.MAX_VALUE

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 18) return
            if (node.isVisibleToUser) {
                val resId = node.viewIdResourceName?.substringAfterLast('/')?.replace('_', ' ')?.lowercase().orEmpty()
                val text = listOfNotNull(node.text, node.contentDescription, node.hintText, resId)
                    .joinToString(" ").trim().lowercase()
                if (text.isNotEmpty() && text.contains(q)) {
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty) {
                        val score = (text.length - q.length) + if (node.isClickable) 0 else 50
                        if (score < bestScore) {
                            bestScore = score
                            val cx = (rect.centerX().coerceIn(0, w) * 1000) / w.coerceAtLeast(1)
                            val cy = (rect.centerY().coerceIn(0, h) * 1000) / h.coerceAtLeast(1)
                            best = cx to cy
                        }
                    }
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), depth + 1)
        }
        walk(root, 0)
        return best
    }
}
