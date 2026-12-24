package com.pocketmuse.agent.services

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.pocketmuse.agent.core.JarvisSoundFx
import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.ui.JarvisVisualState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * Hybrid J.A.R.V.I.S. Wake-Word Engine:
 * - PRIMARY: Offline Sherpa-ONNX Zipformer KWS + Silero VAD v5 (zero beep, <100ms wake, barge-in)
 * - COMMAND CAPTURE: Fast one-shot SpeechRecognizer (or Gemini Live full-duplex WebSocket)
 * - FALLBACK: Continuous SpeechRecognizer loop if Sherpa-ONNX is disabled/unavailable
 */
class WakeWordEngine(
    private val context: Context,
    private val prefs: AppPrefs,
    private val onCommandCaptured: (String) -> Unit,
    private val onWakePromptNeeded: (wakePcm: ShortArray?) -> Unit,
    private val onUnclearSpeech: () -> Unit = {},
    private val onBargeIn: () -> Unit = {},
    private val onVisualState: (JarvisVisualState) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var running = false

    @Volatile
    private var pausedForSpeech = false

    @Volatile
    private var pausedForLive = false

    @Volatile
    private var awaitingCommand = false

    @Volatile
    private var stayAwakeSession = false

    @Volatile
    private var speechHeardThisTurn = false

    @Volatile
    private var isListeningNow = false

    @Volatile
    private var usingSherpa = false

    @Volatile
    var isAppForeground: Boolean = true

    @Volatile
    private var followUpUntilMs: Long = 0L

    @Volatile
    private var pausedForVoiceCheck = false

    private var consecutiveErrors = 0

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel = _audioLevel.asStateFlow()

    private val _statusHint = MutableStateFlow("")
    val statusHint = _statusHint.asStateFlow()

    @Volatile
    private var forceDefaultLangFallback = false

    val sherpaEngine = SherpaWakeEngine(
        context = context,
        prefs = prefs,
        onWakeDetected = { _, wakePcm ->
            if (!running || pausedForLive) return@SherpaWakeEngine
            mainHandler.post {
                onWakePromptNeeded(wakePcm)
            }
        },
        onBargeIn = {
            mainHandler.post { onBargeIn() }
        }
    )

    init {
        scope.launch {
            sherpaEngine.audioLevel.collect { lvl ->
                if (usingSherpa && !pausedForSpeech && !pausedForLive && !awaitingCommand && !pausedForVoiceCheck) {
                    _audioLevel.value = lvl
                }
            }
        }
    }

    private val restartRunnable = Runnable {
        if (running && !pausedForSpeech && !pausedForLive && !pausedForVoiceCheck) {
            if (usingSherpa) {
                if (awaitingCommand || stayAwakeSession) beginCommandSpeechRecognizer()
                else resumeSherpaMic()
            } else {
                beginCommandSpeechRecognizer()
            }
        }
    }

    private val commandTimeoutRunnable = Runnable {
        // NEVER auto-sleep while user is in an active stay-awake session!
        if (stayAwakeSession) return@Runnable
        if (awaitingCommand) {
            awaitingCommand = false
            stopRecognizerQuietly()
            if (running && !pausedForLive && !pausedForVoiceCheck && usingSherpa) {
                resumeSherpaMic()
            }
            _statusHint.value = "SLEEPING — bolein \"Jarvis\""
            onVisualState(if (running) JarvisVisualState.WAKE_ARMED else JarvisVisualState.STANDBY)
        }
    }

    fun isRunning(): Boolean = running

    fun isUsingSherpa(): Boolean = usingSherpa

    fun isStayAwake(): Boolean = stayAwakeSession

    fun enterAwakeSession() {
        stayAwakeSession = true
        awaitingCommand = true
        pausedForSpeech = false
        pausedForLive = false
        speechHeardThisTurn = false
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        sherpaEngine.setPausedForExternalMic(true)
        mainHandler.post {
            _statusHint.value = "AWAKE — bolen Boss (\"sleep\" par soyega)"
            onVisualState(JarvisVisualState.COMMAND_LISTEN)
            stopRecognizerQuietly()
            mainHandler.postDelayed({ beginCommandSpeechRecognizer() }, if (usingSherpa) 90L else 50L)
        }
    }

    fun enterSleepMode() {
        stayAwakeSession = false
        awaitingCommand = false
        speechHeardThisTurn = false
        followUpUntilMs = 0L
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        mainHandler.post {
            _statusHint.value = if (running) "SLEEPING — sirf aapka \"Jarvis\" sunega" else "Standby"
            stopRecognizerQuietly()
            if (running && !pausedForLive && !pausedForVoiceCheck) {
                if (usingSherpa) resumeSherpaMic()
                else scheduleRestart(240L)
                onVisualState(JarvisVisualState.WAKE_ARMED)
            } else {
                onVisualState(JarvisVisualState.STANDBY)
            }
        }
    }

    fun pauseForVoiceCheck() {
        pausedForVoiceCheck = true
        mainHandler.removeCallbacks(restartRunnable)
        sherpaEngine.setPausedForExternalMic(true)
        mainHandler.post {
            _audioLevel.value = 0f
            stopRecognizerQuietly()
        }
    }

    fun resumeAfterVoiceCheck() {
        pausedForVoiceCheck = false
        if (pausedForLive || pausedForSpeech) return
        if (running) {
            if (usingSherpa) {
                resumeSherpaMic()
                mainHandler.post { onVisualState(JarvisVisualState.WAKE_ARMED) }
            } else {
                scheduleRestart(220L)
            }
        } else {
            mainHandler.post { onVisualState(JarvisVisualState.STANDBY) }
        }
    }

    fun extendFollowUpWindow(durationMs: Long = FOLLOW_UP_WINDOW_MS) {
        followUpUntilMs = System.currentTimeMillis() + durationMs
    }

    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            _statusHint.value = "Mic permission missing!"
            return false
        }

        running = true
        pausedForSpeech = false
        pausedForLive = false
        awaitingCommand = false
        consecutiveErrors = 0
        forceDefaultLangFallback = false

        if (prefs.useSherpaKws && !prefs.sherpaInitInProgress && sherpaEngine.isAvailable()) {
            val started = runCatching { sherpaEngine.start() }.getOrDefault(false)
            if (started) {
                usingSherpa = true
                sherpaEngine.setPausedForExternalMic(false)
                mainHandler.post { onVisualState(JarvisVisualState.WAKE_ARMED) }
                return true
            }
        } else if (prefs.sherpaInitInProgress) {
            prefs.sherpaInitInProgress = false
            prefs.useSherpaKws = false
            prefs.sherpaDisabledReason = "Sherpa-ONNX auto-disabled after crash — using Safe Voice Mode."
        }

        usingSherpa = false
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            _statusHint.value = "No SpeechRecognizer installed on phone!"
            return false
        }
        mainHandler.post {
            _statusHint.value = "Mic armed — bolein \"Jarvis\" ya Talk dabayein"
            onVisualState(JarvisVisualState.WAKE_ARMED)
            beginCommandSpeechRecognizer()
        }
        return true
    }

    fun triggerManualCommandListen() {
        enterAwakeSession()
    }

    fun pauseForLiveSession() {
        pausedForLive = true
        awaitingCommand = false
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        sherpaEngine.setPausedForExternalMic(true)
        mainHandler.post {
            _audioLevel.value = 0f
            stopRecognizerQuietly()
        }
    }

    fun resumeAfterLiveSession() {
        pausedForLive = false
        pausedForSpeech = false
        awaitingCommand = stayAwakeSession
        if (stayAwakeSession) {
            sherpaEngine.setPausedForExternalMic(true)
            mainHandler.post {
                _statusHint.value = "AWAKE — bolen Boss (\"sleep\" par soyega)"
                onVisualState(JarvisVisualState.COMMAND_LISTEN)
            }
            scheduleRestart(220L)
            return
        }
        if (running) {
            if (usingSherpa) {
                resumeSherpaMic()
                mainHandler.post { onVisualState(JarvisVisualState.WAKE_ARMED) }
            } else {
                scheduleRestart(250L)
            }
        } else {
            mainHandler.post { onVisualState(JarvisVisualState.STANDBY) }
        }
    }

    fun pauseForSpeech() {
        pausedForSpeech = true
        mainHandler.removeCallbacks(restartRunnable)
        if (usingSherpa) {
            sherpaEngine.setSpeechPlaying(true)
            sherpaEngine.setPausedForExternalMic(false)
        }
        mainHandler.post {
            _audioLevel.value = 0f
            stopRecognizerQuietly()
        }
    }

    fun resumeAfterSpeech(listenForFollowUp: Boolean = false) {
        if (pausedForLive) return
        sherpaEngine.setSpeechPlaying(false)
        pausedForSpeech = false

        // Stay continuously AWAKE until user explicitly says "sleep"!
        val keepAwake = listenForFollowUp || stayAwakeSession
        if (keepAwake) {
            awaitingCommand = true
            speechHeardThisTurn = false
            sherpaEngine.setPausedForExternalMic(true)
            mainHandler.removeCallbacks(commandTimeoutRunnable)
            if (!stayAwakeSession) {
                mainHandler.postDelayed(commandTimeoutRunnable, COMMAND_TIMEOUT_MS)
            }
            mainHandler.post {
                _statusHint.value = if (stayAwakeSession) {
                    "AWAKE — bolen Boss (\"sleep\" par soyega)"
                } else {
                    "Sun raha hoon Boss..."
                }
                onVisualState(JarvisVisualState.COMMAND_LISTEN)
            }
            scheduleRestart(delayMs = 180L)
            return
        }

        awaitingCommand = false
        if (!running) {
            mainHandler.post { onVisualState(JarvisVisualState.STANDBY) }
            return
        }

        mainHandler.post { onVisualState(JarvisVisualState.WAKE_ARMED) }
        if (usingSherpa) {
            resumeSherpaMic()
        } else {
            scheduleRestart(delayMs = 240L)
        }
    }

    fun stop() {
        running = false
        stayAwakeSession = false
        pausedForSpeech = false
        pausedForLive = false
        pausedForVoiceCheck = false
        awaitingCommand = false
        speechHeardThisTurn = false
        usingSherpa = false
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        sherpaEngine.stop()
        mainHandler.post {
            _audioLevel.value = 0f
            _statusHint.value = ""
            stopRecognizerQuietly()
            destroyRecognizer()
            onVisualState(JarvisVisualState.STANDBY)
        }
    }

    private fun resumeSherpaMic() {
        stopRecognizerQuietly()
        sherpaEngine.setSpeechPlaying(false)
        sherpaEngine.setPausedForExternalMic(false)
        if (!sherpaEngine.isRunning() && running && !pausedForLive && !pausedForVoiceCheck) {
            sherpaEngine.start()
        }
    }

    private fun beginCommandSpeechRecognizer() {
        if (pausedForLive || pausedForVoiceCheck || (!running && !awaitingCommand)) return
        if (pausedForSpeech && !awaitingCommand) return
        if (isListeningNow) return

        try {
            if (usingSherpa) sherpaEngine.setPausedForExternalMic(true)
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                    setRecognitionListener(listener)
                }
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                // Siri-speed silence cutoff: respond ~0.6s after user stops talking instead of waiting 1.6s!
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 600L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 450L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 300L)
                val lang = if (forceDefaultLangFallback) "en-US" else prefs.voiceLangTag
                if (lang.isNotBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                else putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                if (prefs.preferOfflineSpeech && !forceDefaultLangFallback) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }
            isListeningNow = true
            onVisualState(if (awaitingCommand) JarvisVisualState.COMMAND_LISTEN else JarvisVisualState.WAKE_ARMED)
            recognizer?.startListening(intent)
        } catch (t: Throwable) {
            isListeningNow = false
            _statusHint.value = "Mic error: ${t.message ?: "restart"}"
            destroyRecognizer()
            if (usingSherpa) resumeSherpaMic() else scheduleRestart(900L)
        }
    }

    private fun stopRecognizerQuietly() {
        isListeningNow = false
        runCatching { recognizer?.cancel() }
    }

    private fun destroyRecognizer() {
        isListeningNow = false
        runCatching { recognizer?.destroy() }
        recognizer = null
    }

    private fun scheduleRestart(delayMs: Long) {
        mainHandler.removeCallbacks(restartRunnable)
        if ((running || awaitingCommand) && !pausedForLive && !pausedForVoiceCheck) {
            mainHandler.postDelayed(restartRunnable, delayMs)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveErrors = 0
            if (awaitingCommand) _statusHint.value = "Listening... bolen Boss!"
        }

        override fun onBeginningOfSpeech() {
            speechHeardThisTurn = true
            _statusHint.value = "Sun raha hoon..."
        }

        override fun onRmsChanged(rmsdB: Float) {
            _audioLevel.value = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            isListeningNow = false
            _audioLevel.value = 0f
        }

        override fun onError(error: Int) {
            isListeningNow = false
            _audioLevel.value = 0f
            if (pausedForLive) return

            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                running = false
                stayAwakeSession = false
                _statusHint.value = "Mic permission denied!"
                onVisualState(JarvisVisualState.STANDBY)
                return
            }

            // Auto-recover if selected language pack (e.g. ur-PK) is missing on phone!
            if (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED
            ) {
                forceDefaultLangFallback = true
                _statusHint.value = "Language pack missing — switching to English mic"
                destroyRecognizer()
                scheduleRestart(350L)
                return
            }

            if (error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                error == SpeechRecognizer.ERROR_AUDIO
            ) {
                destroyRecognizer()
            }

            val errLabel = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH -> ""
                SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> ""
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech net error — check internet"
                SpeechRecognizer.ERROR_AUDIO -> "Audio error (mic busy?)"
                SpeechRecognizer.ERROR_SERVER -> "Google Speech server error"
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Mic restarting..."
                else -> "Speech error $error"
            }
            if (errLabel.isNotEmpty()) _statusHint.value = errLabel

            if (stayAwakeSession) {
                // Stay AWAKE quietly until user says "sleep"!
                val actuallySpoke = speechHeardThisTurn
                speechHeardThisTurn = false
                if (actuallySpoke && error == SpeechRecognizer.ERROR_NO_MATCH) {
                    _statusHint.value = "Saaf samajh nahi aaya — dobara bolein Boss!"
                    onUnclearSpeech()
                    return
                }
                awaitingCommand = true
                scheduleRestart(220L)
                return
            }

            if (awaitingCommand) {
                awaitingCommand = false
                speechHeardThisTurn = false
                mainHandler.removeCallbacks(commandTimeoutRunnable)
                if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    _statusHint.value = "Saaf samajh nahi aaya — dobara bolein Boss!"
                    onUnclearSpeech()
                    return
                }
                if (usingSherpa && running) {
                    resumeSherpaMic()
                    onVisualState(JarvisVisualState.WAKE_ARMED)
                    return
                }
            }

            consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
            val delay = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 180L
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> 1500L
                else -> (350L * consecutiveErrors).coerceAtMost(2200L)
            }
            if (!usingSherpa) scheduleRestart(delay)
        }

        override fun onResults(results: Bundle?) {
            isListeningNow = false
            _audioLevel.value = 0f
            consecutiveErrors = 0
            speechHeardThisTurn = false

            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val heard = matches.firstOrNull()?.trim().orEmpty()
            if (heard.isEmpty()) {
                if (stayAwakeSession) {
                    scheduleRestart(180L)
                } else if (usingSherpa && running) {
                    awaitingCommand = false
                    resumeSherpaMic()
                    onVisualState(JarvisVisualState.WAKE_ARMED)
                } else {
                    scheduleRestart(180L)
                }
                return
            }

            if (awaitingCommand || stayAwakeSession) {
                if (!stayAwakeSession) awaitingCommand = false
                mainHandler.removeCallbacks(commandTimeoutRunnable)
                val clean = stripWakePhrase(heard).ifBlank { heard }
                _statusHint.value = "Heard: \"$clean\""
                JarvisSoundFx.playAckChime(prefs.jarvisSfxEnabled)
                onCommandCaptured(clean)
                if (!running && !stayAwakeSession) {
                    destroyRecognizer()
                    onVisualState(JarvisVisualState.STANDBY)
                }
                return
            }

            val wakeMatch = matches.firstNotNullOfOrNull { extractAfterWakeWord(it) }
            if (wakeMatch != null) {
                val (commandAfterWake) = wakeMatch
                if (commandAfterWake.isNotBlank()) {
                    // Command came with wake word — AgentEngine checks Voice Match FIRST before executing!
                    _statusHint.value = "Wake detected — verifying..."
                    onCommandCaptured(commandAfterWake)
                } else {
                    // Bare wake word — verify Voice Match FIRST before chiming or entering AWAKE mode!
                    _statusHint.value = "Wake detected — checking voice..."
                    pauseForSpeech()
                    onWakePromptNeeded(null)
                }
                return
            }

            // Strictly ignore background speech when SLEEPING (unless user explicitly opted into directReplyInApp)
            if (prefs.directReplyInApp && isAppForeground && heard.length >= 6) {
                _statusHint.value = "Heard: \"$heard\""
                JarvisSoundFx.playAckChime(prefs.jarvisSfxEnabled)
                onCommandCaptured(heard)
                return
            }

            _statusHint.value = "SLEEPING • Heard: \"${heard.take(24)}\" (say \"Jarvis\")"
            scheduleRestart(180L)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val first = partials.firstOrNull()?.trim().orEmpty()
            if (first.isNotEmpty() && (awaitingCommand || stayAwakeSession)) {
                _statusHint.value = "Hearing: \"${first.take(32)}\""
                return
            }
            if (awaitingCommand || stayAwakeSession || pausedForSpeech || pausedForLive || pausedForVoiceCheck || usingSherpa) return
            // Wake only on clear standalone wake phrases — AgentEngine checks Voice Match FIRST before chiming!
            val bareWakeHit = partials.any { p ->
                val clean = p.lowercase(Locale.ROOT).trim(' ', ',', '.', '!', '?')
                wakePhrases().any { clean == it }
            }
            if (bareWakeHit) {
                isListeningNow = false
                stopRecognizerQuietly()
                _statusHint.value = "Wake detected — checking voice..."
                pauseForSpeech()
                onWakePromptNeeded(null)
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun wakePhrases(): List<String> {
        val custom = prefs.wakePhrasesCsv
            .split(",")
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        return (custom + DEFAULT_WAKE_PHRASES).distinct()
    }

    private fun extractAfterWakeWord(raw: String): Pair<String, String>? {
        val lower = raw.lowercase(Locale.ROOT).trim()
        val phrases = wakePhrases().sortedByDescending { it.length }
        for (p in phrases) {
            val regex = Regex("""(?:^|\s)${Regex.escape(p)}(?:\s|,|\.|\!|\?|$)""")
            val m = regex.find(lower)
            if (m != null) {
                val afterIdx = (m.range.last + 1).coerceAtMost(raw.length)
                val after = raw.substring(afterIdx).trim(' ', ',', '.', '!', '?')
                return after to p
            }
        }
        return null
    }

    private fun stripWakePhrase(raw: String): String =
        extractAfterWakeWord(raw)?.first ?: raw.trim()

    companion object {
        const val COMMAND_TIMEOUT_MS = 10_000L
        const val FOLLOW_UP_WINDOW_MS = 5_000L

        fun isSleepCommand(raw: String): Boolean {
            val clean = raw.lowercase(Locale.ROOT)
                .replace(Regex("""[.,!?]"""), " ")
                .replace(Regex("""\s+"""), " ")
                .trim()
            return clean in SLEEP_PHRASES ||
                SLEEP_PHRASES.any { clean == "jarvis $it" || clean == "hey jarvis $it" }
        }

        private val SLEEP_PHRASES = setOf(
            "sleep",
            "sleep mode",
            "go to sleep",
            "so jao",
            "soja",
            "so ja",
            "bas so jao",
            "ab so jao",
            "good night",
            "goodnight",
            "band ho jao",
            "stop listening",
            "khamosh ho jao",
            "bye jarvis",
            "bye",
            "chup ho jao"
        )

        val DEFAULT_WAKE_PHRASES = listOf(
            "hey jarvis",
            "okay jarvis",
            "ok jarvis",
            "hello jarvis",
            "sun jarvis",
            "utho jarvis",
            "jarvice",
            "jarvish",
            "jarves",
            "jarviss",
            "javis",
            "jarvis",
            "جاروس",
            "جارویس",
            "जार्विस"
        )
    }
}
