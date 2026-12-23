package com.pocketmuse.agent.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

class MemoryStore(context: Context) {

    private val dir: File = File(context.filesDir, "pocketmuse_store").apply { mkdirs() }
    private val notesFile = File(dir, "notes.json")
    private val tasksFile = File(dir, "tasks.json")
    private val messagesFile = File(dir, "chat_history.json")

    @Synchronized
    fun loadNotes(): List<NoteItem> {
        val arr = readArray(notesFile)
        val result = mutableListOf<NoteItem>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            result.add(
                NoteItem(
                    id = obj.optString("id"),
                    content = obj.optString("content"),
                    createdAt = obj.optLong("createdAt")
                )
            )
        }
        return result.sortedByDescending { it.createdAt }
    }

    @Synchronized
    fun addNote(content: String): NoteItem {
        val item = NoteItem(id = UUID.randomUUID().toString(), content = content.trim())
        val list = loadNotes().toMutableList()
        list.add(0, item)
        val arr = JSONArray()
        list.take(200).forEach {
            arr.put(JSONObject().put("id", it.id).put("content", it.content).put("createdAt", it.createdAt))
        }
        writeText(notesFile, arr.toString())
        return item
    }

    @Synchronized
    fun deleteNote(id: String) {
        val list = loadNotes().filterNot { it.id == id }
        val arr = JSONArray()
        list.forEach {
            arr.put(JSONObject().put("id", it.id).put("content", it.content).put("createdAt", it.createdAt))
        }
        writeText(notesFile, arr.toString())
    }

    @Synchronized
    fun loadTasks(): List<ScheduledTask> {
        val arr = readArray(tasksFile)
        val result = mutableListOf<ScheduledTask>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            result.add(
                ScheduledTask(
                    id = obj.optString("id"),
                    title = obj.optString("title"),
                    command = obj.optString("command"),
                    triggerAtMillis = obj.optLong("triggerAtMillis"),
                    repeatMinutes = obj.optLong("repeatMinutes", 0L),
                    enabled = obj.optBoolean("enabled", true),
                    lastRunSummary = obj.optString("lastRunSummary", "")
                )
            )
        }
        return result.sortedBy { it.triggerAtMillis }
    }

    @Synchronized
    fun saveTask(task: ScheduledTask) {
        val list = loadTasks().filterNot { it.id == task.id }.toMutableList()
        list.add(task)
        persistTasks(list)
    }

    @Synchronized
    fun deleteTask(id: String) {
        persistTasks(loadTasks().filterNot { it.id == id })
    }

    @Synchronized
    fun getTask(id: String): ScheduledTask? = loadTasks().firstOrNull { it.id == id }

    private fun persistTasks(list: List<ScheduledTask>) {
        val arr = JSONArray()
        list.take(100).forEach { t ->
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("title", t.title)
                    .put("command", t.command)
                    .put("triggerAtMillis", t.triggerAtMillis)
                    .put("repeatMinutes", t.repeatMinutes)
                    .put("enabled", t.enabled)
                    .put("lastRunSummary", t.lastRunSummary)
            )
        }
        writeText(tasksFile, arr.toString())
    }

    @Synchronized
    fun loadMessages(): List<ChatMessage> {
        val arr = readArray(messagesFile)
        val result = mutableListOf<ChatMessage>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val sender = runCatching { MessageSender.valueOf(obj.optString("sender")) }
                .getOrDefault(MessageSender.AGENT)
            result.add(
                ChatMessage(
                    id = obj.optString("id"),
                    sender = sender,
                    text = obj.optString("text"),
                    sourceBadge = obj.optString("sourceBadge"),
                    timestamp = obj.optLong("timestamp"),
                    approvalId = obj.optString("approvalId").takeIf { it.isNotBlank() },
                    approvalResolved = obj.optBoolean("approvalResolved", false)
                )
            )
        }
        return result
    }

    @Synchronized
    fun saveMessages(messages: List<ChatMessage>) {
        val arr = JSONArray()
        messages.takeLast(120).forEach { m ->
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("sender", m.sender.name)
                    .put("text", m.text)
                    .put("sourceBadge", m.sourceBadge)
                    .put("timestamp", m.timestamp)
                    .put("approvalId", m.approvalId ?: "")
                    .put("approvalResolved", m.approvalResolved)
            )
        }
        writeText(messagesFile, arr.toString())
    }

    private val aliasesFile = File(dir, "aliases.json")
    private val shortcutsFile = File(dir, "shortcuts.json")
    private val auditFile = File(dir, "audit_log.json")
    private val habitsFile = File(dir, "habits.json")

    // --- Contact Aliases (e.g. "ammi" -> "+971..." or contact name) ---
    @Synchronized
    fun loadAliases(): List<ContactAlias> {
        val arr = readArray(aliasesFile)
        val out = mutableListOf<ContactAlias>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val a = o.optString("alias").trim()
            val t = o.optString("target").trim()
            if (a.isNotEmpty() && t.isNotEmpty()) out.add(ContactAlias(a, t))
        }
        return out
    }

    @Synchronized
    fun saveAlias(alias: String, target: String) {
        val key = alias.trim().lowercase()
        val valClean = target.trim()
        if (key.isEmpty() || valClean.isEmpty()) return
        val list = loadAliases().filterNot { it.alias.lowercase() == key }.toMutableList()
        list.add(0, ContactAlias(key, valClean))
        val arr = JSONArray()
        list.take(100).forEach { arr.put(JSONObject().put("alias", it.alias).put("target", it.target)) }
        writeText(aliasesFile, arr.toString())
    }

    @Synchronized
    fun deleteAlias(alias: String) {
        val key = alias.trim().lowercase()
        val list = loadAliases().filterNot { it.alias.lowercase() == key }
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("alias", it.alias).put("target", it.target)) }
        writeText(aliasesFile, arr.toString())
    }

    @Synchronized
    fun resolveAlias(raw: String): String {
        val key = raw.trim().lowercase()
        return loadAliases().firstOrNull { it.alias.lowercase() == key }?.target ?: raw
    }

    // --- Learned Self-Improvement Shortcuts (Auto Tier-0 promotion) ---
    @Synchronized
    fun loadShortcuts(): List<LearnedShortcut> {
        val arr = readArray(shortcutsFile)
        val out = mutableListOf<LearnedShortcut>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                LearnedShortcut(
                    phrase = o.optString("phrase"),
                    actionType = o.optString("actionType"),
                    paramsJson = o.optString("paramsJson", "{}"),
                    hitCount = o.optInt("hitCount", 1),
                    promoted = o.optBoolean("promoted", false),
                    lastUsedAt = o.optLong("lastUsedAt", 0L)
                )
            )
        }
        return out.sortedByDescending { it.hitCount }
    }

    @Synchronized
    fun recordShortcut(phrase: String, actionType: String, paramsJson: String, autoPromoteAt: Int = 2) {
        val norm = phrase.trim().lowercase()
        if (norm.length < 3) return
        val list = loadShortcuts().toMutableList()
        val existingIdx = list.indexOfFirst { it.phrase == norm }
        if (existingIdx >= 0) {
            val cur = list[existingIdx]
            val hits = cur.hitCount + 1
            list[existingIdx] = cur.copy(
                actionType = actionType,
                paramsJson = paramsJson,
                hitCount = hits,
                promoted = cur.promoted || hits >= autoPromoteAt,
                lastUsedAt = System.currentTimeMillis()
            )
        } else {
            list.add(LearnedShortcut(norm, actionType, paramsJson, hitCount = 1, promoted = false))
        }
        persistShortcuts(list)
    }

    @Synchronized
    fun clearShortcuts() = writeText(shortcutsFile, "[]")

    @Synchronized
    fun persistShortcuts(list: List<LearnedShortcut>) {
        val arr = JSONArray()
        list.take(200).forEach { s ->
            arr.put(
                JSONObject()
                    .put("phrase", s.phrase)
                    .put("actionType", s.actionType)
                    .put("paramsJson", s.paramsJson)
                    .put("hitCount", s.hitCount)
                    .put("promoted", s.promoted)
                    .put("lastUsedAt", s.lastUsedAt)
            )
        }
        writeText(shortcutsFile, arr.toString())
    }

    // --- Execution Audit Log ---
    @Synchronized
    fun loadAuditLog(): List<AuditEntry> {
        val arr = readArray(auditFile)
        val out = mutableListOf<AuditEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(
                AuditEntry(
                    timestamp = o.optLong("timestamp"),
                    input = o.optString("input"),
                    actionType = o.optString("actionType"),
                    source = o.optString("source"),
                    latencyMs = o.optLong("latencyMs"),
                    success = o.optBoolean("success", true),
                    summary = o.optString("summary")
                )
            )
        }
        return out
    }

    @Synchronized
    fun appendAudit(entry: AuditEntry) {
        val list = loadAuditLog().toMutableList()
        list.add(0, entry)
        val arr = JSONArray()
        list.take(100).forEach { e ->
            arr.put(
                JSONObject()
                    .put("timestamp", e.timestamp)
                    .put("input", e.input.take(120))
                    .put("actionType", e.actionType)
                    .put("source", e.source)
                    .put("latencyMs", e.latencyMs)
                    .put("success", e.success)
                    .put("summary", e.summary.take(140))
            )
        }
        writeText(auditFile, arr.toString())
    }

    // --- Hour-of-Day Habit Counter ---
    @Synchronized
    fun loadHabits(): List<HabitEntry> {
        val arr = readArray(habitsFile)
        val out = mutableListOf<HabitEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(HabitEntry(o.optInt("hour"), o.optString("key"), o.optInt("count", 1)))
        }
        return out
    }

    @Synchronized
    fun recordHabit(hourOfDay: Int, actionKey: String) {
        if (actionKey.isBlank()) return
        val list = loadHabits().toMutableList()
        val idx = list.indexOfFirst { it.hourOfDay == hourOfDay && it.actionKey == actionKey }
        if (idx >= 0) {
            list[idx] = list[idx].copy(count = list[idx].count + 1)
        } else {
            list.add(HabitEntry(hourOfDay, actionKey, 1))
        }
        val arr = JSONArray()
        list.sortedByDescending { it.count }.take(100).forEach {
            arr.put(JSONObject().put("hour", it.hourOfDay).put("key", it.actionKey).put("count", it.count))
        }
        writeText(habitsFile, arr.toString())
    }

    @Synchronized
    fun clearMessages() {
        writeText(messagesFile, "[]")
    }

    private fun readArray(file: File): JSONArray {
        if (!file.exists()) return JSONArray()
        return runCatching { JSONArray(file.readText()) }.getOrDefault(JSONArray())
    }

    private fun writeText(file: File, text: String) {
        runCatching { file.writeText(text) }
    }
}
