package dev.iui.overlay.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.view.Choreographer
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * Interactive bottom Home Indicator bar proportioned after iPhone 14.
 *
 * - Smoothly adapts between light and dark Liquid Glass tint via [setLightBackground].
 * - Elastic upward drag tracks finger and triggers Android HOME past threshold.
 * - Choreographer loop sleeps automatically once settled (0% idle CPU).
 */
class HomeBarOverlayView(
    context: Context,
    private val pillWidthPx: Float,
    private val pillHeightPx: Float,
    private val restingBottomMarginPx: Float,
    private val onTriggerHome: () -> Unit,
    private val onExpandedZoneChanged: (expanded: Boolean) -> Unit = {}
) : View(context), Choreographer.FrameCallback {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val shader = RuntimeShader(LiquidGlassShaders.LIQUID_GLASS_HOME_BAR_AGSL)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.shader = this@HomeBarOverlayView.shader
    }
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fallbackRect = RectF()

    private val choreographer = Choreographer.getInstance()
    private var loopRunning = false
    private var lastFrameNanos = 0L

    private val darkBarAmount = SpringValue(0f, stiffness = 240f, dampingRatio = 0.92f)
    private val alpha = SpringValue(1f, stiffness = 300f, dampingRatio = 0.92f)
    private val liftY = SpringValue(0f, stiffness = 460f, dampingRatio = 0.72f, epsilon = 0.1f)
    private val stretchScaleX = SpringValue(1f, stiffness = 420f, dampingRatio = 0.76f)
    private val dragGlow = SpringValue(0f, stiffness = 340f, dampingRatio = 0.88f)

    private var downY = 0f
    private var isDragging = false
    private var zoneExpanded = false
    private var velocityTracker: VelocityTracker? = null

    init {
        isClickable = true
        isFocusable = false
        setWillNotDraw(false)
    }

    fun snapLightBackground(isLightBg: Boolean) {
        darkBarAmount.snapTo(if (isLightBg) 1f else 0f)
        invalidate()
    }

    fun setLightBackground(isLightBg: Boolean) {
        darkBarAmount.target = if (isLightBg) 1f else 0f
        ensureLoopRunning()
    }

    fun setBarVisible(visible: Boolean) {
        alpha.target = if (visible) 1f else 0f
        if (!visible) {
            isDragging = false
            liftY.target = 0f
            stretchScaleX.target = 1f
            dragGlow.target = 0f
        }
        ensureLoopRunning()
    }

    fun hideImmediately() {
        isDragging = false
        releaseVelocityTracker()
        alpha.snapTo(0f)
        liftY.snapTo(0f)
        stretchScaleX.snapTo(1f)
        dragGlow.snapTo(0f)
        setZoneExpanded(false)
        stopLoop()
        invalidate()
    }

    private fun setZoneExpanded(expanded: Boolean) {
        if (zoneExpanded == expanded) return
        zoneExpanded = expanded
        onExpandedZoneChanged(expanded)
    }

    fun destroy() {
        releaseVelocityTracker()
        stopLoop()
    }

    private fun ensureLoopRunning() {
        if (!loopRunning && isAttachedToWindow) {
            loopRunning = true
            lastFrameNanos = 0L
            choreographer.postFrameCallback(this)
        }
    }

    private fun stopLoop() {
        if (loopRunning) {
            loopRunning = false
            choreographer.removeFrameCallback(this)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        ensureLoopRunning()
    }

    override fun onDetachedFromWindow() {
        stopLoop()
        super.onDetachedFromWindow()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!loopRunning) return

        val dt = if (lastFrameNanos == 0L) {
            1f / 60f
        } else {
            ((frameTimeNanos - lastFrameNanos) / 1_000_000_000f).coerceIn(0.001f, 0.032f)
        }
        lastFrameNanos = frameTimeNanos

        var moving = false
        moving = darkBarAmount.step(dt) || moving
        moving = alpha.step(dt) || moving
        moving = liftY.step(dt) || moving
        moving = stretchScaleX.step(dt) || moving
        moving = dragGlow.step(dt) || moving

        invalidate()

        if (moving) {
            choreographer.postFrameCallback(this)
        } else {
            loopRunning = false
            // Shrink back to the low 28dp safe zone only after the settle animation finishes,
            // avoiding mid-flight WindowManager relayout jitter.
            if (!isDragging) {
                setZoneExpanded(false)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        val currentAlpha = alpha.value
        if (currentAlpha <= 0.004f || width <= 0 || height <= 0) return

        val w = pillWidthPx * stretchScaleX.value
        val h = pillHeightPx
        val centerX = width * 0.5f
        val maxVisualLift = (height - restingBottomMarginPx - h - dp(1f)).coerceAtLeast(0f)
        val centerY = height - restingBottomMarginPx - h * 0.5f - liftY.value.coerceAtMost(maxVisualLift)

        val darkAmt = darkBarAmount.value.coerceIn(0f, 1f)
        val clampedAlpha = currentAlpha.coerceIn(0f, 1f)
        val glow = dragGlow.value.coerceIn(0f, 1f)

        if (!canvas.isHardwareAccelerated) {
            val r = (248f + (18f - 248f) * darkAmt).roundToInt()
            val g = (250f + (20f - 250f) * darkAmt).roundToInt()
            val b = (255f + (26f - 255f) * darkAmt).roundToInt()
            val baseAlpha = (0.88f + (0.84f - 0.88f) * darkAmt + glow * 0.10f).coerceIn(0f, 0.96f)
            fallbackPaint.color = Color.argb((baseAlpha * clampedAlpha * 255f).roundToInt().coerceIn(0, 255), r, g, b)
            fallbackRect.set(centerX - w * 0.5f, centerY - h * 0.5f, centerX + w * 0.5f, centerY + h * 0.5f)
            val corner = minOf(w, h) * 0.5f
            canvas.drawRoundRect(fallbackRect, corner, corner, fallbackPaint)
            return
        }

        shader.setFloatUniform("uSize", width.toFloat(), height.toFloat())
        shader.setFloatUniform("uCapsuleCenter", centerX, centerY)
        shader.setFloatUniform("uCapsuleSize", w, h)
        shader.setFloatUniform("uDarkBarAmount", darkAmt)
        shader.setFloatUniform("uAlpha", clampedAlpha)
        shader.setFloatUniform("uDragGlow", glow)

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (alpha.target < 0.5f) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = event.rawY
                isDragging = true
                setZoneExpanded(true)
                releaseVelocityTracker()
                velocityTracker = VelocityTracker.obtain().also { it.addMovement(event) }
                stretchScaleX.target = 1.045f
                dragGlow.target = 0.7f
                ensureLoopRunning()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                velocityTracker?.addMovement(event)
                val pullPx = (downY - event.rawY).coerceAtLeast(0f)
                val maxLift = dp(26f)
                val easedLift = maxLift * tanh((pullPx / dp(42f)).toDouble()).toFloat()
                liftY.target = easedLift
                stretchScaleX.target = 1.045f + (easedLift / maxLift) * 0.06f
                dragGlow.target = 0.7f + (easedLift / maxLift) * 0.3f
                ensureLoopRunning()
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!isDragging) return false
                velocityTracker?.addMovement(event)
                velocityTracker?.computeCurrentVelocity(1000)
                val upwardVelocity = -(velocityTracker?.yVelocity ?: 0f)
                val pullPx = (downY - event.rawY).coerceAtLeast(0f)

                val isPullingBack = upwardVelocity < -dp(120f)
                val shouldGoHome = !isPullingBack && (
                    pullPx >= dp(18f) || (pullPx >= dp(8f) && upwardVelocity >= dp(580f))
                )
                if (shouldGoHome) {
                    liftY.impulse(dp(120f))
                    onTriggerHome()
                }

                endDrag()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (!isDragging) return false
                endDrag()
                return true
            }
        }
        return false
    }

    private fun endDrag() {
        isDragging = false
        releaseVelocityTracker()
        liftY.target = 0f
        stretchScaleX.target = 1f
        dragGlow.target = 0f
        ensureLoopRunning()
    }

    private fun releaseVelocityTracker() {
        velocityTracker?.recycle()
        velocityTracker = null
    }
}
