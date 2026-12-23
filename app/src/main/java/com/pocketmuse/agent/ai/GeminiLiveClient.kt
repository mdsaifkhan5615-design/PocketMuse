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
import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.ui.JarvisVisualState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
 * Real-time, full-duplex, audio-to-audio J.A.R.V.I.S. voice engine using
 * Google Gemini Live API (BidiGenerateContent WebSocket, FREE tier with user's AI Studio key).
 *
 * Streams 16kHz PCM mic -> Gemini Live -> plays 24kHz HD PCM immediately (~300-500ms latency)
 * with native barge-in interruption and asynchronous phone tool calling.
 */
class GeminiLiveClient(
    private val context: Context,
    private val prefs: AppPrefs,
    private val onToolCall: suspend (name: String, args: JSONObject) -> String,
    private val onTranscript: (isUser: Boolean, text: String) -> Unit,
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
    private var micRecord: AudioRecord? = null

    @Volatile
    private var micThread: Thread? = null

    @Volatile
    private var audioTrack: AudioTrack? = null

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel = _audioLevel.asStateFlow()

    private var transcriptBufferUser = StringBuilder()
    private var transcriptBufferAgent = StringBuilder()

    fun isActive(): Boolean = active

    fun canUseLive(): Boolean =
        prefs.useGeminiLive && prefs.geminiApiKey.isNotBlank()

    fun startSession(initialTextPrompt: String? = null): Boolean {
        if (!canUseLive()) return false
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return false

        stopSession()
        active = true
        setupReady = false
        transcriptBufferUser.clear()
        transcriptBufferAgent.clear()
        onVisualState(JarvisVisualState.COMMAND_LISTEN)

        val apiKey = prefs.geminiApiKey.trim()
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val req = Request.Builder().url(url).build()

        initAudioTrack()

        webSocket = wsClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                sendSetup(webSocket)
                if (!initialTextPrompt.isNullOrBlank()) {
                    scope.launch {
                        kotlinx.coroutines.delay(350)
                        sendTextTurn(initialTextPrompt)
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerJson(webSocket, text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finishInternal()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                finishInternal()
            }
        })
        return true
    }

    private fun sendSetup(ws: WebSocket) {
        val modelId = prefs.geminiLiveModel.ifBlank { AppPrefs.DEFAULT_GEMINI_LIVE_MODEL }
        val modelPath = if (modelId.startsWith("models/")) modelId else "models/$modelId"
        val voice = prefs.geminiTtsVoice.ifBlank { "Puck" }

        val systemText = """
            You are Jarvis, the user's friendly, fast, sharp personal AI assistant on their HONOR 600 Android 16 phone in ${prefs.userCity}, UAE.
            Talk in natural Roman Urdu / Urdu / English matching how the user speaks.
            Keep every reply super concise (1-2 crisp sentences max), warm, friendly, and quick — like a smart real friend/JARVIS.
            Always use the provided tools for phone actions, calls, Antigravity app, time, date, weather, rain, news, reminders, notifications, and screen control.
            Never ask the user to tap the screen if you can perform the action directly.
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
            .put(decl("get_time_date", "Get current local phone time and date instantly offline."))
            .put(decl("get_weather", "Get live weather and rain forecast (free Open-Meteo). Default city is user's city.",
                JSONObject().put("city", strProp("City name optional")).put("rain_focus", boolProp("True if asking specifically about rain"))))
            .put(decl("get_news", "Get top live news headlines.",
                JSONObject().put("topic", strProp("Optional topic or leave empty for top headlines"))))
            .put(decl("open_app", "Open any installed Android app including Antigravity, WhatsApp, YouTube, Camera, Settings, etc.",
                JSONObject().put("app_name", strProp("App name e.g. Antigravity, YouTube, WhatsApp")), listOf("app_name")))
            .put(decl("antigravity_prompt", "Open the Antigravity app and type/submit a prompt using Accessibility.",
                JSONObject().put("prompt", strProp("Prompt text to enter into Antigravity")), listOf("prompt")))
            .put(decl("call_contact", "Call a contact name, alias (like Ammi/Bhai), or phone number (goes through Safety Gate).",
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
            .put(decl("end_live_session", "Close the live voice session when user says bye/stop/sleep/bas."))
    }

    private fun handleServerJson(ws: WebSocket, raw: String) {
        runCatching {
            val root = JSONObject(raw)

            if (root.has("setupComplete")) {
                setupReady = true
                onVisualState(JarvisVisualState.COMMAND_LISTEN)
                startMicStreaming(ws)
                return
            }

            // Handle function calls asynchronously without freezing voice stream
            val toolCall = root.optJSONObject("toolCall")
            if (toolCall != null) {
                val calls = toolCall.optJSONArray("functionCalls")
                if (calls != null && calls.length() > 0) {
                    onVisualState(JarvisVisualState.THINKING)
                    scope.launch {
                        val responses = JSONArray()
                        var shouldEnd = false
                        for (i in 0 until calls.length()) {
                            val c = calls.getJSONObject(i)
                            val id = c.optString("id")
                            val name = c.optString("name")
                            val args = c.optJSONObject("args") ?: JSONObject()
                            val resultText = if (name == "end_live_session") {
                                shouldEnd = true
                                "Ending live session, goodbye Boss."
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
                            kotlinx.coroutines.delay(900)
                            stopSession()
                        }
                    }
                }
            }

            val sc = root.optJSONObject("serverContent") ?: return

            if (sc.optBoolean("interrupted", false)) {
                flushAudioPlayback()
                onVisualState(JarvisVisualState.COMMAND_LISTEN)
            }

            sc.optJSONObject("inputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                transcriptBufferUser.append(it)
            }
            sc.optJSONObject("outputTranscription")?.optString("text")?.takeIf { it.isNotEmpty() }?.let {
                transcriptBufferAgent.append(it)
            }

            val parts = sc.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val inline = parts.getJSONObject(i).optJSONObject("inlineData") ?: continue
                    val mime = inline.optString("mimeType")
                    val b64 = inline.optString("data")
                    if (mime.contains("pcm", ignoreCase = true) && b64.isNotEmpty()) {
                        onVisualState(JarvisVisualState.SPEAKING)
                        val pcm = Base64.decode(b64, Base64.DEFAULT)
                        writePcmOut(pcm)
                    }
                }
            }

            if (sc.optBoolean("turnComplete", false)) {
                val uText = transcriptBufferUser.toString().trim()
                val aText = transcriptBufferAgent.toString().trim()
                transcriptBufferUser.clear()
                transcriptBufferAgent.clear()
                if (uText.isNotEmpty()) onTranscript(true, uText)
                if (aText.isNotEmpty()) onTranscript(false, aText)
                if (active) onVisualState(JarvisVisualState.COMMAND_LISTEN)
            }
        }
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
        if (minBuf <= 0) return
        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION, // Enables hardware AEC for true full-duplex!
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                (minBuf * 2).coerceAtLeast(INPUT_SAMPLE_RATE)
            )
        }.getOrNull() ?: return
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            return
        }
        micRecord = rec
        micThread = Thread({
            val pcmBuf = ByteArray(3200) // 100ms chunks at 16kHz 16-bit mono
            try {
                rec.startRecording()
                while (active && setupReady) {
                    val n = rec.read(pcmBuf, 0, pcmBuf.size)
                    if (n > 0) {
                        var sumSq = 0.0
                        val samples = n / 2
                        for (i in 0 until samples) {
                            val lo = pcmBuf[i * 2].toInt() and 0xFF
                            val hi = pcmBuf[i * 2 + 1].toInt()
                            val s = ((hi shl 8) or lo).toShort() / 32768.0
                            sumSq += s * s
                        }
                        _audioLevel.value = (sqrt(sumSq / samples.coerceAtLeast(1)) * 5.0).toFloat().coerceIn(0f, 1f)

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
                runCatching { rec.stop() }
                runCatching { rec.release() }
                if (micRecord === rec) micRecord = null
                _audioLevel.value = 0f
            }
        }, "gemini-live-mic").apply {
            isDaemon = true
            start()
        }
    }

    private fun initAudioTrack() {
        runCatching {
            val minOut = AudioTrack.getMinBufferSize(
                OUTPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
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
            track.play()
            audioTrack = track
        }
    }

    private fun writePcmOut(pcm: ByteArray) {
        runCatching { audioTrack?.write(pcm, 0, pcm.size) }
    }

    private fun flushAudioPlayback() {
        runCatching {
            audioTrack?.pause()
            audioTrack?.flush()
            audioTrack?.play()
        }
    }

    fun stopSession() {
        active = false
        setupReady = false
        val ws = webSocket
        webSocket = null
        runCatching { ws?.close(1000, "user_stop") }
        finishInternal()
    }

    private fun finishInternal() {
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
        if (wasActive) onSessionClosed()
    }

    companion object {
        const val INPUT_SAMPLE_RATE = 16000
        const val OUTPUT_SAMPLE_RATE = 24000
    }
}
