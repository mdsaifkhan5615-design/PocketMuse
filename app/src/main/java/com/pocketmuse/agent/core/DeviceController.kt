package com.pocketmuse.agent.core

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Environment
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.SmsManager
import androidx.core.content.ContextCompat
import com.pocketmuse.agent.data.AgentAction
import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.data.MemoryStore
import com.pocketmuse.agent.data.ScheduledTask
import com.pocketmuse.agent.services.AgentAccessibilityService
import com.pocketmuse.agent.services.AgentNotificationListener
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class DeviceController(
    private val context: Context,
    private val prefs: AppPrefs,
    private val memoryStore: MemoryStore,
    private val smartMemory: com.pocketmuse.agent.data.SmartMemoryDb,
    private val taskScheduler: TaskScheduler,
    private val liveData: LiveDataTools
) {

    fun listInstalledApps(): List<Pair<String, String>> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            pm.queryIntentActivities(intent, 0)
                .map {
                    val label = it.loadLabel(pm).toString()
                    val pkg = it.activityInfo.packageName
                    label to pkg
                }
                .distinctBy { it.second }
                .sortedBy { it.first.lowercase(Locale.ROOT) }
        }.getOrDefault(emptyList())
    }

    suspend fun execute(action: AgentAction): String {
        val p = action.params
        return when (action.type) {
            "open_app" -> openApp(p.optString("app_name"))
            "antigravity_prompt" -> runAiAppPrompt("Antigravity", p.optString("prompt"))
            "ai_app_prompt" -> runAiAppPrompt(p.optString("app_name", "Antigravity"), p.optString("prompt"))
            "web_search" -> liveData.webSearch(p.optString("query"))
            "fetch_webpage" -> liveData.fetchWebpage(p.optString("url"))
            "remember_fact" -> {
                val fact = p.optString("content").trim()
                if (fact.isEmpty()) "Kya yaad rakhna hai, Boss?"
                else {
                    smartMemory.rememberFact(fact, p.optString("category", "fact"), "voice")
                    "Hamesha ke liye yaad rakh liya Boss: \"$fact\""
                }
            }
            "recall_memory" -> {
                val q = p.optString("query").trim()
                val hits = smartMemory.recallFacts(q, limit = 6)
                if (hits.isEmpty()) "Is baray mein koi saved memory nahi mili."
                else "Yaad hai Boss:\n" + hits.joinToString("\n") { "• ${it.content}" }
            }
            "get_time_date" -> liveData.getCurrentTimeAndDate(p.optString("mode", "both"))
            "get_weather" -> liveData.getWeather(p.optString("city"), p.optBoolean("rain_focus", false))
            "get_news" -> liveData.getTopNews(p.optString("topic"))
            "save_alias" -> saveAlias(p.optString("alias"), p.optString("target"))
            "open_url" -> openUrl(p.optString("url"))
            "open_settings" -> openSettings(p.optString("section", "main"))
            "flashlight" -> setFlashlight(p.optBoolean("enabled", true))
            "volume" -> handleVolume(p.optString("mode", "status"))
            "set_alarm" -> setAlarm(p.optInt("hour", 7), p.optInt("minute", 0), p.optString("message", "Jarvis Alarm"))
            "set_timer" -> setTimer(p.optInt("seconds", 60), p.optString("message", "Jarvis Timer"))
            "call" -> placeCall(p.optString("target"), p.optBoolean("speaker", prefs.speakerphoneCalls))
            "send_sms" -> sendSms(memoryStore.resolveAlias(p.optString("number")), p.optString("message"))
            "device_status" -> getDeviceStatus()
            "save_note" -> {
                val c = p.optString("content").trim()
                if (c.isEmpty()) "Note khali tha."
                else {
                    memoryStore.addNote(c)
                    smartMemory.rememberFact(c, "note", "user")
                    "Yaad rakh liya: \"$c\""
                }
            }
            "list_notes" -> listNotes()
            "schedule_task" -> scheduleTask(
                title = p.optString("title", "Reminder"),
                command = p.optString("command", "speak:${p.optString("title", "Reminder")}"),
                delayMinutes = p.optLong("delay_minutes", 5L),
                triggerAtMs = p.optLong("trigger_at_ms", 0L),
                repeatMinutes = p.optLong("repeat_minutes", 0L)
            )
            "list_tasks" -> listTasks()
            "read_notifications" -> readNotifications()
            "reply_notification" -> replyNotification(p.optString("sender"), p.optString("message"))
            "whatsapp_send" -> sendWhatsApp(p.optString("target"), p.optString("message"))
            "read_screen" -> {
                val svc = AgentAccessibilityService.instance
                    ?: return "Accessibility Service OFF hai. Honor Setup tab se ON karein."
                svc.dumpScreenSummary()
            }
            "tap_text" -> {
                val svc = AgentAccessibilityService.instance
                    ?: return "Accessibility Service OFF hai. Honor Setup tab se ON karein."
                val t = p.optString("text")
                if (svc.tapByText(t)) "Tapped: \"$t\"" else "\"$t\" screen par nahi mila."
            }
            "tap_xy" -> {
                val svc = AgentAccessibilityService.instance
                    ?: return "Accessibility Service OFF hai."
                val x = p.optDouble("x", 0.0).toFloat()
                val y = p.optDouble("y", 0.0).toFloat()
                if (svc.tapCoordinates(x, y)) "Tapped @($x, $y)" else "Tap fail hua."
            }
            "type_text" -> {
                val svc = AgentAccessibilityService.instance
                    ?: return "Accessibility Service OFF hai."
                val t = p.optString("text")
                if (svc.typeText(t)) "Typed: \"$t\"" else "Koi text input box focused nahi mila."
            }
            "scroll" -> {
                val svc = AgentAccessibilityService.instance
                    ?: return "Accessibility Service OFF hai."
                val d = p.optString("direction", "down")
                if (svc.scroll(d)) "Scrolled $d" else "Scroll fail hua."
            }
            "global_action" -> {
                val svc = AgentAccessibilityService.instance
                    ?: return "Accessibility Service OFF hai. Honor Setup tab se ON karein."
                val n = p.optString("name")
                if (svc.performGlobal(n)) "Done: $n" else "Action supported nahi ya fail hua: $n"
            }
            "done" -> p.optString("reply", "Ho gaya!")
            "ask_user" -> p.optString("question", "Aap confirmation dein.")
            else -> "Unknown action: ${action.type}"
        }
    }

    private fun saveAlias(alias: String, target: String): String {
        val a = alias.trim()
        val t = target.trim()
        if (a.isEmpty() || t.isEmpty()) return "Alias aur target number/naam dono batayein."
        memoryStore.saveAlias(a, t)
        smartMemory.rememberFact("Contact alias: $a = $t", "alias", "user")
        return "Seekh liya Boss! Ab \"$a\" ka matlab \"$t\" yaad rahega."
    }

    private suspend fun runAiAppPrompt(appName: String, prompt: String): String {
        val targetApp = appName.trim().ifBlank { "Antigravity" }
        val openRes = openApp(targetApp)
        if (openRes.contains("nahi mili")) return openRes
        val clean = prompt.trim()
        if (clean.isEmpty()) return openRes
        val svc = AgentAccessibilityService.instance
            ?: return "$openRes Prompt type karne ke liye Accessibility Service ON karein."
        kotlinx.coroutines.delay(1400L)
        val typed = svc.typeText(clean)
        if (!typed) {
            return "$targetApp khol diya — input box tap karke bol dein \"type $clean\"."
        }
        kotlinx.coroutines.delay(350L)
        val learnedBtn = smartMemory.lookupUiLabel(targetApp, "send_button")
        val candidates = listOfNotNull(learnedBtn, "Send", "Submit", "Go", "Ask", "Arrow")
        var sentLabel = ""
        for (lbl in candidates) {
            if (svc.tapByText(lbl)) {
                sentLabel = lbl
                smartMemory.recordUiSuccess(targetApp, "send_button", lbl)
                break
            }
        }
        return if (sentLabel.isNotEmpty()) {
            "$targetApp khol kar prompt bhej diya: \"$clean\""
        } else {
            "$targetApp mein prompt likh diya: \"$clean\""
        }
    }

    private fun openApp(rawName: String): String {
        val query = rawName.trim().lowercase(Locale.ROOT)
        if (query.isEmpty()) return "App ka naam batayein."

        val aliases = mapOf(
            "wa" to "whatsapp",
            "whats app" to "whatsapp",
            "yt" to "youtube",
            "insta" to "instagram",
            "fb" to "facebook",
            "cam" to "camera",
            "calc" to "calculator",
            "gal" to "gallery",
            "photos" to "gallery",
            "playstore" to "play store",
            "chrome" to "chrome",
            "browser" to "chrome",
            "gmail" to "gmail",
            "mail" to "gmail",
            "maps" to "maps",
            "map" to "maps",
            "clock" to "clock",
            "phone" to "phone",
            "dialer" to "phone",
            "contacts" to "contacts",
            "files" to "files",
            "anti gravity" to "antigravity",
            "agy" to "antigravity"
        )
        val normalized = aliases[query] ?: query
        val apps = listInstalledApps()

        val match = apps.firstOrNull { it.first.lowercase(Locale.ROOT) == normalized }
            ?: apps.firstOrNull { it.first.lowercase(Locale.ROOT).startsWith(normalized) }
            ?: apps.firstOrNull { it.first.lowercase(Locale.ROOT).contains(normalized) }
            ?: apps.firstOrNull { it.second.lowercase(Locale.ROOT).contains(normalized.replace(" ", "")) }

        if (match == null) {
            return "\"$rawName\" app phone mein nahi mili."
        }

        val launch = context.packageManager.getLaunchIntentForPackage(match.second)
            ?: return "${match.first} launch intent nahi mila."
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launch)
        return "${match.first} khol diya."
    }

    private fun openUrl(url: String): String {
        if (url.isBlank()) return "URL khali hai."
        val safeUrl = if (url.startsWith("http://") || url.startsWith("https://")) url else "https://$url"
        return try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(safeUrl)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Opened: $safeUrl"
        } catch (e: Exception) {
            "Link kholne mein error: ${e.message}"
        }
    }

    private fun openSettings(section: String): String {
        val action = when (section.lowercase(Locale.ROOT)) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "hotspot" -> Settings.ACTION_WIRELESS_SETTINGS
            "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Settings.ACTION_BATTERY_SAVER_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        return runCatching {
            context.startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "${section.replaceFirstChar { it.uppercase() }} settings khol di."
        }.getOrElse {
            "Settings kholne mein error: ${it.message}"
        }
    }

    private fun setFlashlight(enabled: Boolean): String {
        return try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraId = cm.cameraIdList.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            } ?: return "Is phone par flashlight nahi mili."
            cm.setTorchMode(cameraId, enabled)
            if (enabled) "Flashlight ON kar di." else "Flashlight OFF kar di."
        } catch (e: Exception) {
            "Flashlight control error: ${e.message}"
        }
    }

    private fun handleVolume(mode: String): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        return when (mode.lowercase(Locale.ROOT)) {
            "up" -> {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                "Media volume barha diya (${am.getStreamVolume(stream)}/${am.getStreamMaxVolume(stream)})."
            }
            "down" -> {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                "Media volume kam kar diya (${am.getStreamVolume(stream)}/${am.getStreamMaxVolume(stream)})."
            }
            "mute" -> {
                am.setStreamVolume(stream, 0, AudioManager.FLAG_SHOW_UI)
                "Media volume mute kar diya."
            }
            "max" -> {
                val max = am.getStreamMaxVolume(stream)
                am.setStreamVolume(stream, max, AudioManager.FLAG_SHOW_UI)
                "Media volume max ($max) kar diya."
            }
            else -> "Media volume: ${am.getStreamVolume(stream)}/${am.getStreamMaxVolume(stream)}"
        }
    }

    private fun setAlarm(hour: Int, minute: Int, message: String): String {
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
                putExtra(AlarmClock.EXTRA_HOUR, hour.coerceIn(0, 23))
                putExtra(AlarmClock.EXTRA_MINUTES, minute.coerceIn(0, 59))
                putExtra(AlarmClock.EXTRA_MESSAGE, message)
                putExtra(AlarmClock.EXTRA_SKIP_UI, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Alarm set karne ke liye bhej diya: %02d:%02d".format(hour, minute)
        }.getOrElse { "Alarm set error: ${it.message}" }
    }

    private fun setTimer(seconds: Int, message: String): String {
        return runCatching {
            val intent = Intent(AlarmClock.ACTION_SET_TIMER).apply {
                putExtra(AlarmClock.EXTRA_LENGTH, seconds.coerceAtLeast(1))
                putExtra(AlarmClock.EXTRA_MESSAGE, message)
                putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            "Timer start kar diya: $seconds seconds."
        }.getOrElse { "Timer set error: ${it.message}" }
    }

    private fun placeCall(target: String, speaker: Boolean = false): String {
        val rawInput = target.trim()
        if (rawInput.isEmpty()) return "Call ke liye naam ya number batayein."
        val raw = memoryStore.resolveAlias(rawInput)
        val number = if (raw.any { it.isDigit() } && raw.replace(Regex("""[\d+\-\s()]"""), "").isEmpty()) {
            raw
        } else {
            findContactNumber(raw) ?: return "Contacts mein \"$rawInput\" nahi mila (ya alias save karein: \"$rawInput ka number +971...\")."
        }

        val hasCallPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.CALL_PHONE) ==
            PackageManager.PERMISSION_GRANTED
        val intent = Intent(if (hasCallPerm) Intent.ACTION_CALL else Intent.ACTION_DIAL).apply {
            data = Uri.parse("tel:${Uri.encode(number)}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        if (speaker) {
            runCatching {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.mode = AudioManager.MODE_IN_CALL
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = true
            }
        }
        val spkTag = if (speaker) " (speaker)" else ""
        return if (hasCallPerm) "$rawInput ($number) ko call laga di$spkTag." else "Dialer khol diya: $rawInput ($number)$spkTag."
    }

    private fun findContactNumber(nameQuery: String): String? {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) return null
        return runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?",
                arrayOf("%$nameQuery%"),
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(1) else null
            }
        }.getOrNull()
    }

    private fun sendSms(number: String, message: String): String {
        if (number.isBlank() || message.isBlank()) return "SMS ke liye number aur message dono zaroori hain."
        val hasPerm = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(number)}")).apply {
                putExtra("sms_body", message)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            return "SMS app khol di ($number) — SEND_SMS permission enable karke direct bhej sakte hain."
        }
        return runCatching {
            val smsManager = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                context.getSystemService(SmsManager::class.java)
            } else {
                @Suppress("DEPRECATION")
                SmsManager.getDefault()
            }
            smsManager.sendTextMessage(number, null, message, null, null)
            "SMS bhej diya: $number"
        }.getOrElse { "SMS error: ${it.message}" }
    }

    private fun getDeviceStatus(): String {
        val bmIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bmIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bmIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = bmIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale) else -1

        val statFs = StatFs(Environment.getDataDirectory().path)
        val freeGb = statFs.availableBytes / (1024L * 1024L * 1024L)
        val totalGb = statFs.totalBytes / (1024L * 1024L * 1024L)
        val time = SimpleDateFormat("EEE, dd MMM yyyy  hh:mm a", Locale.getDefault()).format(Date())

        val acc = if (AgentAccessibilityService.isConnected()) "ON" else "OFF"
        val notif = if (AgentNotificationListener.isConnected()) "ON" else "OFF"
        return buildString {
            appendLine("Phone Status:")
            appendLine("• Battery: $pct% ${if (charging) "(Charging)" else ""}")
            appendLine("• Storage: ${freeGb}GB free / ${totalGb}GB total")
            appendLine("• Time: $time")
            appendLine("• Accessibility: $acc | Notifications: $notif")
        }.trim()
    }

    private fun listNotes(): String {
        val notes = memoryStore.loadNotes()
        if (notes.isEmpty()) return "Abhi koi saved note nahi hai. Likhein: \"yaad rakhna: ...\""
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
        return notes.take(15).mapIndexed { idx, n ->
            "${idx + 1}. ${n.content}  (${fmt.format(Date(n.createdAt))})"
        }.joinToString("\n")
    }

    private fun scheduleTask(
        title: String,
        command: String,
        delayMinutes: Long,
        triggerAtMs: Long,
        repeatMinutes: Long
    ): String {
        val whenMs = if (triggerAtMs > System.currentTimeMillis()) triggerAtMs
        else System.currentTimeMillis() + delayMinutes.coerceAtLeast(1L) * 60_000L

        val task = ScheduledTask(
            id = UUID.randomUUID().toString(),
            title = title,
            command = command,
            triggerAtMillis = whenMs,
            repeatMinutes = repeatMinutes,
            enabled = true
        )
        memoryStore.saveTask(task)
        taskScheduler.schedule(task)
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
        return "Background task set ho gaya: \"$title\" (${fmt.format(Date(whenMs))})"
    }

    private fun listTasks(): String {
        val tasks = memoryStore.loadTasks().filter { it.enabled }
        if (tasks.isEmpty()) return "Abhi koi scheduled background task nahi hai."
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())
        return tasks.mapIndexed { idx, t ->
            val rep = if (t.repeatMinutes > 0) " [every ${t.repeatMinutes}m]" else ""
            "${idx + 1}. ${t.title} — ${fmt.format(Date(t.triggerAtMillis))}$rep"
        }.joinToString("\n")
    }

    private fun readNotifications(): String {
        if (!AgentNotificationListener.isConnected()) {
            return "Notification Access OFF hai. Honor Setup tab se enable karein."
        }
        val list = AgentNotificationListener.getRecent(10)
        if (list.isEmpty()) return "Abhi koi recent notification capture nahi hua."
        return list.mapIndexed { i, n ->
            val replyTag = if (n.canReply) " [can reply]" else ""
            "${i + 1}. [${n.appLabel}] ${n.title}: ${n.text}$replyTag"
        }.joinToString("\n")
    }

    private fun replyNotification(sender: String, message: String): String {
        val svc = AgentNotificationListener.instance
            ?: return "Notification Access OFF hai."
        return svc.replyToSender(sender, message).getOrElse {
            "Reply error: ${it.message}"
        }
    }

    private suspend fun sendWhatsApp(target: String, message: String): String {
        val cleanTarget = target.trim()
        val cleanMsg = message.trim()
        if (cleanTarget.isEmpty() || cleanMsg.isEmpty()) {
            return "WhatsApp bhejne ke liye naam/number aur message dono batayein."
        }

        // 1) Fast background reply if an active replyable notification exists from this sender
        val notifSvc = AgentNotificationListener.instance
        if (notifSvc != null) {
            val quickReply = notifSvc.replyToSender(cleanTarget, cleanMsg)
            if (quickReply.isSuccess) return quickReply.getOrThrow()
        }

        // 2) Resolve alias / contact phone number
        val resolved = memoryStore.resolveAlias(cleanTarget)
        val rawNumber = if (resolved.any { it.isDigit() } &&
            resolved.replace(Regex("""[\d+\-\s()]"""), "").isEmpty()
        ) {
            resolved
        } else {
            findContactNumber(resolved)
        }

        if (rawNumber != null) {
            var digits = rawNumber.replace(Regex("""[^\d+]"""), "")
            if (digits.startsWith("+")) digits = digits.drop(1)
            else if (digits.startsWith("00")) digits = digits.drop(2)
            else if (digits.startsWith("0") && digits.length == 10) digits = "971" + digits.drop(1)

            val uri = Uri.parse("https://api.whatsapp.com/send?phone=$digits&text=${Uri.encode(cleanMsg)}")
            val launched = listOf("com.whatsapp", "com.whatsapp.w4b", null).any { pkg ->
                runCatching {
                    val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                        if (pkg != null) setPackage(pkg)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    true
                }.getOrDefault(false)
            }
            if (!launched) return "WhatsApp app open nahi ho saki."

            delay(1800)
            val svc = AgentAccessibilityService.instance
            if (svc != null) {
                val learnedSend = smartMemory.lookupUiLabel("com.whatsapp", "send")
                val candidates = listOfNotNull(learnedSend, "Send", "Send message", "Bhejein")
                for (label in candidates.distinct()) {
                    if (svc.tapByText(label)) {
                        smartMemory.recordUiSuccess("com.whatsapp", "send", label)
                        return "WhatsApp par $cleanTarget ko message bhej diya: \"$cleanMsg\""
                    }
                }
            }
            return "WhatsApp chat khol di ($cleanTarget) message ke saath — Send tap karein."
        }

        // 3) Fallback: search contact name inside WhatsApp via Accessibility
        val svc = AgentAccessibilityService.instance
            ?: return "Contacts mein \"$cleanTarget\" ka number nahi mila aur Accessibility OFF hai. Honor Setup se Accessibility ON karein."
        openApp("whatsapp")
        delay(1500)
        svc.tapByText("Search")
        delay(600)
        svc.typeText(cleanTarget)
        delay(1000)
        if (!svc.tapByText(cleanTarget)) {
            return "WhatsApp mein \"$cleanTarget\" chat nahi mili — screen par check karein."
        }
        delay(900)
        svc.typeText(cleanMsg)
        delay(500)
        val learnedSend = smartMemory.lookupUiLabel("com.whatsapp", "send")
        val sent = listOfNotNull(learnedSend, "Send", "Send message").distinct().any { label ->
            val ok = svc.tapByText(label)
            if (ok) smartMemory.recordUiSuccess("com.whatsapp", "send", label)
            ok
        }
        return if (sent) {
            "WhatsApp par $cleanTarget ko message bhej diya: \"$cleanMsg\""
        } else {
            "WhatsApp par $cleanTarget ki chat mein message type kar diya — Send tap karein."
        }
    }

    companion object {
        fun requiresApproval(action: AgentAction): Boolean {
            return when (action.type) {
                "call", "send_sms", "reply_notification", "whatsapp_send" -> true
                "tap_text" -> {
                    val t = action.params.optString("text").lowercase(Locale.ROOT)
                    listOf("send", "pay", "delete", "remove", "buy", "confirm", "purchase", "transfer", "bhejo", "order")
                        .any { t.contains(it) }
                }
                else -> false
            }
        }

        fun describeForApproval(action: AgentAction): String = when (action.type) {
            "call" -> "Call lagana: ${action.params.optString("target")}"
            "send_sms" -> "SMS bhejna ${action.params.optString("number")} ko: \"${action.params.optString("message")}\""
            "reply_notification" -> "Reply bhejna ${action.params.optString("sender")} ko: \"${action.params.optString("message")}\""
            "whatsapp_send" -> "WhatsApp bhejna ${action.params.optString("target")} ko: \"${action.params.optString("message")}\""
            "tap_text" -> "Button tap karna: \"${action.params.optString("text")}\""
            else -> "Action execute karna: ${action.type}"
        }
    }
}
