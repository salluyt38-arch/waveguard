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
            .joinToString(", ")
    }

    private fun normalizeHindi(text: String): String {
        val map = mapOf(
            "खोलो" to "open", "खोल" to "open", "चलाओ" to "chalao", "चला" to "chalao",
            "जाओ" to "jao", "पर" to "per", "पे" to "pe", "को" to "ko", "भेजो" to "bhejo",
            "कॉल" to "call", "फोन" to "phone", "लगाओ" to "lagao", "मिलाओ" to "milao",
            "कैमरा" to "camera", "व्हाट्सएप" to "whatsapp", "यूट्यूब" to "youtube",
            "इंस्टाग्राम" to "instagram", "टेलीग्राम" to "telegram", "स्नैपचैट" to "snapchat",
            "पेटीएम" to "paytm", "गूगल पे" to "gpay", "फोनपे" to "phonepe", "अमेज़न" to "amazon",
            "फ्लिपकार्ट" to "flipkart", "स्पॉटिफाई" to "spotify", "जीमेल" to "gmail", "मैप्स" to "maps",
            "सेटिंग्स" to "settings", "सेटिंग" to "settings", "क्रोम" to "chrome",
            "गैलरी" to "gallery", "फोटो" to "photo", "खींचो" to "khicho",
            "नीचे" to "neeche", "ऊपर" to "upar", "स्क्रॉल" to "scroll",
            "पीछे" to "peeche", "वापस" to "wapas", "होम" to "home", "बैक" to "back",
            "बाहर" to "bahar", "निकलो" to "niklo", "निकल" to "niklo", "इधर" to "idhar",
            "उधर" to "udhar", "वहाँ" to "wahan", "वहां" to "wahan", "यहाँ" to "yahan", "यहां" to "yahan",
            "बाएँ" to "left", "बाएं" to "left", "दाएँ" to "right", "दाएं" to "right",
            "आगे" to "aage", "हटो" to "hato", "छोड़ो" to "chhodo",
            "गाना" to "gana", "बजाओ" to "bajao", "सुनाओ" to "sunao", "रोको" to "rok",
            "बंद" to "off", "चालू" to "on", "ऑन" to "on", "ऑफ" to "off",
            "टॉर्च" to "torch", "फ्लैशलाइट" to "flashlight", "स्क्रीनशॉट" to "screenshot",
            "स्क्रीन" to "screen", "पढ़ो" to "padho", "क्या" to "kya", "लिखा" to "likha",
            "बैटरी" to "battery", "टाइम" to "time", "समय" to "samay", "तारीख" to "tarikh",
            "टाइम" to "time", "समय" to "samay", "तारीख" to "tarikh", "नंबर" to "number", "डायल" to "dial",
            "वाईफाई" to "wifi", "ब्लूटूथ" to "bluetooth", "वॉल्यूम" to "volume",
            "आवाज़" to "awaaz", "बढ़ाओ" to "up", "कम" to "down", "म्यूट" to "mute",
            "पापा" to "papa", "मम्मी" to "mummy", "हाय" to "hi", "हेलो" to "hello",
            "लिखो" to "likho", "दबाओ" to "dabaao", "टाइमर" to "timer", "अलार्म" to "alarm",
            "और" to "aur", "फिर" to "phir", "लॉक" to "lock", "नोटिफिकेशन" to "notification",
            "करो" to "karo", "से" to "se", "का" to "ka", "की" to "ki", "के" to "ke", "में" to "me"
        )
        var out = text
        for ((hi, en) in map) out = out.replace(hi, en)
        return out
    }

    fun nextActions(context: Context, rawTask: String, screenW: Int, screenH: Int): JSONArray {
        val task = normalizeHindi(rawTask.trim())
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
        val normalized = normalizeHindi(rawTask.trim())
        val lower = normalized.lowercase()
        // Never hijack multi-step / compound requests; let Vision AI execute them end-to-end.
        if (lower.contains(" aur ") || lower.contains(" and ") || lower.contains(" then ") ||
            lower.contains(" phir ") || lower.split(Regex("\\s+")).size > 5) return null
        val instantExact = setOf(
            "back", "go back", "peeche", "piche", "wapas", "peeche jao", "wapas jao",
            "bahar", "bahar niklo", "isse bahar niklo", "is se bahar niklo", "exit", "hato",
            "home", "go home", "ghar", "home screen", "sabse bahar niklo", "main screen",
            "scroll down", "scroll up", "neeche", "neeche jao", "neeche karo", "neeche scroll",
            "upar", "upar jao", "upar karo", "upar scroll", "aage badho",
            "swipe left", "swipe right", "idhar", "idhar karo", "idhar jao", "left jao",
            "udhar", "udhar karo", "udhar jao", "right jao",
            "pause", "rok", "mute", "unmute",
            "vibrate", "screenshot", "lock", "lock screen", "phone lock", "recent apps", "recents",
            "flashlight on", "flashlight off", "torch on", "torch off",
            "volume up", "volume down", "awaaz badhao", "awaaz kam",
            "battery", "battery kitni hai", "time", "time kya hua", "samay", "date", "aaj kya date hai"
        )
        val looksLikeMath = Regex("^\\s*\\d+(?:\\.\\d+)?\\s*(?:\\+|\\-|\\*|x|into|by|/|plus|minus|times)\\s*\\d+(?:\\.\\d+)?\\s*$").matches(lower)
        if (!looksLikeMath && lower !in instantExact) return null
        val res = handleSingle(context, lower, normalized, screenW, screenH)
        if (res.length() == 0) return null
        val last = res.optJSONObject(res.length() - 1)?.optString("name")
        if (last in setOf("key", "scroll", "drag")) {
            res.put(JSONObject().put("name", "done").put("text", "Done"))
        }
        return res
    }

    private fun handleSingle(context: Context, lower: String, original: String, w: Int, h: Int): JSONArray {
        val out = JSONArray()
        when {
            lower.contains("driving mode") -> {
                adjustVolume(context, AudioManager.ADJUST_RAISE)
                startActivitySafe(context, Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com")))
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
                out.put(JSONObject().put("name", "read_screen"))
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
                startActivitySafe(context, Intent(Settings.ACTION_WIFI_SETTINGS))
                out.put(JSONObject().put("name", "done").put("text", "Opening Wi-Fi settings"))
                return out
            }
            lower.contains("bluetooth") -> {
                startActivitySafe(context, Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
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
                    startActivitySafe(context, Intent(Intent.ACTION_VIEW, uri))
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
                        val rawDigits = number.replace(Regex("[^0-9+]"), "")
                        val waDigits = when {
                            rawDigits.startsWith("+") -> rawDigits.drop(1)
                            rawDigits.startsWith("0") && rawDigits.length == 11 -> "91" + rawDigits.drop(1)
                            rawDigits.length == 10 -> "91$rawDigits"
                            else -> rawDigits
                        }
                        val uri = Uri.parse("https://wa.me/$waDigits?text=" + Uri.encode(text))
                        startActivitySafe(context, Intent(Intent.ACTION_VIEW, uri))
                        out.put(JSONObject().put("name", "wait").put("ms", 1400))
                        out.put(JSONObject().put("name", "click_text").put("text", "send"))
                        out.put(JSONObject().put("name", "done").put("text", "Sent to $who"))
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
                    startActivitySafe(context, intent)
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
                    startActivitySafe(context, intent)
                    out.put(JSONObject().put("name", "done").put("text", "Alarm set"))
                    return out
                }
            }
            lower.contains("call") || lower.contains("phone lagao") || lower.contains("call lagao") -> {
                val callAction = if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED)
                    Intent.ACTION_CALL else Intent.ACTION_DIAL
                val digits = lower.replace(Regex("[^0-9+]"), "")
                if (digits.length >= 3) {
                    startActivitySafe(context, Intent(callAction, Uri.parse("tel:$digits")))
                    out.put(JSONObject().put("name", "done").put("text", if (callAction == Intent.ACTION_CALL) "Calling" else "Opening dialer"))
                    return out
                }
                val who = lower.replace(Regex("\\b(?:call|phone|dial|number|lagao|lgao|karo|milaao|milao|baat|karao|ko|ka|ki|ke|se|me|par|per|pe|please)\\b"), " ")
                    .replace(Regex("\\s+"), " ").trim()
                if (who.isNotEmpty()) {
                    val number = lookupContactNumber(context, who)
                    if (number != null) {
                        val cleanNum = number.replace(Regex("[^0-9+*#]"), "")
                        startActivitySafe(context, Intent(callAction, Uri.parse("tel:$cleanNum")))
                        out.put(JSONObject().put("name", "done").put("text", if (callAction == Intent.ACTION_CALL) "Calling $who" else "Dialing $who"))
                        return out
                    }
                }
            }
            lower in listOf("back", "go back", "peeche", "piche", "wapas", "peeche jao", "wapas jao",
                "bahar", "bahar niklo", "isse bahar niklo", "is se bahar niklo", "exit", "hato") -> {
                out.put(JSONObject().put("name", "key").put("key", "back"))
                return out
            }
            lower in listOf("home", "go home", "ghar", "home screen", "sabse bahar niklo", "main screen") -> {
                out.put(JSONObject().put("name", "key").put("key", "home"))
                return out
            }
            lower.contains("scroll down") || lower.contains("swipe up") || lower == "down" ||
                lower.contains("neeche") || lower.contains("aage badho") -> {
                out.put(JSONObject().put("name", "scroll").put("dy", 550).put("dx", 0).put("x", 500).put("y", 500))
                return out
            }
            lower.contains("scroll up") || lower.contains("swipe down") || lower == "up" ||
                lower.contains("upar") -> {
                out.put(JSONObject().put("name", "scroll").put("dy", -550).put("dx", 0).put("x", 500).put("y", 500))
                return out
            }
            lower.contains("swipe left") || lower.contains("idhar") || lower == "left" || lower == "left jao" -> {
                out.put(JSONObject().put("name", "drag").put("x", 820).put("y", 500).put("x2", 180).put("y2", 500))
                return out
            }
            lower.contains("swipe right") || lower.contains("udhar") || lower == "right" || lower == "right jao" -> {
                out.put(JSONObject().put("name", "drag").put("x", 180).put("y", 500).put("x2", 820).put("y2", 500))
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
                startActivitySafe(context, Intent(Intent.ACTION_VIEW, uri))
                out.put(JSONObject().put("name", "done").put("text", "Searching YouTube"))
                return out
            }
        }

        val mapMatch = Regex("^(.+?)\\s+(?:ka rasta|directions|navigation|navigate)").find(lower)
            ?: Regex("^navigate\\s+to\\s+(.+)$").find(lower)
        if (mapMatch != null) {
            val place = mapMatch.groupValues[1].trim()
            val uri = Uri.parse("google.navigation:q=" + Uri.encode(place))
            if (!startActivitySafe(context, Intent(Intent.ACTION_VIEW, uri))) {
                startActivitySafe(context, Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com/?q=" + Uri.encode(place))))
            }
            out.put(JSONObject().put("name", "done").put("text", "Opening maps"))
            return out
        }

        val googleMatch = Regex("^(?:google\\s+(?:par|per|pe)?\\s*|search\\s+)(.+?)(?:\\s+search(?:\\s+karo)?)?$").find(lower)
        if (googleMatch != null && (lower.contains("google") || lower.startsWith("search "))) {
            val q = googleMatch.groupValues[1].trim()
            if (q.isNotEmpty()) {
                val uri = Uri.parse("https://www.google.com/search?q=" + Uri.encode(q))
                startActivitySafe(context, Intent(Intent.ACTION_VIEW, uri))
                out.put(JSONObject().put("name", "done").put("text", "Searching Google"))
                return out
            }
        }

        val urlMatch = Regex("\\b([a-z0-9-]+\\.(?:com|in|org|net|io|ai|co|gov|edu)(?:/[^\\s]*)?)\\b").find(lower)
        if (urlMatch != null) {
            val rawUrl = urlMatch.groupValues[1]
            val fullUrl = if (rawUrl.startsWith("http")) rawUrl else "https://$rawUrl"
            startActivitySafe(context, Intent(Intent.ACTION_VIEW, Uri.parse(fullUrl)))
            out.put(JSONObject().put("name", "wait").put("ms", 1200))
            return out
        }

        val openMatch = Regex("^(?:open|launch|start|chalaao|kholo)\\s+(.+)$").find(lower)
            ?: Regex("^(.+?)\\s+(?:kholo|open|chalaao|per jao|par jao|pe jao|me jao|mein jao|jao|lagao|dikhao)$").find(lower)
        if (openMatch != null) {
            val target = openMatch.groupValues[1].replace(Regex("\\b(?:the|my|mere|meri|app|please|bhai)\\b"), "").trim()
            if (launchApp(context, target)) {
                out.put(JSONObject().put("name", "done").put("text", "Opened $target"))
                return out
            }
            findNodeCenter(target, w, h)?.let { (x, y) ->
                out.put(JSONObject().put("name", "click").put("x", x).put("y", y))
                return out
            }
        }

        // Smart "App + Action" fallback for arbitrary commands like "mere Instagram me reels open karo"
        findMentionedApp(context, lower)?.let { (appLabel, pkg) ->
            val currentPkg = SkydiveWindows.instance?.windows?.firstOrNull { it.isFocused }?.root?.packageName?.toString()
            val cleanedTarget = lower
                .replace(appLabel, " ")
                .replace(Regex("\\b(?:mere|meri|my|the|app|me|mein|par|per|pe|ke|ka|ki|ko|se|andar|open|launch|start|kholo|chalaao|chalao|karo|jao|dikhao|please|bhai)\\b"), " ")
                .replace(Regex("\\s+"), " ").trim()
            if (currentPkg != pkg) {
                if (launchApp(context, appLabel)) {
                    if (cleanedTarget.isEmpty()) {
                        out.put(JSONObject().put("name", "done").put("text", "Opened $appLabel"))
                    } else {
                        out.put(JSONObject().put("name", "wait").put("ms", 1600))
                        out.put(JSONObject().put("name", "click_text").put("text", cleanedTarget))
                        out.put(JSONObject().put("name", "done").put("text", "Opened $cleanedTarget in $appLabel"))
                    }
                    return out
                }
            } else if (cleanedTarget.isNotEmpty()) {
                findNodeCenter(cleanedTarget, w, h)?.let { (x, y) ->
                    out.put(JSONObject().put("name", "click").put("x", x).put("y", y))
                    out.put(JSONObject().put("name", "done").put("text", "Opened $cleanedTarget"))
                    return out
                }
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

        // Universal screen-node fallback for natural commands like "mere ko wo khol do" or "<label> par click karo"
        val screenTarget = lower
            .replace(Regex("\\b(?:mere|meri|ko|wo|ye|yeh|is|us|par|per|pe|click|tap|dabao|dabaao|open|kholo|khol|do|karo|please)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (screenTarget.length >= 2) {
            findNodeCenter(screenTarget, w, h)?.let { (x, y) ->
                out.put(JSONObject().put("name", "click").put("x", x).put("y", y))
                return out
            }
        } else if (Regex("\\b(?:ye|yeh|wo|this|that)\\b").containsMatchIn(lower) &&
            Regex("\\b(?:kholo|khol|open|click|tap|dabao|dabaao)\\b").containsMatchIn(lower)) {
            findCenterClickable(w, h)?.let { (x, y) ->
                out.put(JSONObject().put("name", "click").put("x", x).put("y", y))
                return out
            }
        }

        val tapMatch = Regex("^(?:tap|click|press|select|hit|dabaao)\\s+(?:on\\s+)?(.+)$").find(lower)
        val query = tapMatch?.groupValues?.get(1)?.trim() ?: lower
        findNodeCenter(query, w, h)?.let { (x, y) ->
            out.put(JSONObject().put("name", "click").put("x", x).put("y", y))
            return out
        }

        if (launchApp(context, lower) || launchMentionedApp(context, lower)) {
            out.put(JSONObject().put("name", "done").put("text", "Opened $lower"))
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

    fun captureSize(width: Int, height: Int): Pair<Int, Int> {
        val longEdge = 270 * maxOf(width, height) / minOf(width, height) * 2
        return if (width > height) longEdge to 540 else 540 to longEdge
    }

    fun placeCall(context: Context, target: String): Boolean {
        val callAction = if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED)
            Intent.ACTION_CALL else Intent.ACTION_DIAL
        val digits = target.replace(Regex("[^0-9+*#]"), "")
        if (digits.length >= 3 && target.any { it.isDigit() }) {
            return startActivitySafe(context, Intent(callAction, Uri.parse("tel:$digits")))
        }
        val who = target.lowercase()
            .replace(Regex("\\b(?:call|phone|dial|number|lagao|lgao|karo|milaao|milao|baat|karao|ko|ka|ki|ke|se|me|par|per|pe|please)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (who.isEmpty()) return false
        val number = lookupContactNumber(context, who) ?: return false
        val cleanNum = number.replace(Regex("[^0-9+*#]"), "")
        return startActivitySafe(context, Intent(callAction, Uri.parse("tel:$cleanNum")))
    }

    @Suppress("DEPRECATION")
    fun screenBounds(context: Context): Rect {
        val wm = context.getSystemService(android.view.WindowManager::class.java)!!
        if (android.os.Build.VERSION.SDK_INT >= 30) return wm.maximumWindowMetrics.bounds
        val pt = android.graphics.Point()
        wm.defaultDisplay.getRealSize(pt)
        return Rect(0, 0, pt.x, pt.y)
    }

    fun startActivitySafe(context: Context, intent: Intent): Boolean = runCatching {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val host = SkydiveWindows.instance ?: context
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            val opts = android.app.ActivityOptions.makeBasic()
                .setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                .toBundle()
            runCatching { host.startActivity(intent, opts) }.getOrElse { host.startActivity(intent) }
        } else {
            host.startActivity(intent)
        }
        true
    }.getOrDefault(false)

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
        } ?: apps.firstOrNull {
            val l = it.loadLabel(pm).toString().lowercase().replace(Regex("[^a-z0-9]"), "")
            expanded.length >= 4 && l.length >= 4 && (l.startsWith(expanded.take(4)) || expanded.startsWith(l.take(4)))
        } ?: return false
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        return startActivitySafe(context, launch)
    }

    private fun findMentionedApp(context: Context, sentence: String): Pair<String, String>? {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val stopWords = setOf(
            "open", "launch", "start", "play", "video", "app", "apps", "chat", "note", "notes",
            "file", "files", "music", "song", "search", "call", "phone", "photo", "mere", "meri",
            "karo", "kholo", "chalao", "chala", "chalaao", "dikhao", "bhejo", "lagao", "please", "bhai"
        )
        val words = sentence.lowercase().split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in stopWords }.toSet()
        if (words.isEmpty()) return null
        val apps = pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        val match = apps.firstOrNull { info ->
            val label = info.loadLabel(pm).toString().lowercase().replace(Regex("[^a-z0-9]"), "")
            label.length >= 3 && words.any { label == it }
        } ?: apps.firstOrNull { info ->
            val label = info.loadLabel(pm).toString().lowercase().replace(Regex("[^a-z0-9]"), "")
            label.length >= 3 && words.any { label.contains(it) }
        } ?: return null
        return match.loadLabel(pm).toString().lowercase() to match.activityInfo.packageName
    }

    private fun launchMentionedApp(context: Context, sentence: String): Boolean {
        val (_, pkg) = findMentionedApp(context, sentence) ?: return false
        val launch = context.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return startActivitySafe(context, launch)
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

    fun findNodeCenter(query: String, w: Int, h: Int): Pair<Int, Int>? {
        val ax = SkydiveWindows.instance ?: return null
        val root = ax.windows.firstOrNull { it.isFocused }?.root
            ?: ax.windows.firstOrNull { it.isActive }?.root
            ?: ax.rootInActiveWindow
            ?: return null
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

    private fun findCenterClickable(w: Int, h: Int): Pair<Int, Int>? {
        val ax = SkydiveWindows.instance ?: return null
        val root = ax.windows.firstOrNull { it.isFocused }?.root
            ?: ax.windows.firstOrNull { it.isActive }?.root
            ?: ax.rootInActiveWindow
            ?: return null
        val rect = Rect()
        var best: Pair<Int, Int>? = null
        var bestDist = Int.MAX_VALUE
        val q = ArrayDeque<AccessibilityNodeInfo>()
        q.add(root)
        var checked = 0
        while (q.isNotEmpty() && checked < 120) {
            checked++
            val node = q.removeFirst()
            if (node.isVisibleToUser && node.isClickable) {
                node.getBoundsInScreen(rect)
                if (!rect.isEmpty && rect.width() < w && rect.height() < h * 8 / 10) {
                    val cx = (rect.centerX().coerceIn(0, w) * 1000) / w.coerceAtLeast(1)
                    val cy = (rect.centerY().coerceIn(0, h) * 1000) / h.coerceAtLeast(1)
                    val dist = kotlin.math.abs(cx - 500) + kotlin.math.abs(cy - 450)
                    if (dist < bestDist) {
                        bestDist = dist
                        best = cx to cy
                    }
                }
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let(q::addLast)
        }
        return best
    }
}
