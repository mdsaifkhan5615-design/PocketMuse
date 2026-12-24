package com.pocketmuse.agent.core

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.pocketmuse.agent.ai.EmbeddedLocalLlm
import com.pocketmuse.agent.ai.FreeLlmRouter
import com.pocketmuse.agent.ai.GeminiLiveClient
import com.pocketmuse.agent.ai.GeminiTtsClient
import com.pocketmuse.agent.ai.LocalCommandEngine
import com.pocketmuse.agent.data.AgentAction
import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.data.BrainMode
import com.pocketmuse.agent.data.ChatMessage
import com.pocketmuse.agent.data.MemoryStore
import com.pocketmuse.agent.data.MessageSender
import com.pocketmuse.agent.data.PendingApproval
import com.pocketmuse.agent.data.SmartMemoryDb
import com.pocketmuse.agent.services.AgentAccessibilityService
import com.pocketmuse.agent.services.AgentForegroundService
import com.pocketmuse.agent.services.WakeWordEngine
import com.pocketmuse.agent.ui.JarvisVisualState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class AgentEngine(
    private val context: Context,
    val prefs: AppPrefs,
    val memoryStore: MemoryStore,
    val taskScheduler: TaskScheduler
) {
    val smartMemory = SmartMemoryDb(context)
    val liveData = LiveDataTools(context, prefs)
    val controller = DeviceController(context, prefs, memoryStore, smartMemory, taskScheduler, liveData)
    val llmRouter = FreeLlmRouter(prefs)
    val embeddedLlm = EmbeddedLocalLlm(context, prefs)
    val geminiTts = GeminiTtsClient(context, prefs)
    val selfImprover = SelfImprovementEngine(context, prefs, memoryStore, smartMemory)
    val voiceMatch = VoiceMatchEngine(context, prefs)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingApprovals = ConcurrentHashMap<String, PendingApproval>()

    @Volatile
    private var latestApprovalId: String? = null

    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 32)
    val events = _events.asSharedFlow()

    private val _visualState = MutableStateFlow(JarvisVisualState.STANDBY)
    val visualState = _visualState.asStateFlow()

    private val _activeAudioLevel = MutableStateFlow(0f)
    val activeAudioLevel = _activeAudioLevel.asStateFlow()

    private val _liveStatusHint = MutableStateFlow("")
    val liveStatusHint = _liveStatusHint.asStateFlow()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var pendingFollowUpListen = false

    @Volatile
    private var pendingWhatsAppSender: String? = null

    @Volatile
    private var pendingWhatsAppAtMs: Long = 0L

    val geminiLive = GeminiLiveClient(
        context = context,
        prefs = prefs,
        voiceMatch = voiceMatch,
        onToolCall = { name, args -> executeLiveToolCall(name, args) },
        onVoiceBlocked = { reason ->
            appendMessage(
                ChatMessage(
                    sender = MessageSender.SYSTEM,
                    text = "Voice Match Lock: $reason",
                    sourceBadge = "LOCK"
                )
            )
            memoryStore.appendAudit(
                com.pocketmuse.agent.data.AuditEntry(
                    input = "live_voice",
                    actionType = "voice_lock_block",
                    source = "LOCK",
                    latencyMs = 0L,
                    success = false,
                    summary = reason
                )
            )
        },
        onTranscript = { isUser, text ->
            appendMessage(
                ChatMessage(
                    sender = if (isUser) MessageSender.USER else MessageSender.AGENT,
                    text = text,
                    sourceBadge = if (isUser) "" else "LIVE VOICE"
                )
            )
        },
        onStatusHint = { hint ->
            _liveStatusHint.value = hint
        },
        onLiveErrorFallback = { errMsg ->
            _liveStatusHint.value = errMsg
            appendMessage(
                ChatMessage(
                    sender = MessageSender.SYSTEM,
                    text = "$errMsg — Speech Mic mode mein switch kar raha hoon.",
                    sourceBadge = "VOICE"
                )
            )
            wakeEngine.resumeAfterLiveSession()
            wakeEngine.triggerManualCommandListen()
        },
        onVisualState = { st -> _visualState.value = st },
        onSessionClosed = {
            _liveStatusHint.value = ""
            wakeEngine.resumeAfterLiveSession()
        }
    )

    val wakeEngine: WakeWordEngine = WakeWordEngine(
        context = context,
        prefs = prefs,
        onCommandCaptured = { spoken ->
            submitUserMessage(spoken, fromBackground = true)
        },
        onWakePromptNeeded = { wakePcm ->
            handleWakeTriggered(wakePcm)
        },
        onUnclearSpeech = {
            speakClarifyPrompt()
        },
        onBargeIn = {
            stopSpeaking()
            if (geminiLive.isActive()) geminiLive.stopSession()
            _visualState.value = JarvisVisualState.COMMAND_LISTEN
            wakeEngine.enterAwakeSession()
        },
        onVisualState = { st ->
            if (!geminiLive.isActive()) _visualState.value = st
        }
    )

    val troubleshooter = Troubleshooter(
        context = context,
        prefs = prefs,
        smartMemory = smartMemory,
        voiceMatch = voiceMatch,
        llmRouter = llmRouter,
        geminiLive = geminiLive,
        wakeEngine = wakeEngine,
        selfImprover = selfImprover
    )

    init {
        selfImprover.scheduleNightlyWorker()
        // Warm neural speaker verification model off main thread if downloaded (crash-guarded)
        scope.launch {
            if (voiceMatch.isNeuralDownloaded()) {
                voiceMatch.ensureNeuralLoaded()
            }
        }
        scope.launch {
            combine(wakeEngine.audioLevel, geminiLive.audioLevel) { w, l ->
                if (geminiLive.isActive()) l else w
            }.collect { _activeAudioLevel.value = it }
        }
        scope.launch {
            wakeEngine.statusHint.collect { h ->
                if (!geminiLive.isActive() && h.isNotBlank()) _liveStatusHint.value = h
            }
        }
        if (memoryStore.loadMessages().isEmpty()) {
            appendMessage(
                ChatMessage(
                    sender = MessageSender.AGENT,
                    text = LocalCommandEngine.offlineHelpText(),
                    sourceBadge = "J.A.R.V.I.S."
                )
            )
        }
    }

    /**
     * Triggered when user taps Orb / Talk / Sleep button.
     * - If currently AWAKE or Live -> puts Jarvis cleanly to SLEEP.
     * - If SLEEPING -> wakes into persistent AWAKE session (stays awake until user says "sleep").
     */
    fun activateJarvisVoice() {
        stopSpeaking()
        if (geminiLive.isActive() || wakeEngine.isStayAwake()) {
            goToSleep(speakBye = false)
            return
        }
        enterAwakeVoiceMode()
    }

    fun goToSleep(speakBye: Boolean = true) {
        if (geminiLive.isActive()) {
            geminiLive.stopSession()
        }
        wakeEngine.enterSleepMode()
        if (speakBye) {
            speakText("Theek hai Boss, sleep mode mein ja raha hoon.", force = true, followUpListen = false)
        }
    }

    private fun enterAwakeVoiceMode() {
        if (geminiLive.canUseLive()) {
            wakeEngine.pauseForLiveSession()
            val ok = geminiLive.startSession()
            if (ok) {
                JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
                return
            }
            wakeEngine.resumeAfterLiveSession()
        }
        JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
        wakeEngine.enterAwakeSession()
    }

    private fun handleWakeTriggered(wakePcm: ShortArray?) {
        stopSpeaking()
        // VOICE LOCK FIRST: Verify speaker BEFORE chiming, waking, or opening Gemini Live!
        if (prefs.voiceMatchEnabled && voiceMatch.isEnrolled()) {
            scope.launch {
                val pcmToCheck = if (wakePcm != null && voiceMatch.hasEnoughSpeech(wakePcm)) {
                    wakePcm
                } else {
                    _liveStatusHint.value = "Voice Lock check — 1.8s bolen \"Jarvis\"..."
                    wakeEngine.pauseForVoiceCheck()
                    val rec = voiceMatch.recordClip(durationMs = 1800L) { lvl ->
                        _activeAudioLevel.value = lvl
                    }
                    wakeEngine.resumeAfterVoiceCheck()
                    if (rec.isFailure) {
                        _liveStatusHint.value = "SLEEPING — voice check failed"
                        wakeEngine.enterSleepMode()
                        return@launch
                    }
                    rec.getOrThrow()
                }
                val vr = voiceMatch.verify(pcmToCheck, prefs.voiceMatchStrict)
                if (!vr.matched) {
                    _liveStatusHint.value = "Wake BLOCKED (${vr.reason}) — sleeping"
                    memoryStore.appendAudit(
                        com.pocketmuse.agent.data.AuditEntry(
                            input = "wake_word",
                            actionType = "voice_wake_block",
                            source = "LOCK",
                            latencyMs = 0L,
                            success = false,
                            summary = vr.reason
                        )
                    )
                    wakeEngine.enterSleepMode()
                    return@launch
                }
                // Voice matched owner -> NOW wake up & stay awake until "sleep"!
                _liveStatusHint.value = "${vr.reason} — AWAKE!"
                if (geminiLive.canUseLive() && !geminiLive.isActive()) {
                    wakeEngine.pauseForLiveSession()
                    if (geminiLive.startSession()) {
                        JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
                        return@launch
                    }
                    wakeEngine.resumeAfterLiveSession()
                }
                JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
                val greet = listOf("Ji Boss, bolen!", "Yes Boss, sun raha hoon!", "Haan ji, hukam karein!").random()
                _visualState.value = JarvisVisualState.SPEAKING
                wakeEngine.enterAwakeSession()
                speakText(greet, force = true, followUpListen = true)
            }
            return
        }

        // No Voice Lock trained yet -> wake immediately & stay awake until "sleep"
        if (geminiLive.canUseLive() && !geminiLive.isActive()) {
            wakeEngine.pauseForLiveSession()
            if (geminiLive.startSession()) {
                JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
                return
            }
            wakeEngine.resumeAfterLiveSession()
        }
        JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
        val greet = listOf("Ji Boss, bolen!", "Yes Boss, sun raha hoon!", "Haan ji, hukam karein!").random()
        _visualState.value = JarvisVisualState.SPEAKING
        wakeEngine.enterAwakeSession()
        speakText(greet, force = true, followUpListen = true)
    }

    private fun speakClarifyPrompt() {
        val msg = "Saaf samajh nahi aaya Boss, dobara bolein?"
        _liveStatusHint.value = msg
        _visualState.value = JarvisVisualState.SPEAKING
        speakText(msg, force = true, followUpListen = true)
    }

    fun submitUserMessage(text: String, fromBackground: Boolean = false) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        // Explicit sleep command puts Jarvis cleanly back to SLEEPING mode
        if (WakeWordEngine.isSleepCommand(clean)) {
            appendMessage(ChatMessage(sender = MessageSender.USER, text = clean))
            goToSleep(speakBye = true)
            return
        }

        // Handle Voice-Only Confirmation ("Haan" / "Cancel") if approval is waiting
        val pendingId = latestApprovalId
        if (prefs.voiceConfirmEnabled && pendingId != null && pendingApprovals.containsKey(pendingId)) {
            val lower = clean.lowercase(Locale.ROOT)
            val isYes = lower in listOf("haan", "han", "yes", "ok", "okay", "confirm", "bhejo", "laga do", "kar do", "do it", "approve", "jee", "ji")
            val isNo = lower in listOf("nahi", "nai", "no", "cancel", "ruko", "stop", "mat karo", "abort", "nahin")
            if (isYes) {
                appendMessage(ChatMessage(sender = MessageSender.USER, text = clean))
                resolveApproval(pendingId, approved = true)
                return
            } else if (isNo) {
                appendMessage(ChatMessage(sender = MessageSender.USER, text = clean))
                resolveApproval(pendingId, approved = false)
                return
            }
        }

        // Handle follow-up instruction after an incoming WhatsApp announcement
        val waSender = pendingWhatsAppSender
        if (waSender != null && (System.currentTimeMillis() - pendingWhatsAppAtMs) < 120_000L) {
            val lower = clean.lowercase(Locale.ROOT)
            val isIgnore = lower in listOf("ignore", "chodo", "rehne do", "kuch nahi", "nahi", "no", "cancel", "mat bhejo")
            if (isIgnore) {
                pendingWhatsAppSender = null
                appendMessage(ChatMessage(sender = MessageSender.USER, text = clean))
                val msg = "Theek hai Boss, $waSender ka message ignore kar diya."
                appendMessage(ChatMessage(sender = MessageSender.AGENT, text = msg, sourceBadge = "WHATSAPP"))
                speakIfEnabled(msg)
                return
            }
            val replyPrefix = Regex("""^(?:haan\s+)?(?:reply(?:\s+karo|\s+bhejo|\s+do)?|jawab(?:\s+do|\s+bhejo)?|bolo|bhejo|keh\s*do|send)\s*[:\-]?\s*(.+)$""", RegexOption.IGNORE_CASE)
                .find(clean)
            if (replyPrefix != null) {
                val replyBody = replyPrefix.groupValues[1].trim()
                if (replyBody.isNotEmpty()) {
                    pendingWhatsAppSender = null
                    appendMessage(ChatMessage(sender = MessageSender.USER, text = clean))
                    val action = AgentAction(
                        "reply_notification",
                        JSONObject().put("sender", waSender).put("message", replyBody),
                        "WhatsApp follow-up reply"
                    )
                    scope.launch {
                        executeDirectAction(clean, action, "WHATSAPP", System.currentTimeMillis(), fromBackground)
                    }
                    return
                }
            }
        }

        // Voice Match verification for one-shot wake commands (e.g. "Jarvis torch on" spoken while SLEEPING)
        if (fromBackground && !wakeEngine.isStayAwake() && prefs.voiceMatchEnabled && voiceMatch.isEnrolled()) {
            scope.launch {
                _liveStatusHint.value = "Voice Match check — 1.8s bolen: \"Jarvis\""
                _visualState.value = JarvisVisualState.COMMAND_LISTEN
                wakeEngine.pauseForVoiceCheck()
                val rec = voiceMatch.recordClip(durationMs = 1800L) { lvl ->
                    _activeAudioLevel.value = lvl
                }
                wakeEngine.resumeAfterVoiceCheck()
                if (rec.isFailure) {
                    val err = rec.exceptionOrNull()?.message ?: "mic busy"
                    _liveStatusHint.value = "Voice check failed: $err"
                    appendMessage(
                        ChatMessage(
                            sender = MessageSender.SYSTEM,
                            text = "Voice Match check nahi ho saka ($err) — command rok di gayi.",
                            sourceBadge = "LOCK"
                        )
                    )
                    return@launch
                }
                val vr = voiceMatch.verify(rec.getOrThrow(), prefs.voiceMatchStrict)
                if (!vr.matched) {
                    JarvisSoundFx.playRejectChime(prefs.jarvisSfxEnabled)
                    val msg = "Voice Match blocked (${vr.similarityPct}%): \"$clean\""
                    _liveStatusHint.value = "${vr.reason} — blocked!"
                    appendMessage(
                        ChatMessage(
                            sender = MessageSender.SYSTEM,
                            text = msg,
                            sourceBadge = "LOCK"
                        )
                    )
                    memoryStore.appendAudit(
                        com.pocketmuse.agent.data.AuditEntry(
                            input = clean,
                            actionType = "voice_lock_block",
                            source = "LOCK",
                            latencyMs = 0L,
                            success = false,
                            summary = vr.reason
                        )
                    )
                    return@launch
                }
                _liveStatusHint.value = "${vr.reason} — executing!"
                appendMessage(ChatMessage(sender = MessageSender.USER, text = clean))
                runGoal(clean, fromBackground)
            }
            return
        }

        appendMessage(ChatMessage(sender = MessageSender.USER, text = clean))
        _liveStatusHint.value = "Thinking: \"${clean.take(28)}\"..."
        scope.launch {
            runGoal(clean, fromBackground)
        }
    }

    fun onIncomingWhatsAppMessage(item: com.pocketmuse.agent.data.CapturedNotification) {
        if (!prefs.whatsappAutoAnnounce) return
        if (pendingApprovals.isNotEmpty()) return
        pendingWhatsAppSender = item.title
        pendingWhatsAppAtMs = System.currentTimeMillis()
        val preview = item.text.take(140)
        appendMessage(
            ChatMessage(
                sender = MessageSender.AGENT,
                text = "WhatsApp (${item.title}): \"$preview\"\nBatayein Boss, kya karna hai — reply bhejun?",
                sourceBadge = "WHATSAPP"
            )
        )
        AgentForegroundService.postAlert(context, "WhatsApp: ${item.title}", "$preview — Kya reply bhejun?")
        if (!geminiLive.isActive()) {
            speakText(
                "Boss, WhatsApp par ${item.title} ka message aaya hai: $preview. Batayein kya karna hai?",
                force = true,
                followUpListen = true
            )
        }
    }

    fun runScheduledCommand(title: String, command: String) {
        scope.launch {
            if (command.startsWith("speak:")) {
                val msg = command.removePrefix("speak:").trim().ifBlank { title }
                appendMessage(
                    ChatMessage(
                        sender = MessageSender.AGENT,
                        text = "Reminder: $msg",
                        sourceBadge = "BG TASK"
                    )
                )
                AgentForegroundService.postAlert(context, "Jarvis Reminder", msg)
                speakIfEnabled(msg)
            } else {
                appendMessage(
                    ChatMessage(
                        sender = MessageSender.SYSTEM,
                        text = "Background task running: $title",
                        sourceBadge = "BG TASK"
                    )
                )
                runGoal(command, fromBackground = true)
            }
        }
    }

    private suspend fun executeLiveToolCall(name: String, args: JSONObject): String {
        val t0 = System.currentTimeMillis()
        val actionType = when (name) {
            "call_contact" -> "call"
            "scroll_screen" -> "scroll"
            else -> name
        }
        val action = AgentAction(actionType, args, "Gemini Live tool")
        if (prefs.safetyGateEnabled && DeviceController.requiresApproval(action)) {
            requestApproval(action, "Live voice: $name", 0, "LIVE VOICE", fromBackground = true)
            return "Safety approval requested. Tell the user briefly to say Haan to confirm or Cancel to abort."
        }
        val result = controller.execute(action)
        val ok = !result.contains("error", true) && !result.contains("nahi mili", true)
        selfImprover.recordExecution(name, action, "LIVE VOICE", System.currentTimeMillis() - t0, ok, result)
        return result
    }

    private suspend fun runGoal(userGoal: String, fromBackground: Boolean) {
        val t0 = System.currentTimeMillis()

        // Tier 0A: Self-Learned Instant Shortcut (<15ms, zero AI call!)
        val learned = selfImprover.lookupPromotedShortcut(userGoal)
        if (learned != null) {
            executeDirectAction(userGoal, learned, "LEARNED", t0, fromBackground)
            return
        }

        // Tier 0B: Instant zero-cost offline command parser + live free data tools (weather/news/time/date)
        if (prefs.brainMode != BrainMode.ONLINE_ONLY) {
            val quick = LocalCommandEngine.parse(userGoal)
            if (quick != null) {
                if (quick.type == "done") {
                    val reply = quick.params.optString("reply")
                    appendMessage(ChatMessage(sender = MessageSender.AGENT, text = reply, sourceBadge = "OFFLINE"))
                    selfImprover.recordExecution(userGoal, quick, "OFFLINE", System.currentTimeMillis() - t0, true, reply)
                    speakIfEnabled(reply)
                    return
                }
                if (quick.type == "self_review") {
                    val report = selfImprover.runNightlyReview()
                    appendMessage(ChatMessage(sender = MessageSender.AGENT, text = report, sourceBadge = "SELF-AI"))
                    speakIfEnabled(report)
                    return
                }
                executeDirectAction(userGoal, quick, "OFFLINE", t0, fromBackground)
                return
            }
        }

        // Tier 1: OFFLINE_ONLY built-in LiteRT-LM model (Qwen3 0.6B / 1.7B)
        if (prefs.brainMode == BrainMode.OFFLINE_ONLY) {
            if (embeddedLlm.isModelDownloaded()) {
                runLlmLoop(userGoal, maxSteps = 2, fromBackground = fromBackground, lastObservation = null, forceEmbeddedOnly = true, startedMs = t0)
            } else {
                val msg = "Offline Local AI model abhi download nahi hua, Boss. Local / AI tab se Qwen3 0.6B ya 1.7B download karein!"
                appendMessage(ChatMessage(sender = MessageSender.AGENT, text = msg, sourceBadge = "OFFLINE"))
                speakIfEnabled(msg)
            }
            return
        }

        // Tier 1.5: Ultra-fast plain-text chat path (~0.4-1.0s) for general questions & conversation!
        // Skips 700-token tool schemas, installed app list, JSON wrapper, and multi-step loop.
        if (!looksLikePhoneAction(userGoal) && (prefs.hasAnyOnlineKey() || prefs.localServerEnabled)) {
            val fastSys = "You are Jarvis, a friendly, ultra-fast voice assistant on Honor 600 in ${prefs.userCity}, UAE. " +
                "Reply in 1 short crisp sentence matching the user's language (Roman Urdu or English). Never over-explain."
            val fastRes = llmRouter.fastChat(fastSys, userGoal)
            if (fastRes.isSuccess) {
                val resp = fastRes.getOrThrow()
                val ms = System.currentTimeMillis() - t0
                val reply = resp.text.trim()
                val badge = "${resp.sourceName.replace(" FREE", "")} • ${ms}ms"
                _liveStatusHint.value = "Replied in ${ms}ms"
                selfImprover.recordExecution(userGoal, AgentAction("done", JSONObject().put("reply", reply)), resp.sourceName, ms, true, reply)
                appendMessage(ChatMessage(sender = MessageSender.AGENT, text = reply, sourceBadge = badge))
                if (fromBackground) AgentForegroundService.postAlert(context, "J.A.R.V.I.S.", reply)
                speakIfEnabled(reply)
                return
            }
        }

        // Tier 2: Multi-step AI tool loop (only for phone/app/screen actions or fallback)
        val lowerGoal = userGoal.lowercase(Locale.ROOT)
        if (listOf("research", "search", "dhoondho", "website", "news", "khabar", "kya hai", "check").any { lowerGoal.contains(it) }) {
            _liveStatusHint.value = "Theek hai Boss, check kar raha hoon..."
            if (prefs.voiceReplyEnabled) {
                speakText("Theek hai Boss, main check kar ke batata hoon.", force = false, followUpListen = false)
            }
        }
        runLlmLoop(userGoal, maxSteps = 3, fromBackground = fromBackground, lastObservation = null, forceEmbeddedOnly = false, startedMs = t0)
    }

    private fun looksLikePhoneAction(raw: String): Boolean {
        val lower = raw.lowercase(Locale.ROOT)
        return listOf(
            "open", "khol", "launch", "start", "chala", "close", "band", "tap", "click",
            "scroll", "type", "likh", "send", "bhejo", "call", "phone", "dial", "sms", "message",
            "alarm", "timer", "remind", "yaad", "torch", "flash", "light", "volume", "awaz",
            "mute", "wifi", "bluetooth", "hotspot", "setting", "screen", "battery", "storage",
            "notification", "note", "save", "alias", "number", "screenshot", "back", "home",
            "antigravity", "whatsapp", "youtube", "chrome", "chatgpt", "gemini", "claude",
            "deepseek", "perplexity", "camera", "map", "research", "search", "dhoondho", "website"
        ).any { lower.contains(it) }
    }

    private suspend fun executeDirectAction(
        userGoal: String,
        action: AgentAction,
        sourceBadge: String,
        startedMs: Long,
        fromBackground: Boolean
    ) {
        if (prefs.safetyGateEnabled && DeviceController.requiresApproval(action)) {
            requestApproval(action, userGoal, 0, sourceBadge, fromBackground)
            return
        }
        if (action.type in listOf("web_search", "fetch_webpage", "get_news")) {
            _liveStatusHint.value = "Theek hai Boss, check kar raha hoon..."
            if (prefs.voiceReplyEnabled) {
                speakText("Theek hai Boss, main check kar ke batata hoon.", force = false, followUpListen = false)
            }
        }
        val result = controller.execute(action)
        val ok = !result.contains("error", true) && !result.contains("nahi mili", true) && !result.contains("fail", true)
        val badge = if (action.type in listOf("get_weather", "get_news", "web_search", "fetch_webpage")) "LIVE FREE" else sourceBadge
        prefs.lastActiveSource = badge
        selfImprover.recordExecution(userGoal, action, badge, System.currentTimeMillis() - startedMs, ok, result)
        appendMessage(ChatMessage(sender = MessageSender.AGENT, text = result, sourceBadge = badge))
        if (fromBackground) AgentForegroundService.postAlert(context, "Jarvis", result)
        speakIfEnabled(result)
    }

    private suspend fun runLlmLoop(
        goal: String,
        maxSteps: Int,
        fromBackground: Boolean,
        lastObservation: String?,
        forceEmbeddedOnly: Boolean = false,
        startedMs: Long = System.currentTimeMillis()
    ) {
        _visualState.value = JarvisVisualState.THINKING
        val scratchpad = mutableListOf<String>()
        if (!lastObservation.isNullOrBlank()) {
            scratchpad.add("Previous action result: $lastObservation")
        }

        for (step in 1..maxSteps) {
            val sysPrompt = buildSystemPrompt()
            val userPrompt = buildStepPrompt(goal, scratchpad, step, maxSteps)
            val fastSys = buildFastLocalPrompt()
            val fastUser = if (scratchpad.isEmpty()) goal else "$goal\nLast: ${scratchpad.last().take(160)}"

            val llmResult = when {
                forceEmbeddedOnly -> embeddedLlm.generate(fastSys, fastUser)
                prefs.brainMode == BrainMode.LOCAL_LLM -> {
                    val emb = if (embeddedLlm.isModelDownloaded()) embeddedLlm.generate(fastSys, fastUser) else null
                    if (emb != null && emb.isSuccess) emb else llmRouter.chat(sysPrompt, userPrompt)
                }
                prefs.brainMode == BrainMode.AUTO -> {
                    val onlineFirst = if (prefs.hasAnyOnlineKey() || prefs.localServerEnabled) {
                        llmRouter.chat(sysPrompt, userPrompt)
                    } else null
                    if (onlineFirst != null && onlineFirst.isSuccess) {
                        onlineFirst
                    } else if (embeddedLlm.isModelDownloaded()) {
                        embeddedLlm.generate(fastSys, fastUser)
                    } else {
                        onlineFirst ?: Result.failure(IllegalStateException("No AI model configured"))
                    }
                }
                else -> llmRouter.chat(sysPrompt, userPrompt)
            }

            if (llmResult.isFailure) {
                val err = llmResult.exceptionOrNull()?.message ?: "connection error"
                val fallback = if (prefs.hasAnyOnlineKey() || prefs.localServerEnabled || embeddedLlm.isModelDownloaded()) {
                    "AI engine abhi unavailable hai ($err). Offline commands (call, time, torch, Antigravity) abhi bhi kaam karenge."
                } else {
                    "Boss, abhi na Gemini key set hai aur na Local AI downloaded hai. Local / AI tab khol kar free Gemini key lagayein (instant live voice ke liye) ya Qwen3 model download karein."
                }
                selfImprover.recordExecution(goal, null, "ERROR", System.currentTimeMillis() - startedMs, false, err)
                appendMessage(ChatMessage(sender = MessageSender.AGENT, text = fallback, sourceBadge = "OFFLINE"))
                speakIfEnabled(fallback)
                return
            }

            val resp = llmResult.getOrThrow()
            val action = parseActionJson(resp.text)

            if (action.type == "done" || action.type == "ask_user") {
                val reply = action.params.optString("reply", action.params.optString("question", resp.text))
                selfImprover.recordExecution(goal, action, resp.sourceName, System.currentTimeMillis() - startedMs, true, reply)
                appendMessage(ChatMessage(sender = MessageSender.AGENT, text = reply, sourceBadge = resp.sourceName))
                if (fromBackground) AgentForegroundService.postAlert(context, "J.A.R.V.I.S.", reply)
                speakIfEnabled(reply)
                return
            }

            if (prefs.safetyGateEnabled && DeviceController.requiresApproval(action)) {
                requestApproval(action, goal, maxSteps - step, resp.sourceName, fromBackground)
                return
            }

            val observation = controller.execute(action)
            scratchpad.add("Step $step: action=${action.type} result=${observation.take(350)}")
            selfImprover.recordExecution(goal, action, resp.sourceName, System.currentTimeMillis() - startedMs, !observation.contains("fail", true), observation)

            if (action.type in listOf("open_app", "tap_text", "tap_xy", "scroll", "type_text", "global_action")) {
                delay(650)
            }
        }

        val summary = scratchpad.lastOrNull() ?: "Task complete, Boss."
        appendMessage(ChatMessage(sender = MessageSender.AGENT, text = summary, sourceBadge = prefs.lastActiveSource))
        speakIfEnabled(summary)
    }

    private fun requestApproval(
        action: AgentAction,
        originalGoal: String,
        remainingSteps: Int,
        sourceBadge: String,
        fromBackground: Boolean
    ) {
        val id = UUID.randomUUID().toString()
        val desc = DeviceController.describeForApproval(action)
        val pending = PendingApproval(id, desc, action, remainingSteps, originalGoal, sourceBadge)
        pendingApprovals[id] = pending
        latestApprovalId = id

        _visualState.value = JarvisVisualState.APPROVAL
        JarvisSoundFx.playAlertChime(prefs.jarvisSfxEnabled)

        val confirmHint = if (prefs.voiceConfirmEnabled) "\nBolein \"Haan\" (confirm) ya \"Cancel\"." else ""
        appendMessage(
            ChatMessage(
                sender = MessageSender.APPROVAL,
                text = "Approval chahiye (Safety Gate):\n$desc$confirmHint",
                sourceBadge = sourceBadge,
                approvalId = id,
                approvalResolved = false
            )
        )
        speakText("Boss, confirm karein: $desc. Haan bolun ya Cancel?", force = true, followUpListen = prefs.voiceConfirmEnabled)
        if (fromBackground) {
            AgentForegroundService.postApprovalAlert(context, id, desc)
        }
    }

    fun resolveApproval(approvalId: String, approved: Boolean) {
        val pending = pendingApprovals.remove(approvalId) ?: return
        if (latestApprovalId == approvalId) latestApprovalId = null
        val updated = memoryStore.loadMessages().map { m ->
            if (m.approvalId == approvalId) m.copy(approvalResolved = true) else m
        }
        memoryStore.saveMessages(updated)
        _events.tryEmit(Unit)

        if (!approved) {
            appendMessage(
                ChatMessage(
                    sender = MessageSender.SYSTEM,
                    text = "Cancelled: ${pending.description}",
                    sourceBadge = "SAFETY"
                )
            )
            speakIfEnabled("Cancel kar diya, Boss.")
            return
        }

        scope.launch {
            val result = controller.execute(pending.action)
            selfImprover.recordExecution(pending.originalGoal, pending.action, pending.sourceBadge, 0L, true, result)
            appendMessage(
                ChatMessage(
                    sender = MessageSender.AGENT,
                    text = "Approved & done: $result",
                    sourceBadge = pending.sourceBadge
                )
            )
            speakIfEnabled(result)
            if (pending.remainingSteps > 0) {
                delay(600)
                runLlmLoop(pending.originalGoal, pending.remainingSteps, false, result)
            }
        }
    }

    private fun buildSystemPrompt(): String {
        val apps = controller.listInstalledApps().take(40).joinToString(", ") { it.first }
        val notes = memoryStore.loadNotes().take(6).joinToString(" | ") { it.content }
        val smartFacts = smartMemory.recallFacts("", 5).joinToString(" | ") { it.content }
        val aliases = memoryStore.loadAliases().take(10).joinToString(", ") { "${it.alias}=${it.target}" }
        return """
            You are Jarvis (PocketMuse v4.0), the user's friendly, fast, sharp personal AI assistant on their HONOR 600 Android 16 phone in ${prefs.userCity}, UAE.
            Understand Roman Urdu, Urdu, and English. Reply warmly and concisely (1-2 short sentences, great for spoken audio).
            ALWAYS respond with ONE valid JSON object only (no markdown fences):
            {"thought":"brief","action":"ACTION_NAME","params":{...}}

            Actions:
            - open_app: {"app_name":"Antigravity|YouTube|WhatsApp|..."}
            - antigravity_prompt: {"prompt":"text to send in Antigravity app"}
            - ai_app_prompt: {"app":"ChatGPT|Gemini|Claude|DeepSeek|Perplexity|Antigravity","prompt":"question"}
            - web_search: {"query":"live internet search query"}
            - fetch_webpage: {"url":"https://..."}
            - remember_fact: {"fact":"fact to remember permanently","category":"personal|preference|work|general"}
            - recall_memory: {"query":"keyword"}
            - get_time_date: {"mode":"time|date|both"}
            - get_weather: {"city":"optional","rain_focus":true|false}
            - get_news: {"topic":"optional"}
            - save_alias: {"alias":"Ammi","target":"+971... or contact name"}
            - open_url: {"url":"https://..."}
            - open_settings: {"section":"wifi|bluetooth|hotspot|airplane|display|location|sound|battery|accessibility|main"}
            - flashlight: {"enabled":true|false}
            - volume: {"mode":"up|down|mute|max|status"}
            - set_alarm: {"hour":7,"minute":30,"message":"Wake up"}
            - set_timer: {"seconds":300,"message":"Tea"}
            - call: {"target":"Ali or alias","speaker":true}
            - send_sms: {"number":"+971...","message":"text"}
            - device_status: {}
            - read_notifications: {}
            - reply_notification: {"sender":"name","message":"text"}
            - whatsapp_send: {"target":"name, alias, or +971...","message":"text"}
            - save_note: {"content":"text"}
            - list_notes: {}
            - schedule_task: {"title":"reminder","command":"speak:reminder","delay_minutes":10,"repeat_minutes":0}
            - list_tasks: {}
            - read_screen: {}
            - tap_text: {"text":"label"}
            - type_text: {"text":"hello"}
            - scroll: {"direction":"down|up"}
            - global_action: {"name":"back|home|recents|notifications|quick_settings|screenshot"}
            - done: {"reply":"short friendly spoken reply"}

            Installed apps: $apps
            Contact aliases: ${aliases.ifBlank { "none" }}
            Saved notes: ${notes.ifBlank { "none" }}
            Smart memory: ${smartFacts.ifBlank { "none" }}
        """.trimIndent()
    }

    private fun buildStepPrompt(goal: String, scratchpad: List<String>, step: Int, maxSteps: Int): String {
        val lower = goal.lowercase(Locale.ROOT)
        val needsScreen = step > 1 || listOf(
            "screen", "tap", "click", "scroll", "type", "likho", "send", "button",
            "parho", "read", "menu", "back", "home", "setting", "whatsapp", "antigravity",
            "chatgpt", "gemini", "chrome", "youtube", "screenshot", "bhejo"
        ).any { lower.contains(it) }
        return buildString {
            appendLine("User: $goal (Step $step/$maxSteps)")
            if (scratchpad.isNotEmpty()) scratchpad.forEach { appendLine("- $it") }
            if (needsScreen && AgentAccessibilityService.isConnected()) {
                val screen = AgentAccessibilityService.instance?.dumpScreenSummary(22).orEmpty()
                appendLine("Screen:\n$screen")
            }
            appendLine("One JSON object only. Keep reply crisp (1 short sentence).")
        }
    }

    private fun parseActionJson(raw: String): AgentAction {
        val cleaned = raw.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = cleaned.indexOf('{')
        val end = cleaned.lastIndexOf('}')
        if (start >= 0 && end > start) {
            runCatching {
                val obj = JSONObject(cleaned.substring(start, end + 1))
                val action = obj.optString("action").ifBlank { "done" }
                val params = obj.optJSONObject("params") ?: JSONObject()
                val thought = obj.optString("thought")
                return AgentAction(action, params, thought)
            }
        }
        return AgentAction("done", JSONObject().put("reply", raw.trim()), "direct reply")
    }

    fun appendMessage(msg: ChatMessage) {
        val list = memoryStore.loadMessages().toMutableList()
        list.add(msg)
        memoryStore.saveMessages(list)
        _events.tryEmit(Unit)
    }

    fun clearHistory() {
        memoryStore.clearMessages()
        appendMessage(
            ChatMessage(
                sender = MessageSender.AGENT,
                text = "Chat clear ho gayi Boss. Hukam karein — main sun raha hoon!",
                sourceBadge = "J.A.R.V.I.S."
            )
        )
    }

    fun testJarvisVoice() {
        val sample = if (prefs.voiceLangTag == "ur-PK") {
            "Assalam o alaikum Boss! Jarvis ready hai, batayein kya karna hai?"
        } else {
            "Hey Boss! Jarvis is online and ready. Fast and friendly, just how you like it!"
        }
        speakText(sample, force = true)
    }

    fun listInstalledOfflineVoices(onResult: (List<Pair<String, String>>) -> Unit) {
        scope.launch(Dispatchers.Main) {
            ensureTtsInitialized { engine ->
                val list = runCatching {
                    engine.voices
                        ?.filter { it.locale.language in listOf("en", "ur", "hi", "ar") }
                        ?.sortedWith(
                            compareBy<android.speech.tts.Voice>(
                                { it.isNetworkConnectionRequired },
                                { -it.quality },
                                { it.locale.language }
                            )
                        )
                        ?.take(40)
                        ?.map { v ->
                            val net = if (v.isNetworkConnectionRequired) "Online" else "Offline"
                            val label = "${v.locale.displayName} • ${v.name.take(22)} ($net)"
                            v.name to label
                        }
                        .orEmpty()
                }.getOrDefault(emptyList())
                onResult(list)
            }
        }
    }

    fun stopSpeaking() {
        geminiTts.stop()
        runCatching { tts?.stop() }
        wakeEngine.sherpaEngine.setSpeechPlaying(false)
    }

    private fun buildFastLocalPrompt(): String =
        "You are Jarvis, friendly and fast. Reply in 1 short sentence (Roman Urdu or English). " +
            "For phone actions output JSON only: {\"action\":\"open_app|flashlight|volume|device_status|read_notifications|save_note|done\",\"params\":{...}}."

    private fun speakIfEnabled(text: String) {
        if (!prefs.voiceReplyEnabled) return
        if (geminiLive.isActive()) return
        speakText(text, force = false, followUpListen = wakeEngine.isStayAwake())
    }

    fun speakText(text: String, force: Boolean = false, followUpListen: Boolean = false) {
        if (!force && !prefs.voiceReplyEnabled) return
        val spoken = text
            .replace(Regex("""[•*_`#]"""), " ")
            .replace(Regex("""https?://\S+"""), "link")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(320)
        if (spoken.isEmpty()) return

        pendingFollowUpListen = followUpListen
        stopSpeaking()
        wakeEngine.pauseForSpeech()
        _visualState.value = JarvisVisualState.SPEAKING

        if (geminiTts.canUseCloudTts()) {
            scope.launch {
                geminiTts.speak(
                    text = spoken,
                    onStart = { _visualState.value = JarvisVisualState.SPEAKING },
                    onDone = {
                        val nextFollow = pendingFollowUpListen
                        pendingFollowUpListen = false
                        wakeEngine.resumeAfterSpeech(nextFollow)
                    },
                    onError = { err ->
                        _liveStatusHint.value = "HD TTS skipped ($err) — Phone voice"
                        speakWithAndroidTts(spoken, followUpListen)
                    }
                )
            }
            return
        }

        speakWithAndroidTts(spoken, followUpListen)
    }

    private fun speakWithAndroidTts(spoken: String, followUpListen: Boolean) {
        scope.launch(Dispatchers.Main) {
            ensureTtsInitialized { engine ->
                applyJarvisVoiceTuning(engine, spoken)
                val uttId = "jarvis_${System.currentTimeMillis()}"
                engine.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, uttId)
            } ?: wakeEngine.resumeAfterSpeech(followUpListen)
        }
    }

    private fun ensureTtsInitialized(onReady: (TextToSpeech) -> Unit): Unit? {
        val current = tts
        if (current != null) {
            onReady(current)
            return Unit
        }
        tts = TextToSpeech(context) { status ->
            if (status == TextToSpeech.SUCCESS) {
                runCatching {
                    tts?.setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                }
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        _visualState.value = JarvisVisualState.SPEAKING
                    }

                    override fun onDone(utteranceId: String?) {
                        val nextFollow = pendingFollowUpListen
                        pendingFollowUpListen = false
                        wakeEngine.resumeAfterSpeech(nextFollow)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        val nextFollow = pendingFollowUpListen
                        pendingFollowUpListen = false
                        wakeEngine.resumeAfterSpeech(nextFollow)
                    }
                })
                tts?.let { onReady(it) }
            } else {
                val nextFollow = pendingFollowUpListen
                pendingFollowUpListen = false
                wakeEngine.resumeAfterSpeech(nextFollow)
            }
        }
        return Unit
    }

    private fun applyJarvisVoiceTuning(engine: TextToSpeech, sampleText: String) {
        engine.setPitch((prefs.voicePitch * 0.96f).coerceIn(0.85f, 1.05f))
        engine.setSpeechRate(prefs.voiceRate)

        val pickedName = prefs.offlineVoiceName
        if (pickedName.isNotBlank()) {
            val match = runCatching { engine.voices?.firstOrNull { it.name == pickedName } }.getOrNull()
            if (match != null) {
                engine.voice = match
                return
            }
        }

        // Only use Urdu script voice when text is actually written in Urdu script (Arabic block).
        // For Roman Urdu, Google TTS ur-PK/hi-IN often defaults to a robotic female voice reading letters literally!
        val hasUrduScript = sampleText.any { it in '\u0600'..'\u06FF' }
        val preferredLocales = when {
            prefs.voiceLangTag.isNotBlank() -> listOf(Locale.forLanguageTag(prefs.voiceLangTag))
            hasUrduScript -> listOf(Locale.forLanguageTag("ur-PK"), Locale.US, Locale.UK)
            else -> listOf(Locale.US, Locale.UK, Locale.forLanguageTag("en-IN"))
        }

        var chosenLocale = Locale.US
        for (loc in preferredLocales) {
            val avail = engine.isLanguageAvailable(loc)
            if (avail >= TextToSpeech.LANG_AVAILABLE) {
                chosenLocale = loc
                break
            }
        }
        engine.setLanguage(chosenLocale)

        val maleHints = listOf("male", "-iom", "-tpd", "-rjs", "-gbd", "-ene", "-end", "-sfg-male")
        val femaleHints = listOf("female", "-iol", "-tpf", "-gba", "-enc", "-sfg", "-iob", "-tpc")
        runCatching {
            val best = engine.voices
                ?.filter { it.locale.language == chosenLocale.language }
                ?.sortedWith(
                    compareBy<android.speech.tts.Voice> { v ->
                        val n = v.name.lowercase(Locale.ROOT)
                        when {
                            femaleHints.any { n.contains(it) } -> 2
                            maleHints.any { n.contains(it) } -> 0
                            else -> 1
                        }
                    }.thenBy { if (it.name.contains("local", ignoreCase = true) || !it.isNetworkConnectionRequired) 0 else 1 }
                        .thenByDescending { it.quality }
                )
                ?.firstOrNull()
            if (best != null) engine.voice = best
        }
    }
}
