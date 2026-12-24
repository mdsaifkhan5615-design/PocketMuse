package com.pocketmuse.agent.core

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.pocketmuse.agent.PocketMuseApp
import com.pocketmuse.agent.data.AgentAction
import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.data.AuditEntry
import com.pocketmuse.agent.data.MemoryStore
import com.pocketmuse.agent.data.ScorecardStats
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Safe, on-device Self-Improvement Engine (Phase 5):
 * - Minute-by-minute: promotes repeated successful actions into Tier-0 instant shortcuts (<20ms)
 * - Hour-by-hour: tracks time-of-day usage habits locally
 * - Day-by-day: NightlyReflectionWorker runs when charging & idle to tighten shortcuts,
 *   prune stale entries, and build a clear Growth Scorecard (never executes unsafe code).
 */
class SelfImprovementEngine(
    private val context: Context,
    private val prefs: AppPrefs,
    private val memoryStore: MemoryStore,
    private val smartMemory: com.pocketmuse.agent.data.SmartMemoryDb
) {
    fun lookupPromotedShortcut(rawInput: String): AgentAction? {
        if (!prefs.selfImproveEnabled) return null
        val norm = rawInput.trim().lowercase(Locale.ROOT)
        val hit = memoryStore.loadShortcuts().firstOrNull { it.promoted && it.phrase == norm }
            ?: return null
        return runCatching {
            AgentAction(
                type = hit.actionType,
                params = JSONObject(hit.paramsJson),
                thought = "Self-learned shortcut (${hit.hitCount}x)"
            )
        }.getOrNull()
    }

    fun recordExecution(
        input: String,
        action: AgentAction?,
        source: String,
        latencyMs: Long,
        success: Boolean,
        summary: String
    ) {
        memoryStore.appendAudit(
            AuditEntry(
                input = input,
                actionType = action?.type ?: "chat",
                source = source,
                latencyMs = latencyMs,
                success = success,
                summary = summary
            )
        )
        if (!prefs.selfImproveEnabled || !success || action == null) return

        // Promote only safe deterministic actions (never auto-promote risky send_sms/delete/etc.)
        if (action.type in listOf("open_app", "open_settings", "flashlight", "volume", "get_weather", "get_news", "get_time_date", "device_status", "antigravity_prompt", "ai_app_prompt")) {
            memoryStore.recordShortcut(input, action.type, action.params.toString(), autoPromoteAt = 2)
        }
        val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        memoryStore.recordHabit(hour, action.type)
    }

    fun runNightlyReview(): String {
        val shortcuts = memoryStore.loadShortcuts()
        val now = System.currentTimeMillis()
        val twoWeeksMs = 14L * 24L * 60L * 60L * 1000L

        // Promote anything used >=2 times; prune one-off items older than 14 days
        var promotedNow = 0
        val cleaned = shortcuts.filter { s ->
            s.promoted || s.hitCount >= 2 || (now - s.lastUsedAt) < twoWeeksMs
        }.map { s ->
            if (!s.promoted && s.hitCount >= 2) {
                promotedNow++
                s.copy(promoted = true)
            } else s
        }
        memoryStore.persistShortcuts(cleaned)

        val stats = buildScorecard()
        val topHabit = memoryStore.loadHabits().maxByOrNull { it.count }
        val habitMsg = if (topHabit != null && topHabit.count >= 3) {
            "Top habit: ${topHabit.actionKey} ~${topHabit.hourOfDay}:00 (${topHabit.count}x)."
        } else "Habits seekh raha hoon."

        val memCount = smartMemory.countFacts()
        val uiCount = smartMemory.countUiMaps()
        val summary = "Review OK • ${stats.successRatePct}% success • ${stats.avgLatencyMs}ms avg • " +
            "${cleaned.count { it.promoted }} shortcuts (+${promotedNow} new) • $memCount memories • $uiCount UI maps. $habitMsg"
        prefs.lastReviewSummary = summary
        return summary
    }

    /**
     * Daily AI-assisted self-enhancement: uses free online AI (if configured) to analyze recent
     * failed/slow interactions and save 1-2 concrete improvement rules into SmartMemoryDb.
     */
    suspend fun runDailyAiEnhancement(llmRouter: com.pocketmuse.agent.ai.FreeLlmRouter): String {
        val base = runNightlyReview()
        if (!prefs.selfImproveEnabled || !prefs.hasAnyOnlineKey()) return base
        val recent = memoryStore.loadAuditLog().take(20)
        val issues = recent.filter { !it.success || it.latencyMs > 3000L }.take(6)
        if (issues.isEmpty()) return "$base AI Check: zero bottlenecks."

        val logText = issues.joinToString("\n") {
            "- input=\"${it.input.take(50)}\" action=${it.actionType} ok=${it.success} ms=${it.latencyMs} err=\"${it.summary.take(60)}\""
        }
        val sys = "You optimize an Android voice agent. Given failed/slow logs, output 1 short actionable rule or user-preference insight in 1 sentence (Roman Urdu or English)."
        val res = llmRouter.fastChat(sys, "Logs:\n$logText")
        res.onSuccess { r ->
            val insight = r.text.trim()
            if (insight.length in 10..260) {
                smartMemory.rememberFact(insight, category = "self_rule", source = "daily_ai")
                prefs.lastReviewSummary = "$base | AI Rule: ${insight.take(90)}"
            }
        }
        return prefs.lastReviewSummary
    }

    fun buildScorecard(): ScorecardStats {
        val logs = memoryStore.loadAuditLog()
        val total = logs.size
        val ok = logs.count { it.success }
        val rate = if (total > 0) (ok * 100 / total) else 100
        val avgMs = if (total > 0) logs.map { it.latencyMs }.average().toLong() else 0L
        val offline = logs.count {
            it.source.contains("OFFLINE", true) ||
                it.source.contains("LOCAL", true) ||
                it.source.contains("LEARNED", true)
        }
        val offlinePct = if (total > 0) (offline * 100 / total) else 100
        val promoted = memoryStore.loadShortcuts().count { it.promoted }
        val aliases = memoryStore.loadAliases().size
        return ScorecardStats(
            totalCommands = total,
            successRatePct = rate,
            avgLatencyMs = avgMs,
            offlinePct = offlinePct,
            promotedShortcuts = promoted,
            aliasCount = aliases,
            lastReviewSummary = prefs.lastReviewSummary
        )
    }

    fun scheduleNightlyWorker() {
        val constraints = Constraints.Builder()
            .setRequiresCharging(true)
            .setRequiresBatteryNotLow(true)
            .build()
        val req = PeriodicWorkRequestBuilder<NightlyReflectionWorker>(24, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                "pocketmuse_nightly_reflection",
                ExistingPeriodicWorkPolicy.KEEP,
                req
            )
        }
    }
}

class NightlyReflectionWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as? PocketMuseApp ?: return Result.success()
        if (app.prefs.selfImproveEnabled) {
            app.agentEngine.selfImprover.runDailyAiEnhancement(app.agentEngine.llmRouter)
        }
        return Result.success()
    }
}
