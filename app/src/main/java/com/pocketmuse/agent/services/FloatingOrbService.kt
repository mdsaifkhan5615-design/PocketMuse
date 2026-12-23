package com.pocketmuse.agent.services

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import com.pocketmuse.agent.PocketMuseApp
import com.pocketmuse.agent.ui.JarvisOrbView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Optional floating draggable Arc-Reactor Orb overlay (SYSTEM_ALERT_WINDOW).
 * Stays over Antigravity, WhatsApp, YouTube, or any app so you can tap/talk instantly.
 * Long-press the orb to hide it.
 */
class FloatingOrbService : Service() {

    private var windowManager: WindowManager? = null
    private var orbView: JarvisOrbView? = null
    private var params: WindowManager.LayoutParams? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate() {
        super.onCreate()
        if (!Settings.canDrawOverlays(this)) {
            stopSelf()
            return
        }
        isRunning = true
        val app = application as PocketMuseApp
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        val sizePx = (58 * resources.displayMetrics.density).toInt()
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = resources.displayMetrics.widthPixels - sizePx - 24
            y = (resources.displayMetrics.heightPixels * 0.35f).toInt()
        }
        params = lp

        val orb = JarvisOrbView(this).apply {
            elevation = 16f
        }
        orbView = orb

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var downTime = 0L
        var moved = false

        orb.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = lp.x
                    initialY = lp.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    downTime = System.currentTimeMillis()
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) {
                        lp.x = initialX + dx
                        lp.y = initialY + dy
                        runCatching { windowManager?.updateViewLayout(orb, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val held = System.currentTimeMillis() - downTime
                    if (!moved && held > 900L) {
                        app.prefs.overlayOrbEnabled = false
                        Toast.makeText(this, "Floating Orb hidden", Toast.LENGTH_SHORT).show()
                        stopSelf()
                    } else if (!moved) {
                        app.agentEngine.activateJarvisVoice()
                    }
                    true
                }
                else -> false
            }
        }

        runCatching { windowManager?.addView(orb, lp) }
            .onFailure { stopSelf() }

        scope.launch {
            app.agentEngine.visualState.collect { st ->
                orbView?.setState(st)
            }
        }
        scope.launch {
            app.agentEngine.activeAudioLevel.collect { lvl ->
                orbView?.setAudioLevel(lvl)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        scope.cancel()
        orbView?.let { runCatching { windowManager?.removeView(it) } }
        orbView = null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        @Volatile
        var isRunning: Boolean = false
            private set

        fun start(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            runCatching { context.startService(Intent(context, FloatingOrbService::class.java)) }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, FloatingOrbService::class.java)) }
        }
    }
}
