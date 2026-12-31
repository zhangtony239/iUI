package dev.iui.overlay.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.view.Choreographer
import android.view.View

/**
 * Non-touchable left-edge View rendering two completely independent, 100% solid
 * black bezel recesses aligned to Volume Up and Volume Down.
 *
 * Slide timing fitted directly from 120fps real iOS captures (`082215`):
 * - Slide IN:  2nd-order critically damped (`k = 784, zeta = 1.0`, ~174ms, RMSE = 0.0282).
 * - Slide OUT: 2nd-order critically damped (`k = 961, zeta = 1.0`, ~140ms, RMSE = 0.0390).
 */
class RecessedMaskOverlayView(
    context: Context,
    private val maskHalfHeightPx: Float,
    private val maskOffsetUpYPx: Float,
    private val maskOffsetDownYPx: Float,
    private val onMaskDepthChanged: (depthPx: Float) -> Unit = {}
) : View(context), Choreographer.FrameCallback {

    companion object {
        private const val STIFFNESS_IN = 784f   // omega = 28 rad/s -> ~174ms attack
        private const val STIFFNESS_OUT = 961f  // omega = 31 rad/s -> ~140ms release
    }

    private val shader = RuntimeShader(LiquidGlassShaders.RECESSED_MASK_AGSL)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.shader = this@RecessedMaskOverlayView.shader
    }
    private val scale = (resources.displayMetrics.density / 2.75f).coerceIn(0.75f, 1.5f)
    private var darkBackground = false

    private val choreographer = Choreographer.getInstance()
    private var loopRunning = false
    private var lastFrameNanos = 0L

    private val depthUp = SpringValue(0f, stiffness = STIFFNESS_IN, dampingRatio = 1.0f, epsilon = 0.05f)
    private val depthDown = SpringValue(0f, stiffness = STIFFNESS_IN, dampingRatio = 1.0f, epsilon = 0.05f)

    init {
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
    }

    fun setDarkBackground(isDark: Boolean) {
        if (darkBackground == isDark) return
        darkBackground = isDark
        if (depthUp.value > 0.05f || depthDown.value > 0.05f) {
            invalidate()
        }
    }

    fun setButtonTargets(targetDepthUpPx: Float, targetDepthDownPx: Float) {
        depthUp.stiffness = if (targetDepthUpPx > depthUp.value) STIFFNESS_IN else STIFFNESS_OUT
        depthUp.target = targetDepthUpPx

        depthDown.stiffness = if (targetDepthDownPx > depthDown.value) STIFFNESS_IN else STIFFNESS_OUT
        depthDown.target = targetDepthDownPx

        ensureLoopRunning()
    }

    private var lastReportedDepthPx = 0f

    private fun reportDepthIfChanged(depthPx: Float) {
        if (depthPx != lastReportedDepthPx) {
            lastReportedDepthPx = depthPx
            onMaskDepthChanged(depthPx)
        }
    }

    fun hideImmediately() {
        depthUp.snapTo(0f)
        depthDown.snapTo(0f)
        stopLoop()
        reportDepthIfChanged(0f)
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

        val mUp = depthUp.step(dt)
        val mDown = depthDown.step(dt)
        reportDepthIfChanged(maxOf(depthUp.value, depthDown.value).coerceAtLeast(0f))
        invalidate()

        if (mUp || mDown) {
            choreographer.postFrameCallback(this)
        } else {
            loopRunning = false
        }
    }

    override fun onDraw(canvas: Canvas) {
        val dUp = depthUp.value
        val dDown = depthDown.value
        if (!canvas.isHardwareAccelerated || (dUp <= 0.05f && dDown <= 0.05f) || width <= 0 || height <= 0) {
            return
        }

        val midY = height * 0.5f
        shader.setFloatUniform("uSize", width.toFloat(), height.toFloat())
        shader.setFloatUniform("uCenterUpY", midY + maskOffsetUpYPx)
        shader.setFloatUniform("uCenterDownY", midY + maskOffsetDownYPx)
        shader.setFloatUniform("uHalfHeight", maskHalfHeightPx)
        shader.setFloatUniform("uDepthUp", dUp.coerceAtLeast(0f))
        shader.setFloatUniform("uDepthDown", dDown.coerceAtLeast(0f))
        shader.setFloatUniform("uStrokeAlpha", if (darkBackground) 1f else 0f)
        shader.setFloatUniform("uScale", scale)

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }
}
