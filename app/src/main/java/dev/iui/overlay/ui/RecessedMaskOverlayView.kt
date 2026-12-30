package dev.iui.overlay.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.view.Choreographer
import android.view.View

/**
 * Non-touchable left-edge View rendering the subtle flat-topped black bezel
 * recess aligned to the physical Volume Up or Volume Down button position
 * during sustained hold.
 */
class RecessedMaskOverlayView(
    context: Context,
    private val maskHalfHeightPx: Float
) : View(context), Choreographer.FrameCallback {

    private val shader = RuntimeShader(LiquidGlassShaders.RECESSED_MASK_AGSL)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.shader = this@RecessedMaskOverlayView.shader
    }

    private val choreographer = Choreographer.getInstance()
    private var loopRunning = false
    private var lastFrameNanos = 0L

    private val depthPx = SpringValue(0f, stiffness = 210f, dampingRatio = 0.90f, epsilon = 0.05f)
    private val intensity = SpringValue(0f, stiffness = 240f, dampingRatio = 0.92f, epsilon = 0.004f)
    private val centerOffsetY = SpringValue(0f, stiffness = 290f, dampingRatio = 0.88f, epsilon = 0.1f)

    init {
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
    }

    fun setTarget(targetDepthPx: Float, targetIntensity: Float, targetOffsetY: Float) {
        if (targetIntensity > 0.05f && intensity.value <= 0.03f) {
            // Starting fresh from hidden: snap directly to the pressed button's Y
            centerOffsetY.snapTo(targetOffsetY)
        } else if (targetIntensity > 0.05f) {
            centerOffsetY.target = targetOffsetY
        }
        depthPx.target = targetDepthPx
        intensity.target = targetIntensity
        ensureLoopRunning()
    }

    fun hideImmediately() {
        depthPx.snapTo(0f)
        intensity.snapTo(0f)
        centerOffsetY.snapTo(0f)
        stopLoop()
        invalidate()
    }

    fun destroy() {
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

        val m1 = depthPx.step(dt)
        val m2 = intensity.step(dt)
        val m3 = centerOffsetY.step(dt)
        invalidate()

        if (m1 || m2 || m3) {
            choreographer.postFrameCallback(this)
        } else {
            loopRunning = false
        }
    }

    override fun onDraw(canvas: Canvas) {
        val alpha = intensity.value
        val depth = depthPx.value
        if (alpha <= 0.004f || depth <= 0.1f || width <= 0 || height <= 0) {
            return
        }

        shader.setFloatUniform("uSize", width.toFloat(), height.toFloat())
        shader.setFloatUniform("uCenterY", height * 0.5f + centerOffsetY.value)
        shader.setFloatUniform("uHalfHeight", maskHalfHeightPx)
        shader.setFloatUniform("uDepth", depth)
        shader.setFloatUniform("uIntensity", alpha.coerceIn(0f, 1f))

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }
}
