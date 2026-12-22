package com.pocketmuse.agent.ai

import com.pocketmuse.agent.data.AgentAction
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * 100% offline, instant, zero-cost intent parser supporting Roman Urdu + English.
 * Handles everyday mobile commands directly without any internet or LLM call.
 */
object LocalCommandEngine {

    fun parse(rawInput: String): AgentAction? {
        val text = rawInput.trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase(Locale.ROOT)

        // 1. Flashlight / Torch
        if (containsAny(lower, "torch", "flashlight", "flash light", "light on", "light off", "batti")) {
            val turnOff = containsAny(lower, "off", "band", "bund", "close", "disable")
            val turnOn = containsAny(lower, "on", "khol", "jala", "chala", "open", "enable")
            return if (turnOff || (!turnOn && lower.contains("band"))) {
                AgentAction("flashlight", JSONObject().put("enabled", false), "Offline command: torch off")
            } else {
                AgentAction("flashlight", JSONObject().put("enabled", true), "Offline command: torch on")
            }
        }

        // 2. Reminders / Background Scheduled Tasks
        Regex("""(\d+)\s*(min|mins|minute|minutes|mint)\s*(baad|after|later)?\s*(yaad\s*dilao|yaad\s*dilana|remind|reminder|alert)?\s*[:\-]?\s*(.+)""", RegexOption.IGNORE_CASE)
            .find(text)?.let { match ->
                val minutes = match.groupValues[1].toLongOrNull() ?: 0L
                val reminderText = match.groupValues[5].trim()
                if (minutes in 1..10080 && reminderText.isNotEmpty() &&
                    containsAny(lower, "yaad", "remind", "baad", "later", "after", "alert", "task")
                ) {
                    val whenMs = System.currentTimeMillis() + minutes * 60_000L
                    return AgentAction(
                        "schedule_task",
                        JSONObject()
                            .put("title", reminderText)
                            .put("command", "speak:$reminderText")
                            .put("delay_minutes", minutes)
                            .put("trigger_at_ms", whenMs),
                        "Offline command: schedule reminder"
                    )
                }
            }

        // Timer
        if (containsAny(lower, "timer")) {
            val numMatch = Regex("""(\d+)\s*(sec|second|seconds|min|mins|minute|minutes|hour|hours|ghanta|ghante)?""").find(lower)
            if (numMatch != null) {
                val n = numMatch.groupValues[1].toIntOrNull() ?: 1
                val unit = numMatch.groupValues[2]
                val seconds = when {
                    unit.startsWith("sec") -> n
                    unit.startsWith("hour") || unit.startsWith("ghant") -> n * 3600
                    else -> n * 60
                }
                return AgentAction(
                    "set_timer",
                    JSONObject().put("seconds", seconds).put("message", "PocketMuse Timer"),
                    "Offline command: set timer"
                )
            }
        }

        // Alarm
        if (containsAny(lower, "alarm")) {
            val timeMatch = Regex("""(\d{1,2})(?::(\d{2}))?\s*(am|pm)?""").find(lower)
            if (timeMatch != null) {
                var hour = timeMatch.groupValues[1].toIntOrNull() ?: 7
                val minute = timeMatch.groupValues[2].toIntOrNull() ?: 0
                val ampm = timeMatch.groupValues[3]
                if (ampm == "pm" && hour in 1..11) hour += 12
                if (ampm == "am" && hour == 12) hour = 0
                if (hour in 0..23 && minute in 0..59) {
                    return AgentAction(
                        "set_alarm",
                        JSONObject().put("hour", hour).put("minute", minute).put("message", "PocketMuse Alarm"),
                        "Offline command: set alarm"
                    )
                }
            }
        }

        // 3. Volume control
        if (containsAny(lower, "volume", "awaz", "awaaz", "sound", "mute", "silent", "unmute")) {
            return when {
                containsAny(lower, "mute", "silent", "chup", "band") ->
                    AgentAction("volume", JSONObject().put("mode", "mute"), "Offline command: mute")
                containsAny(lower, "max", "full", "zyada") && containsAny(lower, "full", "max") ->
                    AgentAction("volume", JSONObject().put("mode", "max"), "Offline command: max volume")
                containsAny(lower, "up", "badha", "barha", "tez", "increase", "high") ->
                    AgentAction("volume", JSONObject().put("mode", "up"), "Offline command: volume up")
                containsAny(lower, "down", "kam", "low", "decrease", "ahista") ->
                    AgentAction("volume", JSONObject().put("mode", "down"), "Offline command: volume down")
                else -> AgentAction("volume", JSONObject().put("mode", "status"), "Offline command: volume status")
            }
        }

        // 4. Device Status (battery, time, date, storage)
        if (containsAny(lower, "battery", "charge", "charging", "time kya", "what time", "waqt", "date", "tareekh", "status", "phone info")) {
            return AgentAction("device_status", JSONObject(), "Offline command: device status")
        }

        // 5. Notes / Memory
        val notePrefixes = listOf("note:", "note ", "yaad rakhna:", "yaad rakhna ", "yaad rakh:", "yaad rakh ", "remember ", "remember:", "save note ")
        for (p in notePrefixes) {
            if (lower.startsWith(p)) {
                val content = text.substring(p.length).trim()
                if (content.isNotEmpty()) {
                    return AgentAction("save_note", JSONObject().put("content", content), "Offline command: save note")
                }
            }
        }
        if (containsAny(lower, "notes dikhao", "show notes", "my notes", "list notes", "kya yaad hai", "notes parho", "saved notes")) {
            return AgentAction("list_notes", JSONObject(), "Offline command: list notes")
        }

        // 6. Notifications reading
        if (containsAny(lower, "notifications", "notification", "messages parho", "read messages", "unread", "kiska message", "koi message")) {
            if (containsAny(lower, "reply", "jawab")) {
                val m = Regex("""(?:reply|jawab)\s+(?:to\s+)?(.+?)\s*[:\-]\s*(.+)""", RegexOption.IGNORE_CASE).find(text)
                if (m != null) {
                    return AgentAction(
                        "reply_notification",
                        JSONObject().put("sender", m.groupValues[1].trim()).put("message", m.groupValues[2].trim()),
                        "Offline command: reply notification"
                    )
                }
            }
            if (containsAny(lower, "khol", "open", "panel", "shade", "neechy")) {
                return AgentAction("global_action", JSONObject().put("name", "notifications"), "Offline command: open shade")
            }
            return AgentAction("read_notifications", JSONObject(), "Offline command: read notifications")
        }

        // 7. Scheduled tasks list
        if (containsAny(lower, "show tasks", "my tasks", "scheduled tasks", "tasks dikhao", "reminders dikhao", "background tasks")) {
            return AgentAction("list_tasks", JSONObject(), "Offline command: list tasks")
        }

        // 8. Global & Screen Actions (Accessibility)
        if (lower in listOf("back", "piche", "peeche", "wapas", "go back")) {
            return AgentAction("global_action", JSONObject().put("name", "back"), "Offline command: back")
        }
        if (lower in listOf("home", "home screen", "go home", "bahar")) {
            return AgentAction("global_action", JSONObject().put("name", "home"), "Offline command: home")
        }
        if (containsAny(lower, "recent apps", "recents", "multitask")) {
            return AgentAction("global_action", JSONObject().put("name", "recents"), "Offline command: recents")
        }
        if (containsAny(lower, "quick settings", "control center", "control panel")) {
            return AgentAction("global_action", JSONObject().put("name", "quick_settings"), "Offline command: quick settings")
        }
        if (containsAny(lower, "screenshot", "screen shot")) {
            return AgentAction("global_action", JSONObject().put("name", "screenshot"), "Offline command: screenshot")
        }
        if (containsAny(lower, "screen par kya", "what's on screen", "whats on screen", "read screen", "screen parho")) {
            return AgentAction("read_screen", JSONObject(), "Offline command: read screen")
        }
        if (containsAny(lower, "scroll down", "neechy scroll", "neeche scroll", "niche scroll")) {
            return AgentAction("scroll", JSONObject().put("direction", "down"), "Offline command: scroll down")
        }
        if (containsAny(lower, "scroll up", "upar scroll", "oopar scroll")) {
            return AgentAction("scroll", JSONObject().put("direction", "up"), "Offline command: scroll up")
        }
        Regex("""^(?:tap|click|daba|dabao)\s+(.+)""", RegexOption.IGNORE_CASE).find(text)?.let {
            return AgentAction("tap_text", JSONObject().put("text", it.groupValues[1].trim()), "Offline command: tap text")
        }
        Regex("""^(?:type|likh|likho)\s+(.+)""", RegexOption.IGNORE_CASE).find(text)?.let {
            return AgentAction("type_text", JSONObject().put("text", it.groupValues[1].trim()), "Offline command: type text")
        }

        // 9. Settings Panels
        when {
            containsAny(lower, "wifi", "wi-fi") && containsAny(lower, "setting", "khol", "open", "on", "off", "band", "chala") ->
                return AgentAction("open_settings", JSONObject().put("section", "wifi"), "Offline command: wifi settings")
            containsAny(lower, "bluetooth") ->
                return AgentAction("open_settings", JSONObject().put("section", "bluetooth"), "Offline command: bluetooth settings")
            containsAny(lower, "hotspot") ->
                return AgentAction("open_settings", JSONObject().put("section", "hotspot"), "Offline command: hotspot settings")
            containsAny(lower, "airplane", "flight mode") ->
                return AgentAction("open_settings", JSONObject().put("section", "airplane"), "Offline command: airplane settings")
            containsAny(lower, "display setting", "brightness setting", "display settings") ->
                return AgentAction("open_settings", JSONObject().put("section", "display"), "Offline command: display settings")
            containsAny(lower, "location setting", "gps setting", "gps open", "location kholo") ->
                return AgentAction("open_settings", JSONObject().put("section", "location"), "Offline command: location settings")
            lower in listOf("settings", "settings kholo", "open settings", "setting kholo") ->
                return AgentAction("open_settings", JSONObject().put("section", "main"), "Offline command: settings")
        }

        // 10. Calls & SMS (protected by safety approval gate!)
        Regex("""^(?:call|dial|phone karo|call karo)\s+(.+)""", RegexOption.IGNORE_CASE).find(text)?.let {
            return AgentAction("call", JSONObject().put("target", it.groupValues[1].trim()), "Offline command: phone call")
        }
        Regex("""^(.+?)\s+ko\s+call\s*(?:karo|lagao|mila|milao)?$""", RegexOption.IGNORE_CASE).find(text)?.let {
            return AgentAction("call", JSONObject().put("target", it.groupValues[1].trim()), "Offline command: phone call")
        }
        Regex("""^(?:sms|message|text)\s+(\+?\d[\d\s\-]{5,})\s+(.+)""", RegexOption.IGNORE_CASE).find(text)?.let {
            return AgentAction(
                "send_sms",
                JSONObject().put("number", it.groupValues[1].replace(" ", "")).put("message", it.groupValues[2].trim()),
                "Offline command: send SMS"
            )
        }

        // 11. Web / YouTube search
        Regex("""^(?:youtube\s+search|search\s+youtube|youtube\s+par\s+search)\s+(.+)""", RegexOption.IGNORE_CASE).find(text)?.let {
            val q = java.net.URLEncoder.encode(it.groupValues[1].trim(), "UTF-8")
            return AgentAction("open_url", JSONObject().put("url", "https://www.youtube.com/results?search_query=$q"), "Offline command: youtube search")
        }
        Regex("""^(?:google\s+search|search\s+google|google\s+par|search)\s+(.+)""", RegexOption.IGNORE_CASE).find(text)?.let {
            val q = java.net.URLEncoder.encode(it.groupValues[1].trim(), "UTF-8")
            return AgentAction("open_url", JSONObject().put("url", "https://www.google.com/search?q=$q"), "Offline command: google search")
        }
        if (lower.startsWith("http://") || lower.startsWith("https://")) {
            return AgentAction("open_url", JSONObject().put("url", text), "Offline command: open URL")
        }

        // 12. Open any installed app (English + Roman Urdu)
        Regex("""^(?:open|launch|start|run)\s+(.+)""", RegexOption.IGNORE_CASE).find(text)?.let {
            val app = it.groupValues[1].trim()
            if (app.isNotEmpty()) {
                return AgentAction("open_app", JSONObject().put("app_name", app), "Offline command: open app")
            }
        }
        Regex("""^(.+?)\s+(?:kholo|khol|kholdo|open\s+karo|chalao|chala\s+do|lagao|start\s+karo)$""", RegexOption.IGNORE_CASE).find(text)?.let {
            val app = it.groupValues[1].trim()
            if (app.isNotEmpty() && !containsAny(app.lowercase(Locale.ROOT), "light", "torch", "flash", "alarm", "timer", "settings")) {
                return AgentAction("open_app", JSONObject().put("app_name", app), "Offline command: open app")
            }
        }

        // 13. Simple offline greetings / help
        if (lower in listOf("hi", "hello", "hey", "salam", "assalam o alaikum", "assalamualaikum", "aoa", "help", "madad", "kya kar sakte ho", "commands")) {
            return AgentAction(
                "done",
                JSONObject().put("reply", offlineHelpText()),
                "Offline help"
            )
        }

        return null
    }

