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
    private val onWakePromptNeeded: () -> Unit,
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
    private var isListeningNow = false

    @Volatile
    private var usingSherpa = false

    private var consecutiveErrors = 0

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel = _audioLevel.asStateFlow()

    val sherpaEngine = SherpaWakeEngine(
        context = context,
        prefs = prefs,
        onWakeDetected = {
            if (!running || pausedForLive) return@SherpaWakeEngine
            mainHandler.post {
                JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
                onWakePromptNeeded()
            }
        },
        onBargeIn = {
            mainHandler.post { onBargeIn() }
        }
    )

    init {
        scope.launch {
            sherpaEngine.audioLevel.collect { lvl ->
                if (usingSherpa && !pausedForSpeech && !pausedForLive && !awaitingCommand) {
                    _audioLevel.value = lvl
                }
            }
        }
    }

    private val restartRunnable = Runnable {
        if (running && !pausedForSpeech && !pausedForLive) {
            if (usingSherpa) {
                if (awaitingCommand) beginCommandSpeechRecognizer()
                else resumeSherpaMic()
            } else {
                beginCommandSpeechRecognizer()
            }
        }
    }

    private val commandTimeoutRunnable = Runnable {
        if (awaitingCommand) {
            awaitingCommand = false
            stopRecognizerQuietly()
            if (running && !pausedForLive && usingSherpa) {
                resumeSherpaMic()
            }
            onVisualState(if (running) JarvisVisualState.WAKE_ARMED else JarvisVisualState.STANDBY)
        }
    }

    fun isRunning(): Boolean = running

    fun isUsingSherpa(): Boolean = usingSherpa

    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return false

        running = true
        pausedForSpeech = false
        pausedForLive = false
        awaitingCommand = false
        consecutiveErrors = 0

        if (prefs.useSherpaKws && !prefs.sherpaInitInProgress && sherpaEngine.isAvailable()) {
            val started = runCatching { sherpaEngine.start() }.getOrDefault(false)
            if (started) {
                usingSherpa = true
                sherpaEngine.setPausedForExternalMic(false)
                mainHandler.post { onVisualState(JarvisVisualState.WAKE_ARMED) }
                return true
            }
        } else if (prefs.sherpaInitInProgress) {
            // Previous run died natively inside Sherpa-ONNX — auto-disable permanently
            prefs.sherpaInitInProgress = false
            prefs.useSherpaKws = false
            prefs.sherpaDisabledReason = "Sherpa-ONNX auto-disabled after crash — using Safe Voice Mode."
        }

        // Safe SpeechRecognizer wake loop (zero native crash risk!)
        usingSherpa = false
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return false
        mainHandler.post {
            onVisualState(JarvisVisualState.WAKE_ARMED)
            beginCommandSpeechRecognizer()
        }
        return true
    }

    fun triggerManualCommandListen() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        mainHandler.post {
            pausedForSpeech = false
            awaitingCommand = true
            sherpaEngine.setPausedForExternalMic(true)
            mainHandler.removeCallbacks(commandTimeoutRunnable)
            mainHandler.postDelayed(commandTimeoutRunnable, COMMAND_TIMEOUT_MS)
            JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
            onVisualState(JarvisVisualState.COMMAND_LISTEN)
            stopRecognizerQuietly()
            mainHandler.postDelayed({ beginCommandSpeechRecognizer() }, if (usingSherpa) 90L else 0L)
        }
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
        awaitingCommand = false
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

    fun pauseForSpeech() {
        pausedForSpeech = true
        mainHandler.removeCallbacks(restartRunnable)
        if (usingSherpa) {
            // Keep Sherpa running so "Jarvis" barge-in works while speaking!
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

        if (listenForFollowUp) {
            awaitingCommand = true
            sherpaEngine.setPausedForExternalMic(true)
            mainHandler.removeCallbacks(commandTimeoutRunnable)
            mainHandler.postDelayed(commandTimeoutRunnable, COMMAND_TIMEOUT_MS)
            mainHandler.post { onVisualState(JarvisVisualState.COMMAND_LISTEN) }
            scheduleRestart(delayMs = 140L)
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
            scheduleRestart(delayMs = 200L)
        }
    }

    fun stop() {
        running = false
        pausedForSpeech = false
        pausedForLive = false
        awaitingCommand = false
        usingSherpa = false
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        sherpaEngine.stop()
        mainHandler.post {
            _audioLevel.value = 0f
            stopRecognizerQuietly()
            destroyRecognizer()
            onVisualState(JarvisVisualState.STANDBY)
        }
    }

    private fun resumeSherpaMic() {
        stopRecognizerQuietly()
        sherpaEngine.setSpeechPlaying(false)
        sherpaEngine.setPausedForExternalMic(false)
        if (!sherpaEngine.isRunning() && running && !pausedForLive) {
            sherpaEngine.start()
        }
    }

    private fun beginCommandSpeechRecognizer() {
        if (pausedForLive || (!running && !awaitingCommand)) return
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
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 750L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 550L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 200L)
                val lang = prefs.voiceLangTag
                if (lang.isNotBlank()) putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                else putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                if (prefs.preferOfflineSpeech) {
                    putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                }
            }
            isListeningNow = true
            onVisualState(if (awaitingCommand) JarvisVisualState.COMMAND_LISTEN else JarvisVisualState.WAKE_ARMED)
            recognizer?.startListening(intent)
        } catch (_: Throwable) {
            isListeningNow = false
            destroyRecognizer()
            if (usingSherpa) resumeSherpaMic() else scheduleRestart(700L)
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
        if ((running || awaitingCommand) && !pausedForLive) {
            mainHandler.postDelayed(restartRunnable, delayMs)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveErrors = 0
        }

        override fun onBeginningOfSpeech() {}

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
                onVisualState(JarvisVisualState.STANDBY)
                return
            }

            if (error == SpeechRecognizer.ERROR_CLIENT ||
                error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                error == SpeechRecognizer.ERROR_AUDIO
            ) {
                destroyRecognizer()
            }

            if (awaitingCommand) {
                awaitingCommand = false
                mainHandler.removeCallbacks(commandTimeoutRunnable)
                if (usingSherpa && running) {
                    resumeSherpaMic()
                    onVisualState(JarvisVisualState.WAKE_ARMED)
                    return
                }
            }

            consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
            val delay = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 100L
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> 1200L
                else -> (250L * consecutiveErrors).coerceAtMost(2000L)
            }
            if (!usingSherpa) scheduleRestart(delay)
        }

        override fun onResults(results: Bundle?) {
            isListeningNow = false
            _audioLevel.value = 0f
            consecutiveErrors = 0

            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val heard = matches.firstOrNull()?.trim().orEmpty()
            if (heard.isEmpty()) {
                if (usingSherpa && running) {
                    awaitingCommand = false
                    resumeSherpaMic()
                    onVisualState(JarvisVisualState.WAKE_ARMED)
                } else {
                    scheduleRestart(100L)
                }
                return
            }

            if (awaitingCommand) {
                awaitingCommand = false
                mainHandler.removeCallbacks(commandTimeoutRunnable)
                val clean = stripWakePhrase(heard).ifBlank { heard }
                JarvisSoundFx.playAckChime(prefs.jarvisSfxEnabled)
                if (usingSherpa && running) resumeSherpaMic()
                onCommandCaptured(clean)
                if (!running) {
                    destroyRecognizer()
                    onVisualState(JarvisVisualState.STANDBY)
                }
                return
            }

            // Fallback SpeechRecognizer continuous wake detection
            val wakeMatch = matches.firstNotNullOfOrNull { extractAfterWakeWord(it) }
            if (wakeMatch != null) {
                val (commandAfterWake) = wakeMatch
                JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
                if (commandAfterWake.isNotBlank()) {
                    onCommandCaptured(commandAfterWake)
                } else {
                    pauseForSpeech()
                    onWakePromptNeeded()
                }
                return
            }

            scheduleRestart(80L)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (awaitingCommand || pausedForSpeech || pausedForLive || usingSherpa) return
            val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val exactBareHit = partials.any { p ->
                val clean = p.lowercase(Locale.ROOT).trim(' ', ',', '.', '!', '?')
                wakePhrases().any { clean == it }
            }
            if (exactBareHit) {
                isListeningNow = false
                stopRecognizerQuietly()
                JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
                pauseForSpeech()
                onWakePromptNeeded()
            }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    private fun wakePhrases(): List<String> {
        val custom = prefs.wakePhrasesCsv
            .split(",")
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        return if (custom.isNotEmpty()) custom else DEFAULT_WAKE_PHRASES
    }

    private fun extractAfterWakeWord(raw: String): Pair<String, String>? {
        val lower = raw.lowercase(Locale.ROOT).trim()
        val phrases = wakePhrases().sortedByDescending { it.length }
        for (p in phrases) {
            val idx = lower.indexOf(p)
            if (idx >= 0) {
                val after = raw.substring((idx + p.length).coerceAtMost(raw.length))
                    .trim(' ', ',', '.', '!', '?')
                return after to p
            }
        }
        return null
    }

    private fun stripWakePhrase(raw: String): String =
        extractAfterWakeWord(raw)?.first ?: raw.trim()

    companion object {
        const val COMMAND_TIMEOUT_MS = 9_000L
        val DEFAULT_WAKE_PHRASES = listOf(
            "hey jarvis",
            "okay jarvis",
            "ok jarvis",
            "hello jarvis",
            "sun jarvis",
            "utho jarvis",
            "jarvice",
            "jarvis",
            "hey muse",
            "muse",
            "جاروس"
        )
    }
}
