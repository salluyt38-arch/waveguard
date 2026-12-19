package com.waveguard.app.skydive

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/** Zero-API-key local command engine using PackageManager + Accessibility tree. */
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

    private fun handleSingle(context: Context, lower: String, original: String, w: Int, h: Int): JSONArray {
        val out = JSONArray()
        when {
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
        }
        return out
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
