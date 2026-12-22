package com.pocketmuse.agent.services

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.pocketmuse.agent.PocketMuseApp

class TaskAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RUN_TASK) return
        val taskId = intent.getStringExtra(EXTRA_TASK_ID) ?: return
        val app = context.applicationContext as? PocketMuseApp ?: return
        val task = app.memoryStore.getTask(taskId) ?: return
        if (!task.enabled) return

        app.agentEngine.runScheduledCommand(task.title, task.command)

        if (task.repeatMinutes > 0) {
            val next = task.copy(
                triggerAtMillis = System.currentTimeMillis() + task.repeatMinutes * 60_000L,
                lastRunSummary = "Ran at ${android.text.format.DateFormat.format("hh:mm a", System.currentTimeMillis())}"
            )
            app.memoryStore.saveTask(next)
            app.taskScheduler.schedule(next)
        } else {
            val done = task.copy(
                enabled = false,
                lastRunSummary = "Completed at ${android.text.format.DateFormat.format("hh:mm a", System.currentTimeMillis())}"
            )
            app.memoryStore.saveTask(done)
        }
    }

    companion object {
        const val ACTION_RUN_TASK = "com.pocketmuse.agent.RUN_TASK"
        const val EXTRA_TASK_ID = "task_id"
    }
}
