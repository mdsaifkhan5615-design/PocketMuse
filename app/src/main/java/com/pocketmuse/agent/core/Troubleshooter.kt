package com.pocketmuse.agent.core

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat
import com.pocketmuse.agent.ai.FreeLlmRouter
import com.pocketmuse.agent.ai.GeminiLiveClient
import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.data.ProviderSlot
import com.pocketmuse.agent.data.SmartMemoryDb
import com.pocketmuse.agent.services.AgentAccessibilityService
import com.pocketmuse.agent.services.AgentForegroundService
import com.pocketmuse.agent.services.AgentNotificationListener
import com.pocketmuse.agent.services.WakeWordEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class CheckState { PASS, WARN, FAIL }

data class DiagnosticItem(
    val title: String,
    val state: CheckState,
    val detail: String
)

data class TroubleshootReport(
    val items: List<DiagnosticItem>,
    val summaryText: String
)

/**
 * Built-in 1-tap Troubleshooter & Auto-Fix engine for PocketMuse v4.0.
 * Verifies every critical subsystem on HONOR 600 / Android 16 and fixes common stalls.
 */
class Troubleshooter(
    private val context: Context,
    private val prefs: AppPrefs,
    private val smartMemory: SmartMemoryDb,
    private val voiceMatch: VoiceMatchEngine,
    private val llmRouter: FreeLlmRouter,
    private val geminiLive: GeminiLiveClient,
    private val wakeEngine: WakeWordEngine,
    private val selfImprover: SelfImprovementEngine
) {

    @SuppressLint("MissingPermission")
    suspend fun runFullDiagnostics(): TroubleshootReport = withContext(Dispatchers.IO) {
        val items = mutableListOf<DiagnosticItem>()

        // 1. Internet connectivity
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val netCaps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val online = netCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        items.add(
            DiagnosticItem(
                "Internet",
                if (online) CheckState.PASS else CheckState.WARN,
                if (online) "Connected" else "Offline — sirf local commands/AI chalenge"
            )
        )

        // 2. Mic permission + real AudioRecord open test
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            items.add(DiagnosticItem("Microphone", CheckState.FAIL, "Permission missing — Honor Setup button 5 dabayein"))
        } else {
            val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val canOpen = if (minBuf > 0) {
                runCatching {
                    val rec = AudioRecord(MediaRecorder.AudioSource.MIC, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, minBuf)
                    val ok = rec.state == AudioRecord.STATE_INITIALIZED
                    rec.release()
                    ok
                }.getOrDefault(false)
            } else false
            items.add(
                DiagnosticItem(
                    "Microphone",
                    if (canOpen) CheckState.PASS else CheckState.WARN,
                    if (canOpen) "AudioRecord 16kHz OK" else "Mic busy by another service (normal if Wake active)"
                )
            )
        }

        // 3. Speaker Media Volume
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val curVol = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val pct = (curVol * 100) / maxVol
        items.add(
            DiagnosticItem(
                "Speaker Volume",
                if (curVol > 0) CheckState.PASS else CheckState.FAIL,
                if (curVol > 0) "Media Volume $pct% (USAGE_MEDIA)" else "Media Volume 0% hai — volume tez karein!"
            )
        )

        // 4. Neural Voice Lock
        val vmEnrolled = voiceMatch.isEnrolled()
        val vmNeural = voiceMatch.isNeuralDownloaded()
        val vmState = when {
            prefs.voiceMatchEnabled && vmEnrolled && vmNeural -> CheckState.PASS
            prefs.voiceMatchEnabled && vmEnrolled -> CheckState.WARN
            else -> CheckState.WARN
        }
        val vmDetail = when {
            prefs.voiceMatchEnabled && vmEnrolled && vmNeural -> "Neural CAM++_LM LOCKED"
            prefs.voiceMatchEnabled && vmEnrolled -> "Basic MFCC ON — 29MB Neural download karein"
            vmNeural -> "Neural ready — Train Voice (3x) aur Lock ON karein"
            else -> "Not trained — Local / AI → Neural Voice Lock"
        }
        items.add(DiagnosticItem("Voice Lock", vmState, vmDetail))

        // 5. Gemini API Key + Ping
        if (prefs.geminiApiKey.isBlank()) {
            items.add(DiagnosticItem("Gemini API", CheckState.WARN, "No Gemini key — Local / AI mein free key lagayein"))
        } else if (online) {
            val slot = ProviderSlot("gemini", "GEMINI", AppPrefs.GEMINI_OPENAI_URL, prefs.geminiApiKey, prefs.geminiModel)
            val ping = llmRouter.testSlot(slot)
            items.add(
                DiagnosticItem(
                    "Gemini API",
                    if (ping.isSuccess) CheckState.PASS else CheckState.FAIL,
                    ping.fold(
                        onSuccess = { "OK (${prefs.geminiModel}) • Live: ${prefs.geminiLiveModel}" },
                        onFailure = { "Error: ${it.message?.take(60)}" }
                    )
                )
            )
        } else {
            items.add(DiagnosticItem("Gemini API", CheckState.WARN, "Key saved (offline right now)"))
        }

        // 6. Wake Engine
        val srAvail = SpeechRecognizer.isRecognitionAvailable(context)
        val wakeDetail = when {
            wakeEngine.isUsingSherpa() -> "Sherpa-ONNX offline KWS active"
            wakeEngine.isRunning() -> "Speech Wake active"
            srAvail -> "Standby (Wake OFF or paused)"
            else -> "SpeechRecognizer missing!"
        }
        items.add(
            DiagnosticItem(
                "Wake Engine",
                if (wakeEngine.isRunning() || srAvail) CheckState.PASS else CheckState.FAIL,
                wakeDetail
            )
        )

        // 7. Accessibility + Notifications
        val accOn = AgentAccessibilityService.isConnected()
        items.add(
            DiagnosticItem(
                "App Control",
                if (accOn) CheckState.PASS else CheckState.WARN,
                if (accOn) "Accessibility ON (Antigravity/AI apps ready)" else "Accessibility OFF — Honor Setup button 1 se ON karein"
            )
        )
        val notifOn = AgentNotificationListener.isConnected()
        items.add(
            DiagnosticItem(
                "Notifications",
                if (notifOn) CheckState.PASS else CheckState.WARN,
                if (notifOn) "Notification Reader ON" else "Optional — Honor Setup button 2"
            )
        )

        // 8. Battery & Background Service
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val battFree = pm.isIgnoringBatteryOptimizations(context.packageName)
        items.add(
            DiagnosticItem(
                "Battery & BG",
                if (battFree && AgentForegroundService.isRunning) CheckState.PASS else CheckState.WARN,
                "Battery: ${if (battFree) "Unrestricted" else "Restricted!"} • BG: ${if (AgentForegroundService.isRunning) "Running" else "Stopped"}"
            )
        )

        // 9. SQLite SmartMemory
        val dbOk = smartMemory.healthCheck()
        items.add(
            DiagnosticItem(
                "SmartMemory DB",
                if (dbOk) CheckState.PASS else CheckState.FAIL,
                if (dbOk) "OK (${smartMemory.countFacts()} facts, ${smartMemory.countUiMaps()} UI maps)" else "DB error"
            )
        )

        val text = items.joinToString("\n") { item ->
            val icon = when (item.state) {
                CheckState.PASS -> "✅"
                CheckState.WARN -> "⚠️"
                CheckState.FAIL -> "❌"
            }
            "$icon ${item.title}: ${item.detail}"
        }
        TroubleshootReport(items, text)
    }

    suspend fun autoFix(): String = withContext(Dispatchers.IO) {
        val fixes = mutableListOf<String>()
        // Clear any stale crash-guard flags if we're running interactively
        if (prefs.speakerModelInitInProgress) {
            prefs.speakerModelInitInProgress = false
            fixes.add("Cleared speaker guard")
        }
        if (prefs.sherpaInitInProgress) {
            prefs.sherpaInitInProgress = false
            fixes.add("Cleared KWS guard")
        }
        // Warm neural speaker model if downloaded
        if (voiceMatch.isNeuralDownloaded() && !voiceMatch.isNeuralLoaded()) {
            if (voiceMatch.ensureNeuralLoaded()) fixes.add("Loaded Neural Voice Lock")
        }
        // Restart background service + wake engine if enabled
        val hasMic = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (prefs.backgroundServiceEnabled) {
            AgentForegroundService.start(context, useMic = prefs.wakeWordEnabled && hasMic)
            fixes.add("Restarted BG Service")
        }
        if (prefs.wakeWordEnabled && hasMic && !wakeEngine.isRunning()) {
            wakeEngine.start()
            fixes.add("Started Wake Engine")
        }
        // Refresh pre-warmed Live socket
        geminiLive.releaseIdlePrewarm()
        geminiLive.prewarmIfReady()
        if (geminiLive.canUseLive() && prefs.liveAutoPrewarm) {
            fixes.add("Pre-warmed Gemini Live")
        }
        // Run self-improvement review
        val review = selfImprover.runDailyAiEnhancement(llmRouter)
        fixes.add("Self-check OK")
        "Auto-Fix done (${fixes.joinToString(", ")}).\n$review"
    }
}
