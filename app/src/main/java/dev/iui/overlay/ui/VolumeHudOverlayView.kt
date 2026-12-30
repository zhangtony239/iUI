package dev.iui.overlay.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View

/**
 * Custom View hosting the procedural AGSL Liquid Glass volume capsule
 * with 120Hz spring physics and direct vertical touch scrubbing.
 */
class VolumeHudOverlayView(
    context: Context,
    private val onMaskTargetChanged: (depthPx: Float, intensity: Float) -> Unit,
    private val onTouchabilityChanged: (touchable: Boolean) -> Unit,
    private val onDragStart: () -> Unit,
    private val onDragRatio: (rawRatio: Float) -> Unit,
    private val onDragEnd: () -> Unit
) : View(context), Choreographer.FrameCallback {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val shader = RuntimeShader(LiquidGlassShaders.LIQUID_GLASS_VOLUME_AGSL)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.shader = this@VolumeHudOverlayView.shader
    }

    private val choreographer = Choreographer.getInstance()
    private var loopRunning = false
    private var lastFrameNanos = 0L

    private var isDragging = false

    val stateMachine = VolumeHudStateMachine(
        density = density,
        onWakeLoop = { ensureLoopRunning() },
        onMaskTargetChanged = onMaskTargetChanged,
        onTouchabilityChanged = onTouchabilityChanged
    )

    init {
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
    }

    fun hideImmediately() {
        isDragging = false
        stateMachine.hideImmediately()
        stopLoop()
        invalidate()
    }

    fun destroy() {
        stopLoop()
        stateMachine.destroy()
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
        if (stateMachine.mode != VolumeHudStateMachine.Mode.HIDDEN || stateMachine.alpha.value > 0.005f) {
            ensureLoopRunning()
        }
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

        val moving = stateMachine.stepAll(dt)
        invalidate()

        if (moving) {
            choreographer.postFrameCallback(this)
        } else {
            loopRunning = false
        }
    }

    override fun onDraw(canvas: Canvas) {
        val currentAlpha = stateMachine.alpha.value
        if (currentAlpha <= 0.003f || width <= 0 || height <= 0) {
            return
        }

        val w = stateMachine.widthPx.value.coerceAtLeast(2f)
        val h = stateMachine.heightPx.value.coerceAtLeast(16f)
        val centerX = stateMachine.offsetX.value + w * 0.5f
        val centerY = height * 0.5f + stateMachine.offsetY.value

        shader.setFloatUniform("uSize", width.toFloat(), height.toFloat())
        shader.setFloatUniform("uCapsuleCenter", centerX, centerY)
        shader.setFloatUniform("uCapsuleSize", w, h)
        shader.setFloatUniform("uFill", stateMachine.fill.value.coerceIn(0f, 1f))
        shader.setFloatUniform("uAlpha", currentAlpha.coerceIn(0f, 1f))
        shader.setFloatUniform("uHighlightBoost", stateMachine.highlight.value.coerceIn(0f, 1f))

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (stateMachine.mode == VolumeHudStateMachine.Mode.HIDDEN && !isDragging) {
            return false
        }

        val baseH = stateMachine.baseHeightPx()
        val trackTop = (height - baseH) * 0.5f
        val trackBottom = trackTop + baseH
        val hitRight = stateMachine.restMarginLeftPx() + stateMachine.maxWidthPx() + dp(18f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.x > hitRight || event.y < trackTop - dp(24f) || event.y > trackBottom + dp(24f)) {
                    return false
                }
                isDragging = true
                onDragStart()
                stateMachine.onDragStart()
                dispatchDragY(event.y, trackTop, baseH)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                dispatchDragY(event.y, trackTop, baseH)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isDragging) return false
                isDragging = false
                stateMachine.onDragEnd()
                onDragEnd()
                return true
            }
        }
        return isDragging
    }

    private fun dispatchDragY(y: Float, trackTop: Float, trackHeight: Float) {
        val rawRatio = 1f - ((y - trackTop) / trackHeight.coerceAtLeast(1f))
        val clamped = rawRatio.coerceIn(0f, 1f)
        stateMachine.onDragScrub(clamped, rawRatio)
        onDragRatio(rawRatio)
    }
}
