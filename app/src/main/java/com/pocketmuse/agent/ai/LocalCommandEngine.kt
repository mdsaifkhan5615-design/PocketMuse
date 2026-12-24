package com.pocketmuse.agent.ai

import com.pocketmuse.agent.data.AgentAction
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * 100% offline, instant (<20ms), zero-cost intent parser supporting Roman Urdu + English.
 * Handles everyday mobile commands, Antigravity app control, calls, time/date, weather/rain,
 * news, contact aliases, and voice approvals.
 */
object LocalCommandEngine {

    fun parse(rawInput: String): AgentAction? {
        val text = rawInput.trim()
        if (text.isEmpty()) return null
        val lower = text.lowercase(Locale.ROOT)

        // 0. Antigravity App & Voice Prompt Macro
        Regex("""^(?:antigravity|anti gravity)\s+(?:mein|me|main|par|pe|in)?\s*(?:likho|likh|type|search|bhejo|prompt|ask|bolo|karo)\s*[:\-]?\s*(.+)""", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val prompt = m.groupValues[1].trim()
                if (prompt.isNotEmpty()) {
                    return AgentAction(
                        "antigravity_prompt",
                        JSONObject().put("prompt", prompt),
                        "Offline command: Antigravity prompt"
                    )
                }
            }
        if (containsAny(lower, "antigravity", "anti gravity") &&
            containsAny(lower, "khol", "open", "launch", "start", "chala", "run") ||
            lower in listOf("antigravity", "anti gravity")
        ) {
            return AgentAction("open_app", JSONObject().put("app_name", "Antigravity"), "Offline command: open Antigravity")
        }

        // 0B. AI-to-AI App Prompt ("ChatGPT mein likho ...", "Gemini se poochho ...")
        Regex("""^(chatgpt|gemini|claude|deepseek|perplexity)\s+(?:mein|me|main|par|pe|se|ko|in)?\s*(?:likho|likh|type|search|bhejo|prompt|ask|poochho|pucho|bolo|karo)\s*[:\-]?\s*(.+)""", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val app = m.groupValues[1].trim()
                val prompt = m.groupValues[2].trim()
                if (prompt.isNotEmpty()) {
                    return AgentAction(
                        "ai_app_prompt",
                        JSONObject().put("app_name", app).put("prompt", prompt),
                        "AI-to-AI macro: $app"
                    )
                }
            }

        // 0C. Permanent Smart Memory ("yaad rakho ...", "kya yaad hai ...")
        Regex("""^(?:yaad\s*rakho|yaad\s*rakhna|remember\s+that|remember)\s*[:\-]?\s*(.+)""", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val fact = m.groupValues[1].trim()
                if (fact.isNotEmpty()) {
                    return AgentAction("remember_fact", JSONObject().put("content", fact), "SmartMemory: save fact")
                }
            }
        Regex("""^(?:mere\s+baray\s+mein\s+kya\s+yaad\s+hai|kya\s+yaad\s+hai|recall\s+memory|meri\s+memory)\s*(.*)""", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                return AgentAction("recall_memory", JSONObject().put("query", m.groupValues[1].trim()), "SmartMemory: recall")
            }

        // 0D. Real-Time Internet Research ("research ...", "internet par dhoondho ...")
        Regex("""^(?:research\s+karo|research|internet\s+(?:par|pe)\s+(?:dhoondho|dhundo|search|check\s+karo)|web\s+search|live\s+search)\s*[:\-]?\s*(.+)""", RegexOption.IGNORE_CASE)
            .find(text)?.let { m ->
                val q = m.groupValues[1].trim()
                if (q.isNotEmpty()) {
                    return AgentAction("web_search", JSONObject().put("query", q), "Live Web Search")
                }
            }

        // 1. Live Time / Date / Day (instant offline!)
        if (containsAny(lower, "time kya", "what time", "waqt kya", "kitne baje", "time batao", "abhi kya time", "current time") ||
            lower in listOf("time", "waqt")
        ) {
            return AgentAction("get_time_date", JSONObject().put("mode", "time"), "Offline command: time")
        }
        if (containsAny(lower, "date kya", "aaj date", "tareekh", "aaj kya din", "today's date", "what date", "what day") ||
            lower in listOf("date", "day")
        ) {
            return AgentAction("get_time_date", JSONObject().put("mode", "date"), "Offline command: date")
        }

        // 2. Weather & Rain forecast (Open-Meteo $0 free, no key!)
        if (containsAny(lower, "barish", "baarish", "rain", "raining", "drizzle", "umbrella")) {
            val city = extractCity(text)
            return AgentAction(
                "get_weather",
                JSONObject().put("city", city).put("rain_focus", true),
                "Live tool: rain forecast"
            )
        }
        if (containsAny(lower, "mosam", "mausam", "weather", "temperature", "garmi", "sardi", "forecast", "dhoop")) {
            val city = extractCity(text)
            return AgentAction(
                "get_weather",
                JSONObject().put("city", city).put("rain_focus", false),
                "Live tool: weather"
            )
        }

        // 3. News / Current headlines ($0 free Google News RSS)
        if (containsAny(lower, "news", "khabrein", "khabrain", "khabar", "headlines", "taza khabar", "breaking")) {
            val topic = Regex("""(?:news|khabrein|khabrain|khabar)\s+(?:about|of|on|ki|ke)?\s*(.+)""", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)?.trim()
                ?.takeUnless { it.lowercase(Locale.ROOT) in listOf("kya hai", "batao", "sunao", "dikhao", "hai", "today", "aaj ki") }
                .orEmpty()
            return AgentAction("get_news", JSONObject().put("topic", topic), "Live tool: news")
        }

        // 4. Learn Contact Alias ("ammi ka number +971..." or "alias ammi = ...")
        Regex("""^(?:alias|contact alias)\s+([a-zA-Z]+)\s*[:=]\s*(.+)""", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            return AgentAction(
                "save_alias",
                JSONObject().put("alias", m.groupValues[1].trim()).put("target", m.groupValues[2].trim()),
                "Self-learning: save contact alias"
            )
        }
        Regex("""^([a-zA-Z]+)\s+ka\s+number\s+(\+?[\d\s\-]{5,})$""", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            return AgentAction(
                "save_alias",
                JSONObject().put("alias", m.groupValues[1].trim()).put("target", m.groupValues[2].replace(" ", "")),
                "Self-learning: save contact alias"
            )
        }

        // 5. Flashlight / Torch
        if (containsAny(lower, "torch", "flashlight", "flash light", "light on", "light off", "batti")) {
            val turnOff = containsAny(lower, "off", "band", "bund", "close", "disable")
            val turnOn = containsAny(lower, "on", "khol", "jala", "chala", "open", "enable")
            return if (turnOff || (!turnOn && lower.contains("band"))) {
                AgentAction("flashlight", JSONObject().put("enabled", false), "Offline command: torch off")
            } else {
                AgentAction("flashlight", JSONObject().put("enabled", true), "Offline command: torch on")
            }
        }

        // 6. Reminders / Background Scheduled Tasks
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
                    JSONObject().put("seconds", seconds).put("message", "Jarvis Timer"),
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
                        JSONObject().put("hour", hour).put("minute", minute).put("message", "Jarvis Alarm"),
                        "Offline command: set alarm"
                    )
                }
            }
        }

        // 7. Volume control
        if (containsAny(lower, "volume", "awaz", "awaaz", "sound", "mute", "silent", "unmute")) {
            return when {
                containsAny(lower, "mute", "silent", "chup", "band") ->
                    AgentAction("volume", JSONObject().put("mode", "mute"), "Offline command: mute")
                containsAny(lower, "max", "full") ->
                    AgentAction("volume", JSONObject().put("mode", "max"), "Offline command: max volume")
                containsAny(lower, "up", "badha", "barha", "tez", "increase", "high") ->
                    AgentAction("volume", JSONObject().put("mode", "up"), "Offline command: volume up")
                containsAny(lower, "down", "kam", "low", "decrease", "ahista") ->
                    AgentAction("volume", JSONObject().put("mode", "down"), "Offline command: volume down")
                else -> AgentAction("volume", JSONObject().put("mode", "status"), "Offline command: volume status")
            }
        }

        // 8. Device Status (battery, storage)
        if (containsAny(lower, "battery", "charge", "charging", "status", "phone info", "storage")) {
            return AgentAction("device_status", JSONObject(), "Offline command: device status")
        }

        // 9. Notes / Memory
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

        // 9.5 WhatsApp instant send
        if (lower.contains("whatsapp")) {
            val waPat1 = Regex("""whatsapp\s+(?:par|pe|to|ko)?\s*(.+?)\s+(?:ko|message|msg|bolo|likho|bhejo|send)\s*[:\-]?\s*(.+)""", RegexOption.IGNORE_CASE).find(text)
            val waPat2 = Regex("""(?:send|bhejo)\s+whatsapp\s+(?:to|ko)?\s*(.+?)\s*[:\-]\s*(.+)""", RegexOption.IGNORE_CASE).find(text)
            val m = waPat1 ?: waPat2
            if (m != null) {
                val target = m.groupValues[1].trim()
                val msg = m.groupValues[2].trim()
                if (target.isNotEmpty() && msg.isNotEmpty()) {
                    return AgentAction(
                        "whatsapp_send",
                        JSONObject().put("target", target).put("message", msg),
                        "Offline command: WhatsApp send"
                    )
                }
            }
        }

        // 10. Notifications reading & reply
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

        // 11. Scheduled tasks & Self-improvement review
        if (containsAny(lower, "show tasks", "my tasks", "scheduled tasks", "tasks dikhao", "reminders dikhao", "background tasks")) {
            return AgentAction("list_tasks", JSONObject(), "Offline command: list tasks")
        }
        if (containsAny(lower, "self review", "self improve", "scorecard", "kitna improve", "progress report")) {
            return AgentAction("self_review", JSONObject(), "Self-improvement scorecard")
        }

        // 12. Global & Screen Actions (Accessibility)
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

        // 13. Settings Panels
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

        // 14. Calls (with optional speakerphone flag!) & SMS
        val wantSpeaker = containsAny(lower, "speaker", "loudspeaker", "loud")
        Regex("""^(?:call|dial|phone karo|call karo)\s+(.+)""", RegexOption.IGNORE_CASE).find(text)?.let {
            val cleaned = it.groupValues[1].replace(Regex("""\b(on speaker|speaker par|loudspeaker|speaker)\b""", RegexOption.IGNORE_CASE), "").trim()
            if (cleaned.isNotEmpty()) {
                return AgentAction("call", JSONObject().put("target", cleaned).put("speaker", wantSpeaker), "Offline command: phone call")
            }
        }
        Regex("""^(.+?)\s+ko\s+(?:call|phone)\s*(?:karo|lagao|mila|milao)?(?:\s+speaker\s*(?:par|pe)?)?$""", RegexOption.IGNORE_CASE).find(text)?.let {
            val cleaned = it.groupValues[1].trim()
            if (cleaned.isNotEmpty()) {
                return AgentAction("call", JSONObject().put("target", cleaned).put("speaker", wantSpeaker), "Offline command: phone call")
            }
        }
        Regex("""^(?:sms|message|text)\s+(\+?\d[\d\s\-]{5,})\s+(.+)""", RegexOption.IGNORE_CASE).find(text)?.let {
            return AgentAction(
                "send_sms",
                JSONObject().put("number", it.groupValues[1].replace(" ", "")).put("message", it.groupValues[2].trim()),
                "Offline command: send SMS"
            )
        }

        // 15. Web / YouTube search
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

        // 16. Open any installed app (English + Roman Urdu)
        Regex("""^(?:open|launch|start|run)\s+(.+)""", RegexOption.IGNORE_CASE).find(text)?.let {
            val app = it.groupValues[1].trim()
            if (app.isNotEmpty()) {
                return AgentAction("open_app", JSONObject().put("app_name", app), "Offline command: open app")
            }
        }
        Regex("""^(.+?)\s+(?:kholo|khol|kholdo|open\s+karo|chalao|chala\s+do|lagao|start\s+karo)$""", RegexOption.IGNORE_CASE).find(text)?.let {
            val app = it.groupValues[1].trim()
            if (app.isNotEmpty() && !containsAny(app.lowercase(Locale.ROOT), "light", "torch", "flash", "alarm", "timer", "settings", "call", "phone")) {
                return AgentAction("open_app", JSONObject().put("app_name", app), "Offline command: open app")
            }
        }

        // 17. Greetings / help
        if (lower in listOf("hi", "hello", "hey", "salam", "assalam o alaikum", "assalamualaikum", "aoa", "help", "madad", "kya kar sakte ho", "commands")) {
            return AgentAction(
                "done",
                JSONObject().put("reply", offlineHelpText()),
                "Offline help"
            )
        }

        return null
    }

    private fun extractCity(text: String): String {
        val m = Regex("""(?:in|mein|me)\s+([A-Za-z][A-Za-z\s]{1,20})$""", RegexOption.IGNORE_CASE).find(text.trim())
            ?: return ""
        val candidate = m.groupValues[1].trim()
        val stop = setOf("aaj", "today", "now", "abhi", "barish", "rain", "weather", "mosam", "mausam", "kya", "hai")
        return if (candidate.lowercase(Locale.ROOT) in stop) "" else candidate
    }

    fun offlineHelpText(): String {
        val cal = Calendar.getInstance()
        val greet = when (cal.get(Calendar.HOUR_OF_DAY)) {
            in 5..11 -> "Good morning Boss!"
            in 12..16 -> "Good afternoon Boss!"
            in 17..20 -> "Good evening Boss!"
            else -> "Ji Boss, ready hoon!"
        }
        return "$greet Main Jarvis hoon (v2.0 Pro) — Sherpa-ONNX offline wake word + Gemini Live voice + Self-Improvement ke saath.\n\n" +
            "Bina haath lagaye bolein \"Jarvis\":\n" +
            "• \"Antigravity kholo\" / \"Antigravity mein likho ...\"\n" +
            "• \"Time kya hua hai\" / \"Date kya hai\"\n" +
            "• \"Aaj mosam kaisa hai\" / \"Barish hogi kya\"\n" +
            "• \"Aaj ki news sunao\"\n" +
            "• \"Ammi ko call lagao speaker par\" (\"Haan\"/\"Cancel\" bol kar confirm!)\n" +
            "• \"Ammi ka number +971...\" (alias yaad rakh lega)\n" +
            "• \"Self review\" (dekho kitna improve hua!)"
    }

    private fun containsAny(text: String, vararg keys: String): Boolean =
        keys.any { text.contains(it) }
}
