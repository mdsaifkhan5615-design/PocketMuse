package com.pocketmuse.agent.core

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.pocketmuse.agent.ai.EmbeddedLocalLlm
import com.pocketmuse.agent.ai.FreeLlmRouter
import com.pocketmuse.agent.ai.LocalCommandEngine
import com.pocketmuse.agent.data.AgentAction
import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.data.BrainMode
import com.pocketmuse.agent.data.ChatMessage
import com.pocketmuse.agent.data.MemoryStore
import com.pocketmuse.agent.data.MessageSender
import com.pocketmuse.agent.data.PendingApproval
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
    val controller = DeviceController(context, memoryStore, taskScheduler)
    val llmRouter = FreeLlmRouter(prefs)
    val embeddedLlm = EmbeddedLocalLlm(context, prefs)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingApprovals = ConcurrentHashMap<String, PendingApproval>()

    private val _events = MutableSharedFlow<Unit>(extraBufferCapacity = 32)
    val events = _events.asSharedFlow()

    private val _visualState = MutableStateFlow(JarvisVisualState.STANDBY)
    val visualState = _visualState.asStateFlow()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var pendingFollowUpListen = false

    val wakeEngine: WakeWordEngine = WakeWordEngine(
        context = context,
        prefs = prefs,
        onCommandCaptured = { spoken ->
            submitUserMessage(spoken, fromBackground = true)
        },
        onWakePromptNeeded = {
            val greet = listOf("Yes Boss, hukam karein?", "Ji sir, sun raha hoon.", "Online and ready, sir.").random()
            _visualState.value = JarvisVisualState.SPEAKING
            speakText(greet, force = true, followUpListen = true)
        },
        onVisualState = { st ->
            _visualState.value = st
        }
    )

    init {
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

    fun submitUserMessage(text: String, fromBackground: Boolean = false) {
        val clean = text.trim()
        if (clean.isEmpty()) return

        appendMessage(ChatMessage(sender = MessageSender.USER, text = clean))
        scope.launch {
            runGoal(clean, fromBackground)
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
                AgentForegroundService.postAlert(context, "PocketMuse Reminder", msg)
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

    private suspend fun runGoal(userGoal: String, fromBackground: Boolean) {
        // Phase 1: Try instant zero-cost offline command parser first in AUTO / OFFLINE_ONLY / LOCAL_LLM modes
        if (prefs.brainMode != BrainMode.ONLINE_ONLY) {
            val quick = LocalCommandEngine.parse(userGoal)
            if (quick != null) {
                if (quick.type == "done") {
                    val reply = quick.params.optString("reply")
                    appendMessage(ChatMessage(sender = MessageSender.AGENT, text = reply, sourceBadge = "OFFLINE"))
                    speakIfEnabled(reply)
                    return
                }
                if (prefs.safetyGateEnabled && DeviceController.requiresApproval(quick)) {
                    requestApproval(quick, userGoal, 0, "OFFLINE", fromBackground)
                    return
                }
                val result = controller.execute(quick)
                prefs.lastActiveSource = "OFFLINE"
                appendMessage(ChatMessage(sender = MessageSender.AGENT, text = result, sourceBadge = "OFFLINE"))
                if (fromBackground) AgentForegroundService.postAlert(context, "PocketMuse Task", result)
                speakIfEnabled(result)
                return
            }
        }

        // Phase 2: In OFFLINE_ONLY mode, use built-in LiteRT-LM model if downloaded
        if (prefs.brainMode == BrainMode.OFFLINE_ONLY) {
            if (embeddedLlm.isModelDownloaded()) {
                runLlmLoop(userGoal, maxSteps = 3, fromBackground = fromBackground, lastObservation = null, forceEmbeddedOnly = true)
            } else {
                val msg = "Offline Local AI model abhi download nahi hua, sir.\nLocal / AI tab mein upar 'Download Model' dabayein (~328 MB ek baar) — phir internet ke bina poori AI chat aur control chalega!"
                appendMessage(ChatMessage(sender = MessageSender.AGENT, text = msg, sourceBadge = "OFFLINE"))
                speakIfEnabled(msg)
            }
            return
        }

        // Phase 3: Multi-step Observe → Think → Act loop via Embedded Local AI and/or Free APIs
        runLlmLoop(userGoal, maxSteps = 5, fromBackground = fromBackground, lastObservation = null, forceEmbeddedOnly = false)
    }

    private suspend fun runLlmLoop(
        goal: String,
        maxSteps: Int,
        fromBackground: Boolean,
        lastObservation: String?,
        forceEmbeddedOnly: Boolean = false
    ) {
        _visualState.value = JarvisVisualState.THINKING
        val scratchpad = mutableListOf<String>()
        if (!lastObservation.isNullOrBlank()) {
            scratchpad.add("Previous action result: $lastObservation")
        }

        for (step in 1..maxSteps) {
            val sysPrompt = buildSystemPrompt()
            val userPrompt = buildStepPrompt(goal, scratchpad, step, maxSteps)

            val llmResult = when {
                forceEmbeddedOnly -> embeddedLlm.generate(sysPrompt, userPrompt)
                prefs.brainMode == BrainMode.LOCAL_LLM -> {
                    val emb = if (embeddedLlm.isModelDownloaded()) embeddedLlm.generate(sysPrompt, userPrompt) else null
                    if (emb != null && emb.isSuccess) emb else llmRouter.chat(sysPrompt, userPrompt)
                }
                prefs.brainMode == BrainMode.AUTO -> {
                    // Prefer fast free online API if configured; fallback to built-in offline AI (and vice-versa if offline)
                    val onlineFirst = if (prefs.hasAnyOnlineKey() || prefs.localServerEnabled) {
                        llmRouter.chat(sysPrompt, userPrompt)
                    } else null
                    if (onlineFirst != null && onlineFirst.isSuccess) {
                        onlineFirst
                    } else if (embeddedLlm.isModelDownloaded()) {
                        embeddedLlm.generate(sysPrompt, userPrompt)
                    } else {
                        onlineFirst ?: Result.failure(IllegalStateException("No AI model configured"))
                    }
                }
                else -> llmRouter.chat(sysPrompt, userPrompt)
            }

            if (llmResult.isFailure) {
                val err = llmResult.exceptionOrNull()?.message ?: "connection error"
                val fallback = if (prefs.hasAnyOnlineKey() || prefs.localServerEnabled || embeddedLlm.isModelDownloaded()) {
                    "AI engine abhi unavailable hai ($err). Offline quick commands abhi bhi kaam karenge."
                } else {
                    "Sir, abhi Local AI model downloaded nahi hai aur na free API key set hai. Local / AI tab khol kar Qwen3 model download karein ya free API key add karein."
                }
                appendMessage(ChatMessage(sender = MessageSender.AGENT, text = fallback, sourceBadge = "OFFLINE"))
                speakIfEnabled(fallback)
                return
            }

            val resp = llmResult.getOrThrow()
            val action = parseActionJson(resp.text)

            if (action.type == "done" || action.type == "ask_user") {
                val reply = action.params.optString("reply", action.params.optString("question", resp.text))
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

            // Short settle delay after UI actions so screen updates before next observe
            if (action.type in listOf("open_app", "tap_text", "tap_xy", "scroll", "type_text", "global_action")) {
                delay(650)
            }
        }

        val summary = scratchpad.lastOrNull() ?: "Task complete, sir."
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

        _visualState.value = JarvisVisualState.APPROVAL
        JarvisSoundFx.playAlertChime(prefs.jarvisSfxEnabled)

        appendMessage(
            ChatMessage(
                sender = MessageSender.APPROVAL,
                text = "Approval chahiye (Safety Gate):\n$desc",
                sourceBadge = sourceBadge,
                approvalId = id,
                approvalResolved = false
            )
        )
        speakIfEnabled("Sir, approval chahiye: $desc")
        if (fromBackground) {
            AgentForegroundService.postApprovalAlert(context, id, desc)
        }
    }

    fun resolveApproval(approvalId: String, approved: Boolean) {
        val pending = pendingApprovals.remove(approvalId) ?: return
        val updated = memoryStore.loadMessages().map { m ->
            if (m.approvalId == approvalId) m.copy(approvalResolved = true) else m
        }
        memoryStore.saveMessages(updated)
        _events.tryEmit(Unit)

        if (!approved) {
            appendMessage(
                ChatMessage(
                    sender = MessageSender.SYSTEM,
                    text = "Cancelled by user: ${pending.description}",
                    sourceBadge = "SAFETY"
                )
            )
            return
        }

        scope.launch {
            val result = controller.execute(pending.action)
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
        val notes = memoryStore.loadNotes().take(8).joinToString(" | ") { it.content }
        return """
            You are J.A.R.V.I.S. (PocketMuse), the user's loyal, sharp, calm personal AI assistant running on their HONOR 600 Android 16 phone.
            Address the user respectfully as "Sir" or "Boss". Understand Roman Urdu, Urdu, and English.
            Keep replies short, crisp, and natural for speaking aloud by voice (1-2 short sentences max when chatting).
            ALWAYS respond with ONE valid JSON object only (no markdown fences, no extra text):
            {"thought":"brief reason","action":"ACTION_NAME","params":{...}}

            Available actions:
            - open_app: {"app_name":"YouTube"}
            - open_url: {"url":"https://..."}
            - open_settings: {"section":"wifi|bluetooth|hotspot|airplane|display|location|sound|battery|accessibility|main"}
            - flashlight: {"enabled":true|false}
            - volume: {"mode":"up|down|mute|max|status"}
            - set_alarm: {"hour":7,"minute":30,"message":"Wake up"}
            - set_timer: {"seconds":300,"message":"Tea"}
            - call: {"target":"Ali or number"}
            - send_sms: {"number":"+971...","message":"text"}
            - device_status: {}
            - read_notifications: {}
            - reply_notification: {"sender":"name","message":"text"}
            - save_note: {"content":"text"}
            - list_notes: {}
            - schedule_task: {"title":"reminder text","command":"speak:reminder text or natural command","delay_minutes":10,"repeat_minutes":0}
            - list_tasks: {}
            - read_screen: {}
            - tap_text: {"text":"button label"}
            - tap_xy: {"x":540,"y":1200}
            - type_text: {"text":"hello"}
            - scroll: {"direction":"down|up"}
            - global_action: {"name":"back|home|recents|notifications|quick_settings|screenshot"}
            - done: {"reply":"final answer to user"}

            If the user only asks a question, answer directly using {"thought":"answer","action":"done","params":{"reply":"..."}}.
            Installed apps sample: $apps
            User saved notes: ${notes.ifBlank { "none" }}
        """.trimIndent()
    }

    private fun buildStepPrompt(goal: String, scratchpad: List<String>, step: Int, maxSteps: Int): String {
        val screen = if (AgentAccessibilityService.isConnected()) {
            AgentAccessibilityService.instance?.dumpScreenSummary(25).orEmpty()
        } else {
            "Accessibility OFF (screen tree unavailable)"
        }
        return buildString {
            appendLine("User request: $goal")
            appendLine("Step $step/$maxSteps")
            if (scratchpad.isNotEmpty()) {
                appendLine("History:")
                scratchpad.forEach { appendLine("- $it") }
            }
            appendLine("Current screen:\n$screen")
            appendLine("Respond with ONE JSON action object.")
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
                text = "Memory log cleared, sir. Hukam karein — main sun raha hoon.",
                sourceBadge = "J.A.R.V.I.S."
            )
        )
    }

    fun testJarvisVoice() {
        speakText("Good day Boss. J.A.R.V.I.S. voice systems are online and ready at your command.", force = true)
    }

    private fun speakIfEnabled(text: String) {
        if (!prefs.voiceReplyEnabled) return
        speakText(text, force = false, followUpListen = false)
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
        wakeEngine.pauseForSpeech()
        _visualState.value = JarvisVisualState.SPEAKING

        scope.launch(Dispatchers.Main) {
            val runSpeak = {
                val engine = tts
                if (engine != null) {
                    applyJarvisVoiceTuning(engine)
                    val uttId = "jarvis_${System.currentTimeMillis()}"
                    engine.speak(spoken, TextToSpeech.QUEUE_FLUSH, null, uttId)
                } else {
                    wakeEngine.resumeAfterSpeech(followUpListen)
                }
            }
            if (tts == null) {
                tts = TextToSpeech(context) { status ->
                    if (status == TextToSpeech.SUCCESS) {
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
                        runSpeak()
                    } else {
                        wakeEngine.resumeAfterSpeech(followUpListen)
                    }
                }
            } else {
                runSpeak()
            }
        }
    }

    private fun applyJarvisVoiceTuning(engine: TextToSpeech) {
        val tag = prefs.voiceLangTag
        val desiredLocale = when {
            tag.isNotBlank() -> Locale.forLanguageTag(tag)
            else -> Locale.UK // Classic crisp British JARVIS fallback when auto
        }
        val langResult = engine.setLanguage(desiredLocale)
        if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            engine.setLanguage(Locale.getDefault())
        }
        engine.setPitch(prefs.voicePitch)
        engine.setSpeechRate(prefs.voiceRate)

        // Pick a crisp male / high-quality network-free voice if installed
        runCatching {
            val best = engine.voices
                ?.filter { it.locale.language == engine.voice?.locale?.language }
                ?.sortedByDescending { v ->
                    var score = 0
                    val name = v.name.lowercase(Locale.ROOT)
                    if (!v.isNetworkConnectionRequired) score += 2
                    if (name.contains("male") || name.contains("en-gb-x-rjs") || name.contains("gbd") || name.contains("gbb")) score += 3
                    score
                }
                ?.firstOrNull()
            if (best != null) engine.voice = best
        }
    }
}
