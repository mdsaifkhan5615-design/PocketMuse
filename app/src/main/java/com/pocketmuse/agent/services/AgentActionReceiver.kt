package com.pocketmuse.agent.services

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import com.pocketmuse.agent.PocketMuseApp

class AgentActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? PocketMuseApp ?: return
        when (intent.action) {
            ACTION_TRIGGER_VOICE -> {
                app.agentEngine.wakeEngine.triggerManualCommandListen()
            }
            ACTION_QUICK_COMMAND -> {
                val input = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_QUICK_TEXT)
                    ?.toString()
                    ?.trim()
                    .orEmpty()
                if (input.isNotEmpty()) {
                    app.agentEngine.submitUserMessage(input, fromBackground = true)
                }
                // Refresh ongoing notification cleanly
                AgentForegroundService.start(context, useMic = app.prefs.wakeWordEnabled)
            }
            ACTION_APPROVE -> {
                val id = intent.getStringExtra(EXTRA_APPROVAL_ID) ?: return
                app.agentEngine.resolveApproval(id, approved = true)
                context.getSystemService(NotificationManager::class.java).cancel(id.hashCode())
            }
            ACTION_CANCEL -> {
                val id = intent.getStringExtra(EXTRA_APPROVAL_ID) ?: return
                app.agentEngine.resolveApproval(id, approved = false)
                context.getSystemService(NotificationManager::class.java).cancel(id.hashCode())
            }
        }
    }

    companion object {
        const val ACTION_TRIGGER_VOICE = "com.pocketmuse.agent.TRIGGER_VOICE"
        const val ACTION_QUICK_COMMAND = "com.pocketmuse.agent.QUICK_COMMAND"
        const val ACTION_APPROVE = "com.pocketmuse.agent.APPROVE"
        const val ACTION_CANCEL = "com.pocketmuse.agent.CANCEL"
        const val KEY_QUICK_TEXT = "quick_command_text"
        const val EXTRA_APPROVAL_ID = "approval_id"
    }
}
