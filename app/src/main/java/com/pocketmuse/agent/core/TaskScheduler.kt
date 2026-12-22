package com.pocketmuse.agent.core

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.pocketmuse.agent.data.MemoryStore
import com.pocketmuse.agent.data.ScheduledTask
import com.pocketmuse.agent.services.TaskAlarmReceiver

class TaskScheduler(private val context: Context) {

    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    fun schedule(task: ScheduledTask) {
        if (!task.enabled) return
        val pi = buildPendingIntent(task.id)
        val triggerAt = task.triggerAtMillis.coerceAtLeast(System.currentTimeMillis() + 5_000L)

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    fun cancel(taskId: String) {
        alarmManager.cancel(buildPendingIntent(taskId))
    }

    fun rescheduleAll(store: MemoryStore) {
        val now = System.currentTimeMillis()
        store.loadTasks().filter { it.enabled }.forEach { task ->
            val adjusted = if (task.triggerAtMillis < now && task.repeatMinutes > 0) {
                task.copy(triggerAtMillis = now + task.repeatMinutes * 60_000L)
            } else task
            if (adjusted.triggerAtMillis >= now - 60_000L) {
                store.saveTask(adjusted)
                schedule(adjusted)
            }
        }
    }

    private fun buildPendingIntent(taskId: String): PendingIntent {
        val intent = Intent(context, TaskAlarmReceiver::class.java).apply {
            action = TaskAlarmReceiver.ACTION_RUN_TASK
            putExtra(TaskAlarmReceiver.EXTRA_TASK_ID, taskId)
        }
        return PendingIntent.getBroadcast(
            context,
            taskId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