    fun offlineHelpText(): String {
        val cal = Calendar.getInstance()
        val greet = when (cal.get(Calendar.HOUR_OF_DAY)) {
            in 5..11 -> "Good morning!"
            in 12..16 -> "Good afternoon!"
            in 17..20 -> "Good evening!"
            else -> "Salam!"
        }
        return "$greet Main PocketMuse hoon — aapka free offline + online mobile agent.\n\n" +
            "Bina internet yeh sab abhi try karein:\n" +
            "• \"YouTube kholo\" / \"open WhatsApp\" / \"open camera\"\n" +
            "• \"torch on\" / \"flashlight band karo\"\n" +
            "• \"alarm lagao 7:30 am\" / \"timer 5 minute\"\n" +
            "• \"volume badhao\" / \"mute\"\n" +
            "• \"battery kitni hai\"\n" +
            "• \"wifi settings\" / \"bluetooth settings\"\n" +
            "• \"notifications parho\"\n" +
            "• \"yaad rakhna: kal bill dena hai\" / \"notes dikhao\"\n" +
            "• \"10 min baad yaad dilana paani peena\"\n" +
            "• \"screen par kya hai\" / \"scroll down\" / \"tap Search\"\n" +
            "• \"call Ali\" (pehle approval maangega!)\n\n" +
            "Smart AI chat & multi-step app automation ke liye Settings mein free no-card API key (Gemini / Groq / OpenRouter) ya apna local Termux llama.cpp server add karein."
    }

    private fun containsAny(text: String, vararg keys: String): Boolean =
        keys.any { text.contains(it) }
}
