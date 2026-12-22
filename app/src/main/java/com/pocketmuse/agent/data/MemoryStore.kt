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
