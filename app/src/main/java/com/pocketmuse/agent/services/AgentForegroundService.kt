package com.pocketmuse.agent.services

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import com.pocketmuse.agent.PocketMuseApp
import com.pocketmuse.agent.R
import com.pocketmuse.agent.ui.MainActivity

class AgentForegroundService : Service() {

    private var batteryAlertSent = false
    private var wakeLock: android.os.PowerManager.WakeLock? = null

    private fun updateWakeLock(hold: Boolean) {
        if (hold) {
            if (wakeLock?.isHeld == true) return
            runCatching {
                val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                wakeLock = pm.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "PocketMuse::JarvisWakeLock"
                ).apply {
                    setReferenceCounted(false)
                    acquire(4 * 60 * 60 * 1000L) // Safe 4h lease, renewed on service restart
                }
            }
        } else {
            runCatching {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            }
            wakeLock = null
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val app = application as? PocketMuseApp ?: return
            if (!app.prefs.batteryAlertEnabled) return
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
            if (level < 0 || scale <= 0) return
            val pct = level * 100 / scale
            if (pct <= 15 && !charging && !batteryAlertSent) {
                batteryAlertSent = true
                postAlert(this@AgentForegroundService, "Battery Low ($pct%)", "Honor 600 charger par laga dein — background tasks slow ho sakti hain.")
            } else if (pct >= 25 || charging) {
                batteryAlertSent = false
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannels(this)
        isRunning = true
        runCatching {
            registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val app = application as PocketMuseApp
        if (intent?.action == ACTION_STOP) {
            isRunning = false
            updateWakeLock(false)
            app.agentEngine.wakeEngine.stop()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        val useMic = intent?.getBooleanExtra(EXTRA_USE_MIC, false) == true &&
            app.prefs.wakeWordEnabled &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED

        val notif = buildPersistentNotification(useMic)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val fgsType = if (useMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            }
            runCatching { startForeground(NOTIF_ID_SERVICE, notif, fgsType) }
                .onFailure {
                    startForeground(NOTIF_ID_SERVICE, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                }
        } else {
            startForeground(NOTIF_ID_SERVICE, notif)
        }

        updateWakeLock(useMic && app.prefs.screenOffWakeLock)

        if (useMic && !app.agentEngine.wakeEngine.isRunning()) {
            runCatching { app.agentEngine.wakeEngine.start() }
        } else if (!app.prefs.wakeWordEnabled) {
            runCatching { app.agentEngine.wakeEngine.stop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        updateWakeLock(false)
        (application as? PocketMuseApp)?.agentEngine?.wakeEngine?.stop()
        runCatching { unregisterReceiver(batteryReceiver) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildPersistentNotification(wakeActive: Boolean = false): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val talkPi = PendingIntent.getBroadcast(
            this,
            100,
            Intent(this, AgentActionReceiver::class.java).apply {
                action = AgentActionReceiver.ACTION_TRIGGER_VOICE
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val remoteInput = RemoteInput.Builder(AgentActionReceiver.KEY_QUICK_TEXT)
            .setLabel("Command likhein (e.g. torch on)")
            .build()
        val quickCmdIntent = Intent(this, AgentActionReceiver::class.java).apply {
            action = AgentActionReceiver.ACTION_QUICK_COMMAND
        }
        val quickCmdPi = PendingIntent.getBroadcast(
            this,
            101,
            quickCmdIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        )
        val quickAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            "Type",
            quickCmdPi
        ).addRemoteInput(remoteInput).build()

        val stopPi = PendingIntent.getService(
            this,
            102,
            Intent(this, AgentForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val app = application as PocketMuseApp
        val wakeTag = if (wakeActive) "WAKE: ON" else "WAKE: STANDBY"
        val lockTag = if (app.prefs.voiceMatchEnabled && app.agentEngine.voiceMatch.isEnrolled()) "LOCK: ON" else "LOCK: OFF"
        val statusText = "$wakeTag • $lockTag • Apps: ${if (AgentAccessibilityService.isConnected()) "ON" else "OFF"}"

        return NotificationCompat.Builder(this, CHANNEL_BG)
            .setSmallIcon(R.drawable.ic_muse_notif)
            .setContentTitle("J.A.R.V.I.S. active in background")
            .setContentText(statusText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(android.R.drawable.ic_btn_speak_now, "Talk", talkPi)
            .addAction(quickAction)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Pause", stopPi)
            .build()
    }

    companion object {
        const val CHANNEL_BG = "pocketmuse_bg"
        const val CHANNEL_ALERTS = "pocketmuse_alerts"
        const val NOTIF_ID_SERVICE = 1001
        const val ACTION_STOP = "com.pocketmuse.agent.STOP_BG"
        const val EXTRA_USE_MIC = "use_mic"

        @Volatile
        var isRunning: Boolean = false
            private set

        fun ensureChannels(context: Context) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = context.getSystemService(NotificationManager::class.java)
                val bg = NotificationChannel(
                    CHANNEL_BG,
                    "PocketMuse Background Service",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Keeps your personal AI agent active in background."
                    setShowBadge(false)
                }
                val alerts = NotificationChannel(
                    CHANNEL_ALERTS,
                    "Reminders & Approvals",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Scheduled background tasks, reminders, and safety approvals."
                }
                nm.createNotificationChannel(bg)
                nm.createNotificationChannel(alerts)
            }
        }

        fun start(context: Context, useMic: Boolean = false) {
            val intent = Intent(context, AgentForegroundService::class.java).apply {
                putExtra(EXTRA_USE_MIC, useMic)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, AgentForegroundService::class.java).apply { action = ACTION_STOP }
            )
        }

        fun postAlert(context: Context, title: String, message: String) {
            ensureChannels(context)
            val openIntent = PendingIntent.getActivity(
                context,
                title.hashCode(),
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_muse_notif)
                .setContentTitle(title)
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify((System.currentTimeMillis() % 100000).toInt() + 2000, notif)
        }

        fun postApprovalAlert(context: Context, approvalId: String, description: String) {
            ensureChannels(context)
            val approvePi = PendingIntent.getBroadcast(
                context,
                (approvalId + "_ok").hashCode(),
                Intent(context, AgentActionReceiver::class.java).apply {
                    action = AgentActionReceiver.ACTION_APPROVE
                    putExtra(AgentActionReceiver.EXTRA_APPROVAL_ID, approvalId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val cancelPi = PendingIntent.getBroadcast(
                context,
                (approvalId + "_no").hashCode(),
                Intent(context, AgentActionReceiver::class.java).apply {
                    action = AgentActionReceiver.ACTION_CANCEL
                    putExtra(AgentActionReceiver.EXTRA_APPROVAL_ID, approvalId)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notif = NotificationCompat.Builder(context, CHANNEL_ALERTS)
                .setSmallIcon(R.drawable.ic_muse_notif)
                .setContentTitle("Approval Required")
                .setContentText(description)
                .setStyle(NotificationCompat.BigTextStyle().bigText(description))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .addAction(android.R.drawable.checkbox_on_background, "Approve", approvePi)
                .addAction(android.R.drawable.ic_delete, "Cancel", cancelPi)
                .build()
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify(approvalId.hashCode(), notif)
        }
    }
}
