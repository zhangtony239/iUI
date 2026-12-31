package dev.iui.overlay.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.view.Choreographer
import android.view.View
import kotlin.math.abs
import kotlin.math.exp

/**
 * Non-touchable left-edge View rendering two completely independent, 100% solid
 * black bezel recesses aligned to Volume Up and Volume Down.
 *
 * - Slides straight horizontally in/out from `x = 0` (zero opacity fade / ghosting).
 * - Zero vertical sliding between buttons: switching Down <-> Up retracts one
 *   straight back into the bezel while the other slides independently out.
 */
class RecessedMaskOverlayView(
    context: Context,
    private val maskHalfHeightPx: Float,
    private val maskOffsetUpYPx: Float,
    private val maskOffsetDownYPx: Float
) : View(context), Choreographer.FrameCallback {

    companion object {
        // Measured from 120fps captures: attack ~140ms, release ~107ms
        private const val TAU_SLIDE_IN = 0.056f
        private const val TAU_SLIDE_OUT = 0.042f
        private const val EPS_PX = 0.05f
    }

    private val shader = RuntimeShader(LiquidGlassShaders.RECESSED_MASK_AGSL)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.shader = this@RecessedMaskOverlayView.shader
    }

    private val choreographer = Choreographer.getInstance()
    private var loopRunning = false
    private var lastFrameNanos = 0L

    private var depthUp: Float = 0f
    private var depthUpTarget: Float = 0f
    private var depthDown: Float = 0f
    private var depthDownTarget: Float = 0f

    init {
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
    }

    fun setButtonTargets(targetDepthUpPx: Float, targetDepthDownPx: Float) {
        depthUpTarget = targetDepthUpPx
        depthDownTarget = targetDepthDownPx
        ensureLoopRunning()
    }

    fun hideImmediately() {
        depthUp = 0f
        depthUpTarget = 0f
        depthDown = 0f
        depthDownTarget = 0f
        stopLoop()
        invalidate()
    }

    fun destroy() {
        stopLoop()
    }

    private fun expApproach(cur: Float, target: Float, dt: Float, tau: Float): Float {
        val factor = 1f - exp((-dt / tau).toDouble()).toFloat()
        return cur + (target - cur) * factor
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

        var moving = false

        val tauUp = if (depthUpTarget > depthUp) TAU_SLIDE_IN else TAU_SLIDE_OUT
        depthUp = expApproach(depthUp, depthUpTarget, dt, tauUp)
        if (abs(depthUp - depthUpTarget) < EPS_PX) depthUp = depthUpTarget else moving = true

        val tauDown = if (depthDownTarget > depthDown) TAU_SLIDE_IN else TAU_SLIDE_OUT
        depthDown = expApproach(depthDown, depthDownTarget, dt, tauDown)
        if (abs(depthDown - depthDownTarget) < EPS_PX) depthDown = depthDownTarget else moving = true

        invalidate()

        if (moving) {
            choreographer.postFrameCallback(this)
        } else {
            loopRunning = false
        }
    }

    override fun onDraw(canvas: Canvas) {
        if ((depthUp <= 0.05f && depthDown <= 0.05f) || width <= 0 || height <= 0) {
            return
        }

        val midY = height * 0.5f
        shader.setFloatUniform("uSize", width.toFloat(), height.toFloat())
        shader.setFloatUniform("uCenterUpY", midY + maskOffsetUpYPx)
        shader.setFloatUniform("uCenterDownY", midY + maskOffsetDownYPx)
        shader.setFloatUniform("uHalfHeight", maskHalfHeightPx)
        shader.setFloatUniform("uDepthUp", depthUp.coerceAtLeast(0f))
        shader.setFloatUniform("uDepthDown", depthDown.coerceAtLeast(0f))

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }
}
