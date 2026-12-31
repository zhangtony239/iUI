package dev.iui.overlay.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.view.Choreographer
import android.view.View
import kotlin.math.roundToInt

/**
 * Full-screen non-touchable black scrim overlay displayed beneath the volume HUD
 * while the user presses and drags the volume bar.
 *
 * Peak opacity is pixel-calibrated from comparison screenshots (flat-patch mean 0.180,
 * median 0.181, pure white 255 -> 208). Uses smoothstep fade-in / fade-out transitions
 * and drops to View.GONE when settled at 0 for zero idle overhead.
 */
class DimScrimOverlayView(
    context: Context
) : View(context), Choreographer.FrameCallback {

    companion object {
        // Pixel-fitted sRGB black overlay opacity from comparison screenshots
        const val TARGET_ALPHA = 0.18f
        private const val FADE_IN_DURATION_S = 0.20f
        private const val FADE_OUT_DURATION_S = 0.26f
    }

    private val choreographer = Choreographer.getInstance()
    private var loopRunning = false
    private var lastFrameNanos = 0L

    private var progress = 0f       // linear 0..1 animation progress
    private var targetProgress = 0f // 0 = hidden, 1 = dimmed

    init {
        isClickable = false
        isFocusable = false
        visibility = GONE
        setWillNotDraw(false)
    }

    fun isDimActive(): Boolean = targetProgress > 0f || progress > 0.001f

    fun setDimmed(dimmed: Boolean) {
        val next = if (dimmed) 1f else 0f
        if (targetProgress == next && (loopRunning || progress == next)) return
        targetProgress = next
        if (dimmed && visibility != VISIBLE) {
            visibility = VISIBLE
        }
        ensureLoopRunning()
    }

    fun hideImmediately() {
        stopLoop()
        progress = 0f
        targetProgress = 0f
        visibility = GONE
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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (progress != targetProgress) {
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

        if (targetProgress > progress) {
            progress = (progress + dt / FADE_IN_DURATION_S).coerceAtMost(targetProgress)
        } else if (targetProgress < progress) {
            progress = (progress - dt / FADE_OUT_DURATION_S).coerceAtLeast(targetProgress)
        }

        invalidate()

        if (progress == targetProgress) {
            loopRunning = false
            if (targetProgress == 0f) {
                visibility = GONE
            }
        } else {
            choreographer.postFrameCallback(this)
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (progress <= 0.001f) return
        // Smoothstep ease curve for silky fade-in / fade-out
        val eased = progress * progress * (3f - 2f * progress)
        val alphaInt = (eased * TARGET_ALPHA * 255f).roundToInt().coerceIn(0, 255)
        if (alphaInt > 0) {
            canvas.drawColor(Color.argb(alphaInt, 0, 0, 0))
        }
    }
}
