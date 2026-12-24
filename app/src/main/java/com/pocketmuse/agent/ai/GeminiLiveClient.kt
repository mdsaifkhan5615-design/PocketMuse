package com.pocketmuse.agent.ai

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.util.Base64
import androidx.core.content.ContextCompat
import com.pocketmuse.agent.core.JarvisSoundFx
import com.pocketmuse.agent.core.VoiceMatchEngine
import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.ui.JarvisVisualState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/**
 * Real-time, bidirectional audio-to-audio J.A.R.V.I.S. voice engine using
 * Google Gemini Live API (BidiGenerateContent WebSocket, default `gemini-live-1`).
 *
 * v2.1.0 Fixes:
 * - AudioTrack switched from USAGE_ASSISTANT to USAGE_MEDIA (fixes silent speaker on Honor MagicOS 10)
 * - Explicitly parses server `error` and `goAway` JSON messages (never silently drops errors)
 * - 7s `setupComplete` timeout with automatic Speech Mic fallback
 * - Only sends initial text prompt AFTER `setupComplete` (per BidiGenerateContent spec)
 * - Rolling 2.5s PCM16 ring buffer for real-time Voice Match speaker verification on tool calls
 */
class GeminiLiveClient(
    private val context: Context,
    private val prefs: AppPrefs,
    private val voiceMatch: VoiceMatchEngine,
    private val onToolCall: suspend (name: String, args: JSONObject) -> String,
    private val onVoiceBlocked: (reason: String) -> Unit,
    private val onTranscript: (isUser: Boolean, text: String) -> Unit,
    private val onStatusHint: (String) -> Unit,
    private val onLiveErrorFallback: (String) -> Unit,
    private val onVisualState: (JarvisVisualState) -> Unit,
    private val onSessionClosed: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wsClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var active = false

    @Volatile
    private var setupReady = false

    @Volatile
    private var gotAnyServerOutput = false

    @Volatile
    private var userRequestedStop = false

    @Volatile
    private var pendingInitialPrompt: String? = null

    @Volatile
    private var setupTimeoutJob: Job? = null

    @Volatile
    private var micRecord: AudioRecord? = null

    @Volatile
    private var micThread: Thread? = null

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var lastRxHintMs = 0L

    @Volatile
    private var prewarmed = false

    @Volatile
    private var prewarmOnly = false

    @Volatile
    private var turnVoiceChecked = false

    @Volatile
    private var turnBlocked = false

    @Volatile
    private var prewarmExpireJob: Job? = null

    @Volatile
    private var noReplyJob: Job? = null

    @Volatile
    private var userWasSpeaking = false

    // Rolling 2.5-second 16kHz PCM16 ring buffer for Voice Match speaker verification
    private val pcmLock = Any()
    private val pcmRing = ShortArray(INPUT_SAMPLE_RATE * 5 / 2)
    private var pcmRingPos = 0
    private var pcmRingFilled = 0

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel = _audioLevel.asStateFlow()

    private var transcriptBufferUser = StringBuilder()
    private var transcriptBufferAgent = StringBuilder()

    fun isActive(): Boolean = active

    fun isPrewarmed(): Boolean = prewarmed && setupReady && webSocket != null

    fun canUseLive(): Boolean =
        prefs.useGeminiLive && prefs.geminiApiKey.isNotBlank()

    /**
     * Silently connects and completes `setupComplete` while the app is open so tapping Orb/Talk
     * starts full-duplex Siri-speed audio in 0ms with zero cold-connect wait!
     */
    fun prewarmIfReady() {
        if (!prefs.liveAutoPrewarm || !canUseLive()) return
        if (active || webSocket != null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        prewarmOnly = true
        prewarmed = false
        setupReady = false
        gotAnyServerOutput = false
        userRequestedStop = false
        val modelId = prefs.geminiLiveModel.ifBlank { AppPrefs.DEFAULT_GEMINI_LIVE_MODEL }
        val apiKey = prefs.geminiApiKey.trim()
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()

        prewarmExpireJob?.cancel()
        prewarmExpireJob = scope.launch {
            delay(95_000L) // Close cleanly before Google's 120s idle timeout
            if (prewarmOnly && !active) {
                releaseIdlePrewarm()
            }
        }

        webSocket = wsClient.newWebSocket(req, createSocketListener(modelId))
    }

    fun releaseIdlePrewarm() {
        prewarmExpireJob?.cancel()
        prewarmExpireJob = null
        if (!active && (prewarmOnly || prewarmed)) {
            prewarmOnly = false
            prewarmed = false
            setupReady = false
            userRequestedStop = true
            val ws = webSocket
            webSocket = null
            runCatching { ws?.close(1000, "idle_release") }
        }
    }

    fun startSession(initialTextPrompt: String? = null): Boolean {
        if (!canUseLive()) return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            onStatusHint("Mic permission missing!")
            return false
        }

        // Fast path: reuse already pre-warmed OR in-flight pre-warming socket!
        val existingWs = webSocket
        if ((prewarmed || prewarmOnly) && existingWs != null && !active) {
            prewarmExpireJob?.cancel()
            prewarmExpireJob = null
            prewarmOnly = false
            val wasReady = prewarmed && setupReady
            prewarmed = false
            active = true
            gotAnyServerOutput = false
            userRequestedStop = false
            turnVoiceChecked = false
            turnBlocked = false
            userWasSpeaking = false
            clearPcmRing()
            transcriptBufferUser.clear()
            transcriptBufferAgent.clear()
            initAudioTrack()
            onVisualState(JarvisVisualState.COMMAND_LISTEN)
            if (wasReady) {
                onStatusHint("LIVE READY (instant) — bolen Boss!")
                if (!initialTextPrompt.isNullOrBlank()) {
                    sendTextTurn(initialTextPrompt)
                }
                startMicStreaming(existingWs)
            } else {
                pendingInitialPrompt = initialTextPrompt
                onStatusHint("Live finishing setup...")
                setupTimeoutJob = scope.launch {
                    delay(5000L)
                    if (active && !setupReady && !userRequestedStop) {
                        val msg = "Live setup timeout — switching to Speech Mic"
                        onStatusHint(msg)
                        finishInternal(fallbackReason = msg)
                    }
                }
            }
            return true
        }

        stopSession()
        prewarmOnly = false
        prewarmed = false
        active = true
        setupReady = false
        gotAnyServerOutput = false
        userRequestedStop = false
        turnVoiceChecked = false
        turnBlocked = false
        userWasSpeaking = false
        pendingInitialPrompt = initialTextPrompt
        lastRxHintMs = 0L
        clearPcmRing()
        transcriptBufferUser.clear()
        transcriptBufferAgent.clear()
        val modelId = prefs.geminiLiveModel.ifBlank { AppPrefs.DEFAULT_GEMINI_LIVE_MODEL }
        onVisualState(JarvisVisualState.COMMAND_LISTEN)
        onStatusHint("Connecting Live ($modelId)...")

        val apiKey = prefs.geminiApiKey.trim()
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()

        initAudioTrack()

        setupTimeoutJob = scope.launch {
            delay(6000L)
            if (active && !setupReady && !userRequestedStop) {
                val msg = "Live setup timeout ($modelId) — switching to Speech Mic"
                onStatusHint(msg)
                finishInternal(fallbackReason = msg)
            }
        }

        webSocket = wsClient.newWebSocket(req, createSocketListener(modelId))
        return true
    }

    private fun createSocketListener(modelId: String) = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!prewarmOnly) onStatusHint("Live WS open — setting up...")
            sendSetup(webSocket, modelId)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleServerJson(webSocket, text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            if (prewarmOnly && !active) {
                prewarmOnly = false
                prewarmed = false
                setupReady = false
                if (this@GeminiLiveClient.webSocket === webSocket) this@GeminiLiveClient.webSocket = null
                return
            }
            if (!userRequestedStop && (!setupReady || !gotAnyServerOutput)) {
                val msg = "Live rejected ($code): ${reason.ifBlank { "check model/key" }}"
                onStatusHint(msg)
                finishInternal(fallbackReason = msg)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (prewarmOnly && !active) {
                prewarmOnly = false
                prewarmed = false
                setupReady = false
                if (this@GeminiLiveClient.webSocket === webSocket) this@GeminiLiveClient.webSocket = null
                return
            }
            val shouldFallback = !userRequestedStop && !gotAnyServerOutput && code != 1000
            val msg = if (shouldFallback) "Live closed ($code): ${reason.ifBlank { "no reply" }}" else null
            if (msg != null) onStatusHint(msg)
            finishInternal(fallbackReason = msg)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (prewarmOnly && !active) {
                prewarmOnly = false
                prewarmed = false
                setupReady = false
                if (this@GeminiLiveClient.webSocket === webSocket) this@GeminiLiveClient.webSocket = null
                return
            }
            val errDetail = response?.let { "HTTP ${it.code}" } ?: (t.message ?: "connection failed")
            val msg = "Live error: $errDetail"
            if (!userRequestedStop) onStatusHint(msg)
            finishInternal(fallbackReason = if (!userRequestedStop && !gotAnyServerOutput) msg else null)
        }
    }

    private fun sendSetup(ws: WebSocket, modelId: String) {
        val modelPath = if (modelId.startsWith("models/")) modelId else "models/$modelId"
        val voice = prefs.geminiTtsVoice.ifBlank { "Puck" }

        val systemText = """
            You are Jarvis, the user's friendly, fast, sharp personal AI assistant on their HONOR 600 Android 16 phone in ${prefs.userCity}, UAE.
            Talk in natural Roman Urdu / Urdu / English matching how the user speaks.
            Reply immediately like Siri (1 crisp sentence max, ultra fast, never ramble).
            When doing web_search, fetch_webpage, or get_news, FIRST say "Theek hai Boss, main check kar ke batata hoon" right away before calling the tool.
            If audio is unclear or noisy, immediately say: "Saaf samajh nahi aaya Boss, dobara bolein?".
            Use remember_fact / recall_memory to remember important user facts permanently. Never stay silent.
        """.trimIndent()

        val setup = JSONObject()
            .put("model", modelPath)
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", voice)
                            )
                        )
                    )
            )
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(JSONObject().put("text", systemText))
                )
            )
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put(
                "contextWindowCompression",
                JSONObject()
                    .put("triggerTokens", 16000)
                    .put("slidingWindow", JSONObject().put("targetTokens", 6000))
            )
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", buildToolDeclarations())))

        ws.send(JSONObject().put("setup", setup).toString())
    }

    private fun buildToolDeclarations(): JSONArray {
        fun decl(name: String, desc: String, props: JSONObject = JSONObject(), required: List<String> = emptyList()): JSONObject {
            val schema = JSONObject().put("type", "OBJECT").put("properties", props)
            if (required.isNotEmpty()) schema.put("required", JSONArray(required))
            return JSONObject().put("name", name).put("description", desc).put("parameters", schema)
        }
        fun strProp(desc: String) = JSONObject().put("type", "STRING").put("description", desc)
        fun boolProp(desc: String) = JSONObject().put("type", "BOOLEAN").put("description", desc)
        fun intProp(desc: String) = JSONObject().put("type", "INTEGER").put("description", desc)

        return JSONArray()
            .put(decl("web_search", "Search live real-time internet (DuckDuckGo/Wikipedia) for current facts, prices, events, or research.",
                JSONObject().put("query", strProp("Search query")), listOf("query")))
            .put(decl("fetch_webpage", "Read and summarize content from any public URL.",
                JSONObject().put("url", strProp("Website URL")), listOf("url")))
            .put(decl("remember_fact", "Save an important user fact, preference, or memory permanently in SQLite.",
                JSONObject().put("content", strProp("Fact to remember")), listOf("content")))
            .put(decl("recall_memory", "Search permanent memory for previously saved user facts or notes.",
                JSONObject().put("query", strProp("Topic or keyword")), listOf("query")))
            .put(decl("get_time_date", "Get current local phone time and date instantly offline."))
            .put(decl("get_weather", "Get live weather and rain forecast (free Open-Meteo). Default city is user's city.",
                JSONObject().put("city", strProp("City name optional")).put("rain_focus", boolProp("True if asking specifically about rain"))))
            .put(decl("get_news", "Get top live news headlines.",
                JSONObject().put("topic", strProp("Optional topic or leave empty for top headlines"))))
            .put(decl("open_app", "Open any installed Android app including Antigravity, WhatsApp, YouTube, Camera, Settings, etc.",
                JSONObject().put("app_name", strProp("App name e.g. Antigravity, YouTube, WhatsApp")), listOf("app_name")))
            .put(decl("antigravity_prompt", "Open the Antigravity app and type/submit a prompt using Accessibility.",
                JSONObject().put("prompt", strProp("Prompt text to enter into Antigravity")), listOf("prompt")))
            .put(decl("ai_app_prompt", "Open another AI app (ChatGPT, Gemini, Claude, DeepSeek, Perplexity) and type/submit a prompt.",
                JSONObject().put("app_name", strProp("AI app name")).put("prompt", strProp("Prompt text")), listOf("app_name", "prompt")))
            .put(decl("call_contact", "Call a contact name, alias (like Ammi/Bhai), or phone number.",
                JSONObject().put("target", strProp("Contact name, alias, or number"))
                    .put("speaker", boolProp("Enable loudspeaker")), listOf("target")))
            .put(decl("flashlight", "Turn phone flashlight ON or OFF.",
                JSONObject().put("enabled", boolProp("true for ON, false for OFF")), listOf("enabled")))
            .put(decl("volume", "Control phone media volume: up, down, mute, max, status.",
                JSONObject().put("mode", strProp("up|down|mute|max|status")), listOf("mode")))
            .put(decl("set_alarm", "Set an alarm.",
                JSONObject().put("hour", intProp("0-23")).put("minute", intProp("0-59")).put("message", strProp("Label")), listOf("hour")))
            .put(decl("set_timer", "Set a countdown timer in seconds.",
                JSONObject().put("seconds", intProp("Seconds")).put("message", strProp("Label")), listOf("seconds")))
            .put(decl("device_status", "Get battery, charging, storage, time, and service status."))
            .put(decl("read_notifications", "Read recent phone notifications."))
            .put(decl("reply_notification", "Reply to an incoming notification or WhatsApp message.",
                JSONObject().put("sender", strProp("Sender name")).put("message", strProp("Reply text")), listOf("sender", "message")))
            .put(decl("whatsapp_send", "Send a WhatsApp message to a contact name, alias, or phone number.",
                JSONObject().put("target", strProp("Contact name, alias, or phone number")).put("message", strProp("Message text")), listOf("target", "message")))
            .put(decl("read_screen", "Read visible text on current screen via Accessibility."))
            .put(decl("tap_text", "Tap a button or text on current screen.",
                JSONObject().put("text", strProp("Label to tap")), listOf("text")))
            .put(decl("scroll_screen", "Scroll screen up or down.",
                JSONObject().put("direction", strProp("down|up")), listOf("direction")))
            .put(decl("save_note", "Save a note to memory.",
                JSONObject().put("content", strProp("Note text")), listOf("content")))
            .put(decl("save_alias", "Save a contact alias like Ammi or Bhai for future voice calls.",
                JSONObject().put("alias", strProp("Alias name")).put("target", strProp("Real contact name or phone number")), listOf("alias", "target")))
            .put(decl("schedule_task", "Schedule a background reminder or command.",
                JSONObject().put("title", strProp("Reminder title")).put("delay_minutes", intProp("Minutes from now")), listOf("title", "delay_minutes")))
            .put(decl("end_live_session", "Put Jarvis to sleep ONLY when the user explicitly says sleep, so jao, good night, band ho jao, or bye jarvis. Never call this for anything else."))
    }

    private fun handleServerJson(ws: WebSocket, raw: String) {
        runCatching {
            val root = JSONObject(raw)

            if (root.has("setupComplete")) {
                setupReady = true
                setupTimeoutJob?.cancel()
                setupTimeoutJob = null
                if (prewarmOnly && !active) {
                    prewarmed = true
                    return
                }
                onVisualState(JarvisVisualState.COMMAND_LISTEN)
                onStatusHint("LIVE READY — bolen Boss!")
                val initPrompt = pendingInitialPrompt
                pendingInitialPrompt = null
                if (!initPrompt.isNullOrBlank()) {
                    sendTextTurn(initPrompt)
                }
                startMicStreaming(ws)
                return
            }

            // Explicitly surface server JSON errors instead of silently ignoring them!
            val serverErr = root.optJSONObject("error")
            if (serverErr != null) {
                val code = serverErr.optInt("code", -1)
                val msgText = serverErr.optString("message").ifBlank { serverErr.toString().take(120) }
                val msg = "Live API error ($code): ${msgText.take(90)}"
                if (prewarmOnly && !active) {
                    releaseIdlePrewarm()
                    return
                }
                onStatusHint(msg)
                finishInternal(fallbackReason = msg)
                return
            }

            val goAway = root.optJSONObject("goAway")
            if (goAway != null) {
                if (prewarmOnly && !active) {
                    releaseIdlePrewarm()
                    return
                }
                val tl = goAway.optString("timeLeft")
                onStatusHint("Live session ending soon ($tl)")
            }

            val toolCall = root.optJSONObject("toolCall")
            if (toolCall != null) {
                noReplyJob?.cancel()
                val calls = toolCall.optJSONArray("functionCalls")
                if (calls != null && calls.length() > 0) {
                    gotAnyServerOutput = true
                    scope.launch {
                        val responses = JSONArray()
                        var shouldEnd = false
                        val blocked = verifyTurnSpeakerIfNeeded("tool call")
                        for (i in 0 until calls.length()) {
                            val c = calls.getJSONObject(i)
                            val id = c.optString("id")
                            val name = c.optString("name")
                            val args = c.optJSONObject("args") ?: JSONObject()
                            onStatusHint(if (blocked) "Voice locked — blocked $name" else "Live: $name...")
                            val resultText = if (name == "end_live_session" && !blocked) {
                                shouldEnd = true
                                "Ending live session, goodbye Boss."
                            } else if (blocked) {
                                "BLOCKED: Speaker voice did not match the phone owner. Refuse politely in 1 short sentence."
                            } else {
                                onToolCall(name, args)
                            }
                            responses.put(
                                JSONObject()
                                    .put("id", id)
                                    .put("name", name)
                                    .put("response", JSONObject().put("result", resultText))
                            )
                        }
                        webSocket?.send(
                            JSONObject().put(
                                "toolResponse",
                                JSONObject().put("functionResponses", responses)
                            ).toString()
                        )
                        if (shouldEnd) {
                            delay(800)
                            stopSession()
                        }
                    }
                }
            }

            val sc = root.optJSONObject("serverContent") ?: return

            if (sc.optBoolean("interrupted", false)) {
                flushAudioPlayback()
                noReplyJob?.cancel()
                turnVoiceChecked = false
                turnBlocked = false
                onVisualState(JarvisVisualState.COMMAND_LISTEN)
                onStatusHint("Sun raha hoon Boss...")
            }

            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                transcriptBufferUser.append(it)
                onStatusHint("Aap: ${transcriptBufferUser.toString().takeLast(36)}")
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                noReplyJob?.cancel()
                gotAnyServerOutput = true
                if (!turnBlocked) {
                    transcriptBufferAgent.append(it)
                    val now = System.currentTimeMillis()
                    if (now - lastRxHintMs > 400L) {
                        lastRxHintMs = now
                        onStatusHint("Jarvis: ${transcriptBufferAgent.toString().takeLast(40)}")
                    }
                }
            }

            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                var hasAudio = false
                for (i in 0 until parts.length()) {
                    val inline = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType")
                    val b64 = inline.optString("data")
                    if (mime.contains("pcm", ignoreCase = true) && b64.isNotEmpty()) {
                        hasAudio = true
                        noReplyJob?.cancel()
                        gotAnyServerOutput = true
                        if (!turnVoiceChecked && prefs.voiceMatchEnabled && voiceMatch.isEnrolled()) {
                            verifyTurnSpeakerIfNeeded("voice reply")
                        }
                        if (turnBlocked) {
                            flushAudioPlayback()
                            continue
                        }
                        onVisualState(JarvisVisualState.SPEAKING)
                        val now = System.currentTimeMillis()
                        if (now - lastRxHintMs > 900L && transcriptBufferAgent.isEmpty()) {
                            lastRxHintMs = now
                            onStatusHint("Speaking (Live)...")
                        }
                        val pcm = Base64.decode(b64, Base64.DEFAULT)
                        writePcmOut(pcm)
                    }
                }
                if (hasAudio && turnBlocked) {
                    onVisualState(JarvisVisualState.COMMAND_LISTEN)
                }
            }

            if (sc.optBoolean("turnComplete", false) || sc.optBoolean("generationComplete", false)) {
                noReplyJob?.cancel()
                val uText = transcriptBufferUser.toString().trim()
                val aText = transcriptBufferAgent.toString().trim()
                transcriptBufferUser.clear()
                transcriptBufferAgent.clear()
                if (uText.isNotEmpty()) onTranscript(true, uText)
                if (aText.isNotEmpty() && !turnBlocked) onTranscript(false, aText)
                turnVoiceChecked = false
                turnBlocked = false
                if (active) {
                    onVisualState(JarvisVisualState.COMMAND_LISTEN)
                    onStatusHint("LIVE READY — bolen Boss!")
                }
            }
        }
    }

    /**
     * Checks the rolling PCM buffer once per Live turn across ALL voice interactions
     * (both normal chat replies AND tool calls!). Returns true if speaker is BLOCKED.
     */
    private fun verifyTurnSpeakerIfNeeded(contextLabel: String): Boolean {
        if (!prefs.voiceMatchEnabled || !voiceMatch.isEnrolled()) return false
        if (turnVoiceChecked) return turnBlocked
        turnVoiceChecked = true
        val pcmSnap = snapshotRecentPcm()
        val vr = voiceMatch.verify(pcmSnap, prefs.voiceMatchStrict)
        if (vr.hasVoice && !vr.matched) {
            turnBlocked = true
            flushAudioPlayback()
            JarvisSoundFx.playRejectChime(prefs.jarvisSfxEnabled)
            val blockMsg = "${vr.reason} — $contextLabel blocked!"
            onStatusHint(blockMsg)
            onVoiceBlocked(blockMsg)
            return true
        }
        return false
    }

    fun sendTextTurn(text: String) {
        val ws = webSocket ?: return
        if (!active) return
        val msg = JSONObject().put(
            "clientContent",
            JSONObject()
                .put(
                    "turns",
                    JSONArray().put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", text)))
                    )
                )
                .put("turnComplete", true)
        )
        ws.send(msg.toString())
    }

    @SuppressLint("MissingPermission")
    private fun startMicStreaming(ws: WebSocket) {
        val minBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            onStatusHint("AudioRecord unavailable!")
            return
        }
        // Prefer standard MIC first — VOICE_COMMUNICATION can be muted/quiet on some Honor ROMs outside calls
        val sources = listOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.VOICE_COMMUNICATION)
        var rec: AudioRecord? = null
        for (src in sources) {
            val candidate = runCatching {
                AudioRecord(
                    src,
                    INPUT_SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    (minBuf * 2).coerceAtLeast(INPUT_SAMPLE_RATE)
                )
            }.getOrNull()
            if (candidate != null && candidate.state == AudioRecord.STATE_INITIALIZED) {
                rec = candidate
                break
            }
            runCatching { candidate?.release() }
        }
        val activeRec = rec ?: run {
            onStatusHint("Mic busy / failed to open!")
            return
        }
        micRecord = activeRec
        val aec = runCatching {
            if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                android.media.audiofx.AcousticEchoCanceler.create(activeRec.audioSessionId)?.apply { enabled = true }
            } else null
        }.getOrNull()
        val ns = runCatching {
            if (android.media.audiofx.NoiseSuppressor.isAvailable()) {
                android.media.audiofx.NoiseSuppressor.create(activeRec.audioSessionId)?.apply { enabled = true }
            } else null
        }.getOrNull()
        micThread = Thread({
            val pcmBuf = ByteArray(1280) // 40ms chunks at 16kHz 16-bit mono (Google Live API recommended 20-40ms!)
            var quietChunks = 0
            var warnedQuiet = false
            try {
                activeRec.startRecording()
                while (active && setupReady) {
                    val n = activeRec.read(pcmBuf, 0, pcmBuf.size)
                    if (n > 0) {
                        var sumSq = 0.0
                        val samples = n / 2
                        val shortBuf = ShortArray(samples)
                        for (i in 0 until samples) {
                            val lo = pcmBuf[i * 2].toInt() and 0xFF
                            val hi = pcmBuf[i * 2 + 1].toInt()
                            val sampleShort = ((hi shl 8) or lo).toShort()
                            shortBuf[i] = sampleShort
                            val s = sampleShort / 32768.0
                            sumSq += s * s
                        }
                        pushPcmRing(shortBuf)
                        val level = (sqrt(sumSq / samples.coerceAtLeast(1)) * 5.0).toFloat().coerceIn(0f, 1f)
                        _audioLevel.value = level

                        if (level > 0.08f) {
                            if (!userWasSpeaking) {
                                userWasSpeaking = true
                                noReplyJob?.cancel()
                            }
                            quietChunks = 0
                        } else if (level < 0.02f) {
                            quietChunks++
                            if (userWasSpeaking && quietChunks == 15) { // ~600ms silence after speech
                                userWasSpeaking = false
                                noReplyJob?.cancel()
                                noReplyJob = scope.launch {
                                    delay(2600L)
                                    if (active && !userWasSpeaking && _audioLevel.value < 0.04f) {
                                        onStatusHint("Sun nahi paya? Dobara bolein Boss!")
                                    }
                                }
                            }
                            if (!warnedQuiet && quietChunks > 90 && !gotAnyServerOutput) { // ~3.6s quiet
                                warnedQuiet = true
                                onStatusHint("Mic quiet — thoda tez bolein ya mic check karein")
                            }
                        }

                        val chunk = if (n == pcmBuf.size) pcmBuf else pcmBuf.copyOf(n)
                        val b64 = Base64.encodeToString(chunk, Base64.NO_WRAP)
                        val packet = JSONObject().put(
                            "realtimeInput",
                            JSONObject().put(
                                "audio",
                                JSONObject()
                                    .put("data", b64)
                                    .put("mimeType", "audio/pcm;rate=16000")
                            )
                        )
                        ws.send(packet.toString())
                    }
                }
            } catch (_: Throwable) {
                // ignore stop
            } finally {
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { activeRec.stop() }
                runCatching { activeRec.release() }
                if (micRecord === activeRec) micRecord = null
                _audioLevel.value = 0f
            }
        }, "gemini-live-mic").apply {
            isDaemon = true
            start()
        }
    }

    private fun clearPcmRing() {
        synchronized(pcmLock) {
            pcmRingPos = 0
            pcmRingFilled = 0
        }
    }

    private fun pushPcmRing(samples: ShortArray) {
        synchronized(pcmLock) {
            for (s in samples) {
                pcmRing[pcmRingPos] = s
                pcmRingPos = (pcmRingPos + 1) % pcmRing.size
                if (pcmRingFilled < pcmRing.size) pcmRingFilled++
            }
        }
    }

    private fun snapshotRecentPcm(): ShortArray {
        synchronized(pcmLock) {
            val out = ShortArray(pcmRingFilled)
            val start = if (pcmRingFilled < pcmRing.size) 0 else pcmRingPos
            for (i in 0 until pcmRingFilled) {
                out[i] = pcmRing[(start + i) % pcmRing.size]
            }
            return out
        }
    }

    private fun initAudioTrack() {
        runCatching {
            val minOut = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            // USAGE_MEDIA guarantees speaker playback controlled by normal Media volume on Honor MagicOS 10!
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minOut.coerceAtLeast(OUTPUT_SAMPLE_RATE))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                runCatching { track.setVolume(AudioTrack.getMaxVolume()) }
                track.play()
                audioTrack = track
            } else {
                onStatusHint("Audio output init failed!")
                track.release()
            }
        }.onFailure {
            onStatusHint("AudioTrack error: ${it.message}")
        }
    }

    private fun writePcmOut(pcm: ByteArray) {
        val track = audioTrack ?: return
        runCatching {
            val written = track.write(pcm, 0, pcm.size)
            if (written < 0) onStatusHint("Audio playback error ($written)")
        }
    }

    private fun flushAudioPlayback() {
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        }
    }

    fun stopSession() {
        userRequestedStop = true
        setupTimeoutJob?.cancel()
        setupTimeoutJob = null
        prewarmExpireJob?.cancel()
        prewarmExpireJob = null
        noReplyJob?.cancel()
        noReplyJob = null
        prewarmOnly = false
        prewarmed = false
        val ws = webSocket
        webSocket = null
        runCatching { ws?.close(1000, "user_stop") }
        finishInternal(fallbackReason = null)
    }

    private fun finishInternal(fallbackReason: String? = null) {
        setupTimeoutJob?.cancel()
        setupTimeoutJob = null
        prewarmExpireJob?.cancel()
        prewarmExpireJob = null
        noReplyJob?.cancel()
        noReplyJob = null
        pendingInitialPrompt = null
        prewarmOnly = false
        prewarmed = false
        turnVoiceChecked = false
        turnBlocked = false
        userWasSpeaking = false
        val wasActive = active || audioTrack != null || micRecord != null
        active = false
        setupReady = false
        runCatching { micRecord?.stop() }
        runCatching { micRecord?.release() }
        micRecord = null
        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }
        runCatching { audioTrack?.release() }
        audioTrack = null
        _audioLevel.value = 0f
        if (wasActive) {
            if (fallbackReason != null) {
                onLiveErrorFallback(fallbackReason)
            } else {
                onSessionClosed()
            }
        }
    }

    companion object {
        const val INPUT_SAMPLE_RATE = 16000
        const val OUTPUT_SAMPLE_RATE = 24000
    }
}
