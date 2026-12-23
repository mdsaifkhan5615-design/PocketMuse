package com.pocketmuse.agent.data

import org.json.JSONObject

enum class BrainMode(val label: String, val shortTag: String) {
    AUTO("Auto (Offline + Free APIs)", "AUTO"),
    OFFLINE_ONLY("100% Offline (No Internet)", "OFFLINE"),
    LOCAL_LLM("Local AI Server (Termux/llama.cpp)", "LOCAL LLM"),
    ONLINE_ONLY("Free Online APIs Only", "FREE API");

    companion object {
        fun fromName(name: String?): BrainMode =
            entries.firstOrNull { it.name == name } ?: AUTO
    }
}

enum class MessageSender { USER, AGENT, SYSTEM, APPROVAL }

data class ChatMessage(
    val id: String = System.currentTimeMillis().toString() + "_" + (100..999).random(),
    val sender: MessageSender,
    val text: String,
    val sourceBadge: String = "",
    val timestamp: Long = System.currentTimeMillis(),
    val approvalId: String? = null,
    val approvalResolved: Boolean = false
)

data class ScheduledTask(
    val id: String,
    val title: String,
    val command: String,
    val triggerAtMillis: Long,
    val repeatMinutes: Long = 0L,
    val enabled: Boolean = true,
    val lastRunSummary: String = ""
)

data class NoteItem(
    val id: String,
    val content: String,
    val createdAt: Long = System.currentTimeMillis()
)

data class CapturedNotification(
    val key: String,
    val packageName: String,
    val appLabel: String,
    val title: String,
    val text: String,
    val timestamp: Long,
    val canReply: Boolean
)

data class AgentAction(
    val type: String,
    val params: JSONObject = JSONObject(),
    val thought: String = ""
)

data class PendingApproval(
    val id: String,
    val description: String,
    val action: AgentAction,
    val remainingSteps: Int,
    val originalGoal: String,
    val sourceBadge: String
)

data class ProviderSlot(
    val id: String,
    val displayName: String,
    val endpointUrl: String,
    val apiKey: String,
    val model: String,
    val isLocal: Boolean = false
)

data class ContactAlias(
    val alias: String,
    val target: String
)

data class LearnedShortcut(
    val phrase: String,
    val actionType: String,
    val paramsJson: String,
    val hitCount: Int = 1,
    val promoted: Boolean = false,
    val lastUsedAt: Long = System.currentTimeMillis()
)

data class AuditEntry(
    val timestamp: Long = System.currentTimeMillis(),
    val input: String,
    val actionType: String,
    val source: String,
    val latencyMs: Long,
    val success: Boolean,
    val summary: String
)

data class HabitEntry(
    val hourOfDay: Int,
    val actionKey: String,
    val count: Int = 1
)

data class ScorecardStats(
    val totalCommands: Int,
    val successRatePct: Int,
    val avgLatencyMs: Long,
    val offlinePct: Int,
    val promotedShortcuts: Int,
    val aliasCount: Int,
    val lastReviewSummary: String
)

