package com.pocketmuse.agent.services

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.pocketmuse.agent.data.CapturedNotification
import java.util.concurrent.CopyOnWriteArrayList

class AgentNotificationListener : NotificationListenerService() {

    private data class ReplyHandle(
        val captured: CapturedNotification,
        val actionIntent: PendingIntent,
        val remoteInput: RemoteInput
    )

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (instance === this) instance = null
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName == packageName) return
        val n = sbn.notification ?: return
        val extras = n.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        if (title.isEmpty() && text.isEmpty()) return

        val appLabel = runCatching {
            val info = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        }.getOrDefault(sbn.packageName)

        var replyIntent: PendingIntent? = null
        var replyInput: RemoteInput? = null
        n.actions?.forEach { action ->
            val ri = action.remoteInputs?.firstOrNull()
            if (ri != null && action.actionIntent != null && replyInput == null) {
                replyInput = ri
                replyIntent = action.actionIntent
            }
        }

        val item = CapturedNotification(
            key = sbn.key,
            packageName = sbn.packageName,
            appLabel = appLabel,
            title = title,
            text = text,
            timestamp = sbn.postTime,
            canReply = replyIntent != null && replyInput != null
        )

        recent.removeAll { it.key == item.key }
        recent.add(0, item)
        while (recent.size > MAX_ITEMS) recent.removeAt(recent.lastIndex)

        if (replyIntent != null && replyInput != null) {
            replyHandles.removeAll { it.captured.key == item.key }
            replyHandles.add(0, ReplyHandle(item, replyIntent!!, replyInput!!))
            while (replyHandles.size > MAX_ITEMS) replyHandles.removeAt(replyHandles.lastIndex)

            val isWhatsApp = sbn.packageName == "com.whatsapp" || sbn.packageName == "com.whatsapp.w4b"
            val isGroupSummary = (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0
            val lowerText = text.lowercase()
            val isSystemNoise = lowerText.contains("checking for new messages") ||
                lowerText.contains("new messages") ||
                lowerText.matches(Regex("""^\d+\s+messages?\s+from\s+\d+\s+chats?$"""))
            if (isWhatsApp && !isGroupSummary && !isSystemNoise && text.isNotBlank()) {
                val sig = "${item.title}|${item.text}"
                val now = System.currentTimeMillis()
                val prev = lastWhatsAppSig[item.key]
                if (prev == null || prev.first != sig || (now - prev.second) > 12_000L) {
                    lastWhatsAppSig[item.key] = sig to now
                    runCatching {
                        (applicationContext as? com.pocketmuse.agent.PocketMuseApp)
                            ?.agentEngine
                            ?.onIncomingWhatsAppMessage(item)
                    }
                }
            }
        }
    }

    fun replyToSender(senderQuery: String, message: String): Result<String> {
        val needle = senderQuery.trim().lowercase()
        val handle = replyHandles.firstOrNull {
            it.captured.title.lowercase().contains(needle) ||
                it.captured.appLabel.lowercase().contains(needle)
        } ?: return Result.failure(IllegalStateException("Is naam ka replyable notification nahi mila: $senderQuery"))

        return try {
            val intent = Intent()
            val bundle = Bundle().apply {
                putCharSequence(handle.remoteInput.resultKey, message)
            }
            RemoteInput.addResultsToIntent(arrayOf(handle.remoteInput), intent, bundle)
            handle.actionIntent.send(this, 0, intent)
            Result.success("${handle.captured.title} (${handle.captured.appLabel}) ko reply bhej diya: \"$message\"")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    companion object {
        private const val MAX_ITEMS = 30
        private val recent = CopyOnWriteArrayList<CapturedNotification>()
        private val replyHandles = CopyOnWriteArrayList<ReplyHandle>()
        private val lastWhatsAppSig = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

        @Volatile
        var instance: AgentNotificationListener? = null
            private set

        fun isConnected(): Boolean = instance != null

        fun getRecent(limit: Int = 10): List<CapturedNotification> = recent.take(limit)
    }
}
