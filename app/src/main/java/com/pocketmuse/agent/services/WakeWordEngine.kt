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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Free, zero-API-key continuous wake-word & hands-free voice command loop
 * using Android's built-in SpeechRecognizer (supports online + downloaded offline packs).
 */
class WakeWordEngine(
    private val context: Context,
    private val prefs: AppPrefs,
    private val onCommandCaptured: (String) -> Unit,
    private val onWakePromptNeeded: () -> Unit,
    private val onVisualState: (JarvisVisualState) -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null

    @Volatile
    private var running = false

    @Volatile
    private var pausedForSpeech = false

    @Volatile
    private var awaitingCommand = false

    @Volatile
    private var isListeningNow = false

    private var consecutiveErrors = 0

    private val _audioLevel = MutableStateFlow(0f)
    val audioLevel = _audioLevel.asStateFlow()

    private val restartRunnable = Runnable {
        if (running && !pausedForSpeech) {
            beginListeningSession()
        }
    }

    private val commandTimeoutRunnable = Runnable {
        if (awaitingCommand) {
            awaitingCommand = false
            onVisualState(if (running) JarvisVisualState.WAKE_ARMED else JarvisVisualState.STANDBY)
        }
    }

    fun isRunning(): Boolean = running

    fun start(): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            return false
        }
        running = true
        pausedForSpeech = false
        awaitingCommand = false
        consecutiveErrors = 0
        mainHandler.post {
            onVisualState(JarvisVisualState.WAKE_ARMED)
            beginListeningSession()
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
            mainHandler.removeCallbacks(commandTimeoutRunnable)
            mainHandler.postDelayed(commandTimeoutRunnable, COMMAND_TIMEOUT_MS)
            JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
            onVisualState(JarvisVisualState.COMMAND_LISTEN)
            stopRecognizerQuietly()
            beginListeningSession()
        }
    }

    fun pauseForSpeech() {
        pausedForSpeech = true
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.post {
            _audioLevel.value = 0f
            stopRecognizerQuietly()
        }
    }

    fun resumeAfterSpeech(listenForFollowUp: Boolean = false) {
        if (!running) {
            if (listenForFollowUp) {
                awaitingCommand = true
                pausedForSpeech = false
                mainHandler.postDelayed(commandTimeoutRunnable, COMMAND_TIMEOUT_MS)
                mainHandler.post {
                    onVisualState(JarvisVisualState.COMMAND_LISTEN)
                    beginListeningSession()
                }
            }
            return
        }
        pausedForSpeech = false
        if (listenForFollowUp) {
            awaitingCommand = true
            mainHandler.removeCallbacks(commandTimeoutRunnable)
            mainHandler.postDelayed(commandTimeoutRunnable, COMMAND_TIMEOUT_MS)
            mainHandler.post { onVisualState(JarvisVisualState.COMMAND_LISTEN) }
        } else {
            mainHandler.post { onVisualState(JarvisVisualState.WAKE_ARMED) }
        }
        scheduleRestart(delayMs = 280L)
    }

    fun stop() {
        running = false
        pausedForSpeech = false
        awaitingCommand = false
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(commandTimeoutRunnable)
        mainHandler.post {
            _audioLevel.value = 0f
            stopRecognizerQuietly()
            onVisualState(JarvisVisualState.STANDBY)
        }
    }

    private fun beginListeningSession() {
        if (pausedForSpeech || (!running && !awaitingCommand)) return
        if (isListeningNow) return

        try {
            if (recognizer == null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                    setRecognitionListener(listener)
                }
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 700L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 550L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 200L)
                val lang = prefs.voiceLangTag
                if (lang.isNotBlank()) {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
                } else {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                }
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
            scheduleRestart(700L)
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
        if (running && !pausedForSpeech) {
            mainHandler.postDelayed(restartRunnable, delayMs)
        }
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            consecutiveErrors = 0
        }

        override fun onBeginningOfSpeech() {}

        override fun onRmsChanged(rmsdB: Float) {
            val normalized = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
            _audioLevel.value = normalized
        }

        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            isListeningNow = false
            _audioLevel.value = 0f
        }

        override fun onError(error: Int) {
            isListeningNow = false
            _audioLevel.value = 0f
            if (pausedForSpeech) return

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

            consecutiveErrors = (consecutiveErrors + 1).coerceAtMost(6)
            val delay = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> 80L
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> 1200L
                else -> (250L * consecutiveErrors).coerceAtMost(2000L)
            }
            if (awaitingCommand && (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT)) {
                awaitingCommand = false
                mainHandler.removeCallbacks(commandTimeoutRunnable)
            }
            scheduleRestart(delay)
        }

        override fun onResults(results: Bundle?) {
            isListeningNow = false
            _audioLevel.value = 0f
            consecutiveErrors = 0

            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            val heard = matches.firstOrNull()?.trim().orEmpty()
            if (heard.isEmpty()) {
                scheduleRestart(80L)
                return
            }

            if (awaitingCommand) {
                awaitingCommand = false
                mainHandler.removeCallbacks(commandTimeoutRunnable)
                val clean = stripWakePhrase(heard).ifBlank { heard }
                JarvisSoundFx.playAckChime(prefs.jarvisSfxEnabled)
                onCommandCaptured(clean)
                if (!running) {
                    destroyRecognizer()
                    onVisualState(JarvisVisualState.STANDBY)
                }
                return
            }

            val wakeMatch = matches.firstNotNullOfOrNull { extractAfterWakeWord(it) }
            if (wakeMatch != null) {
                val (commandAfterWake) = wakeMatch
                if (commandAfterWake.isNotBlank()) {
                    JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
                    onCommandCaptured(commandAfterWake)
                } else {
                    JarvisSoundFx.playWakeChime(prefs.jarvisSfxEnabled)
                    pauseForSpeech()
                    onWakePromptNeeded()
                }
                return
            }

            scheduleRestart(80L)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (awaitingCommand || pausedForSpeech) return
            val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
            // Wake immediately on exact bare wake word without waiting for long silence!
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
                return
            }
            if (partials.any { hasWakePhrase(it) }) {
                onVisualState(JarvisVisualState.COMMAND_LISTEN)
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

    private fun hasWakePhrase(text: String): Boolean {
        val lower = text.lowercase(Locale.ROOT)
        return wakePhrases().any { lower.contains(it) }
    }

    private fun extractAfterWakeWord(raw: String): Pair<String, String>? {
        val lower = raw.lowercase(Locale.ROOT).trim()
        // Check longer phrases first ("hey jarvis" before "jarvis")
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

    private fun stripWakePhrase(raw: String): String {
        val extracted = extractAfterWakeWord(raw)
        return extracted?.first ?: raw.trim()
    }

    companion object {
        const val COMMAND_TIMEOUT_MS = 9_000L
        val DEFAULT_WAKE_PHRASES = listOf(
            "hey jarvis",
            "ok jarvis",
            "hello jarvis",
            "sun jarvis",
            "utho jarvis",
            "jarvis",
            "hey muse",
            "muse",
            "جاروس"
        )
    }
}
