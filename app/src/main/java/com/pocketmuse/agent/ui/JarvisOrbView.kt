package com.pocketmuse.agent.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min
import kotlin.math.sin

enum class JarvisVisualState(val label: String, val hexColor: String) {
    STANDBY("STANDBY", "#22D3EE"),
    WAKE_ARMED("LISTENING FOR WAKE", "#0EA5E9"),
    COMMAND_LISTEN("LISTENING...", "#38BDF8"),
    THINKING("PROCESSING...", "#A78BFA"),
    SPEAKING("SPEAKING", "#34D399"),
    APPROVAL("APPROVAL NEEDED", "#FBBF24")
}

/**
 * Animated Iron-Man / J.A.R.V.I.S. style Arc-Reactor HUD orb.
 */
class JarvisOrbView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var visualState: JarvisVisualState = JarvisVisualState.STANDBY
    private var audioLevel: Float = 0f // 0f..1f
    private var phase: Float = 0f

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val ovalOuter = RectF()
    private val ovalMid = RectF()
    private val ovalInner = RectF()

    private val animator = ValueAnimator.ofFloat(0f, 360f).apply {
        duration = 6000L
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            phase = it.animatedValue as Float
            invalidate()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animator.isRunning) animator.start()
    }

    override fun onDetachedFromWindow() {
        animator.cancel()
        super.onDetachedFromWindow()
    }

    fun setState(state: JarvisVisualState) {
        if (visualState != state) {
            visualState = state
            invalidate()
        }
    }

    fun setAudioLevel(level: Float) {
        audioLevel = level.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val baseColor = Color.parseColor(visualState.hexColor)
        val rMax = min(width, height) * 0.44f
        if (rMax <= 4f) return

        val pulseSpeed = when (visualState) {
            JarvisVisualState.COMMAND_LISTEN, JarvisVisualState.SPEAKING -> 6.0f
            JarvisVisualState.THINKING -> 4.0f
            else -> 1.6f
        }
        val breathe = ((sin(Math.toRadians((phase * pulseSpeed).toDouble())) + 1.0) / 2.0).toFloat()
        val dynBoost = audioLevel * rMax * 0.14f

        // Soft radial halo
        glowPaint.color = Color.argb((26 + (breathe * 30).toInt() + (audioLevel * 40).toInt()).coerceAtMost(120), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        canvas.drawCircle(cx, cy, rMax * 0.92f + dynBoost, glowPaint)

        // Outer segmented rotating ring
        val rOuter = rMax * 0.88f
        ovalOuter.set(cx - rOuter, cy - rOuter, cx + rOuter, cy + rOuter)
        ringPaint.color = Color.argb(180, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        ringPaint.strokeWidth = rMax * 0.055f
        for (i in 0 until 4) {
            canvas.drawArc(ovalOuter, phase + i * 90f, 58f, false, ringPaint)
        }

        // Counter-rotating dashed mid ring
        val rMid = rMax * 0.70f
        ovalMid.set(cx - rMid, cy - rMid, cx + rMid, cy + rMid)
        ringPaint.color = Color.argb(220, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        ringPaint.strokeWidth = rMax * 0.035f
        val rotSpeed = if (visualState == JarvisVisualState.THINKING) 2.2f else 1.1f
        for (i in 0 until 6) {
            canvas.drawArc(ovalMid, -phase * rotSpeed + i * 60f, 34f, false, ringPaint)
        }

        // Fine inner ring
        val rInner = rMax * 0.52f + dynBoost * 0.5f
        ovalInner.set(cx - rInner, cy - rInner, cx + rInner, cy + rInner)
        ringPaint.color = baseColor
        ringPaint.strokeWidth = rMax * 0.045f
        canvas.drawArc(ovalInner, phase * 1.6f, 290f, false, ringPaint)

        // Glowing core
        val rCore = rMax * (0.28f + breathe * 0.05f) + dynBoost * 0.4f
        corePaint.color = Color.argb(70 + (breathe * 60).toInt(), Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        canvas.drawCircle(cx, cy, rCore * 1.25f, corePaint)
        corePaint.color = Color.argb(235, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        canvas.drawCircle(cx, cy, rCore, corePaint)

        // Bright center dot
        corePaint.color = Color.WHITE
        canvas.drawCircle(cx, cy, rCore * 0.36f, corePaint)

        // Tiny crisp center mark for larger orbs
        if (width >= 200) {
            textPaint.color = baseColor
            textPaint.textSize = rMax * 0.22f
            canvas.drawText("J", cx, cy + rMax * 0.08f, textPaint)
        }
    }
}
