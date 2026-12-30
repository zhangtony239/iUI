package dev.iui.overlay.ui

import android.os.Handler
import android.os.Looper

/**
 * Pixel-calibrated iOS volume HUD state machine & damped spring physics:
 *
 * - Center-aligned transitions: WIDE (centerX ≈ 0.085*W), NARROW & OVERSHOOT
 *   (centerX ≈ 0.0367*W) so thinning squeezes symmetrically around its centerline.
 * - First press from HIDDEN -> WIDE capsule.
 * - Subsequent press before ~2s retract -> morphs to NARROW pill.
 * - Volume Up / Down hold -> reveals a short flat recessed black mask centered
 *   over the corresponding physical button (`maskOffsetUpY` / `maskOffsetDownY`).
 * - Overshoot at 0% / 100% -> weighted, viscous squeeze down to 0.0115*W and
 *   vertical stretch to 1.18*H (matching real iOS screenshots).
 */
class VolumeHudStateMachine(
    private val density: Float,
    private val wideWidthPx: Float,
    private val narrowWidthPx: Float,
    private val overshootWidthPx: Float,
    private val dragWidthPx: Float,
    private val baseHeightPxValue: Float,
    private val wideCenterX: Float,
    private val narrowCenterX: Float,
    private val dragCenterX: Float,
    private val overshootOffsetYPx: Float,
    private val maskMaxDepthPx: Float,
    private val maskOffsetUpYPx: Float,
    private val maskOffsetDownYPx: Float,
    private val onWakeLoop: () -> Unit,
    private val onMaskTargetChanged: (depthPx: Float, intensity: Float, offsetY: Float) -> Unit,
    private val onTouchabilityChanged: (touchable: Boolean) -> Unit
) {
    enum class Mode {
        HIDDEN,
        WIDE,
        NARROW,
        DRAGGING
    }

    companion object {
        private const val AUTO_HIDE_DELAY_MS = 2000L
    }

    private fun dp(v: Float): Float = v * density

    private val hiddenCenterX = -(wideWidthPx * 0.65f + dp(12f))

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { hide() }

    var mode: Mode = Mode.HIDDEN
        private set

    private var isHolding: Boolean = false
    private var holdingIsUp: Boolean = false
    private var hitBoundaryNow: Boolean = false

    // Weighted, viscous springs (lower stiffness + higher damping = dense glass feel)
    val widthPx = SpringValue(wideWidthPx, stiffness = 285f, dampingRatio = 0.88f)
    val heightPx = SpringValue(baseHeightPxValue, stiffness = 250f, dampingRatio = 0.88f)
    val centerX = SpringValue(hiddenCenterX, stiffness = 295f, dampingRatio = 0.89f)
    val offsetY = SpringValue(0f, stiffness = 240f, dampingRatio = 0.87f)
    val fill = SpringValue(0.5f, stiffness = 360f, dampingRatio = 0.92f)
    val alpha = SpringValue(0f, stiffness = 260f, dampingRatio = 0.94f)
    val highlight = SpringValue(0f, stiffness = 260f, dampingRatio = 0.90f)

    fun baseHeightPx(): Float = baseHeightPxValue
    fun wideWidthPx(): Float = wideWidthPx
    fun narrowWidthPx(): Float = narrowWidthPx
    fun maxWidthPx(): Float = dragWidthPx
    fun dragRightBoundPx(): Float = dragCenterX + dragWidthPx * 0.5f + dp(18f)

    fun onVolumeStep(
        isUp: Boolean,
        normalizedVolume: Float,
        isHoldRepeat: Boolean,
        hitBoundary: Boolean
    ) {
        val wasHidden = (mode == Mode.HIDDEN)

        mode = when {
            wasHidden -> Mode.WIDE
            mode == Mode.DRAGGING -> Mode.DRAGGING
            !isHoldRepeat && mode == Mode.WIDE -> Mode.NARROW
            else -> mode
        }

        if (wasHidden) {
            fill.snapTo(normalizedVolume)
            onTouchabilityChanged(true)
        } else {
            fill.target = normalizedVolume
        }

        hitBoundaryNow = hitBoundary
        highlight.target = if (isHoldRepeat) 0.50f else 0.78f
        highlight.impulse(if (isUp) 1.4f else 0.9f)

        applyGeometryTargets(
            isUp = isUp,
            isPressed = isHoldRepeat,
            hitBoundary = hitBoundary,
            impulseTap = !isHoldRepeat
        )

        alpha.target = 1f
        scheduleAutoHide()
        onWakeLoop()
    }

    fun onHoldStarted(isUp: Boolean) {
        if (mode == Mode.HIDDEN) return
        isHolding = true
        holdingIsUp = isUp
        val targetMaskY = if (isUp) maskOffsetUpYPx else maskOffsetDownYPx
        onMaskTargetChanged(maskMaxDepthPx, 1f, targetMaskY)
        applyGeometryTargets(
            isUp = isUp,
            isPressed = true,
            hitBoundary = hitBoundaryNow,
            impulseTap = false
        )
        scheduleAutoHide()
        onWakeLoop()
    }

    fun onKeyReleased(isUp: Boolean) {
        isHolding = false
        hitBoundaryNow = false
        onMaskTargetChanged(0f, 0f, if (isUp) maskOffsetUpYPx else maskOffsetDownYPx)
        highlight.target = 0f

        if (mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
            widthPx.target = currentBaseWidthPx()
            centerX.target = currentBaseCenterX()
            heightPx.target = baseHeightPxValue
            offsetY.target = 0f
            scheduleAutoHide()
            onWakeLoop()
        }
    }

    fun onDragStart() {
        handler.removeCallbacks(autoHideRunnable)
        mode = Mode.DRAGGING
        onTouchabilityChanged(true)
        alpha.target = 1f
        centerX.target = dragCenterX
        widthPx.target = dragWidthPx
        heightPx.target = baseHeightPxValue * 1.03f
        highlight.target = 0.65f
        onMaskTargetChanged(0f, 0f, 0f)
        onWakeLoop()
    }

    fun onDragScrub(normalizedVolume: Float, rawRatio: Float) {
        fill.target = normalizedVolume
        when {
            rawRatio < 0f -> {
                val over = (-rawRatio).coerceAtMost(0.35f)
                val f = over / 0.35f
                offsetY.target = overshootOffsetYPx * f
                heightPx.target = baseHeightPxValue * (1.03f + 0.14f * f)
                widthPx.target = dragWidthPx + (overshootWidthPx - dragWidthPx) * f * 0.72f
                centerX.target = dragCenterX + (narrowCenterX - dragCenterX) * f * 0.72f
            }
            rawRatio > 1f -> {
                val over = (rawRatio - 1f).coerceAtMost(0.35f)
                val f = over / 0.35f
                offsetY.target = -overshootOffsetYPx * f
                heightPx.target = baseHeightPxValue * (1.03f + 0.14f * f)
                widthPx.target = dragWidthPx + (overshootWidthPx - dragWidthPx) * f * 0.72f
                centerX.target = dragCenterX + (narrowCenterX - dragCenterX) * f * 0.72f
            }
            else -> {
                offsetY.target = 0f
                heightPx.target = baseHeightPxValue * 1.03f
                widthPx.target = dragWidthPx
                centerX.target = dragCenterX
            }
        }
        onWakeLoop()
    }

    fun onDragEnd() {
        if (mode == Mode.DRAGGING) {
            mode = Mode.WIDE
            widthPx.target = wideWidthPx
            centerX.target = wideCenterX
            heightPx.target = baseHeightPxValue
            offsetY.target = 0f
            highlight.target = 0f
            scheduleAutoHide()
            onWakeLoop()
        }
    }

    fun hide() {
        handler.removeCallbacks(autoHideRunnable)
        isHolding = false
        hitBoundaryNow = false
        mode = Mode.HIDDEN
        alpha.target = 0f
        highlight.target = 0f
        centerX.target = hiddenCenterX
        offsetY.target = 0f
        heightPx.target = baseHeightPxValue * 0.94f
        widthPx.target = narrowWidthPx
        onMaskTargetChanged(0f, 0f, 0f)
        onTouchabilityChanged(false)
        onWakeLoop()
    }

    fun hideImmediately() {
        handler.removeCallbacks(autoHideRunnable)
        isHolding = false
        hitBoundaryNow = false
        mode = Mode.HIDDEN
        alpha.snapTo(0f)
        highlight.snapTo(0f)
        centerX.snapTo(hiddenCenterX)
        offsetY.snapTo(0f)
        widthPx.snapTo(wideWidthPx)
        heightPx.snapTo(baseHeightPxValue)
        onMaskTargetChanged(0f, 0f, 0f)
        onTouchabilityChanged(false)
    }

    fun stepAll(dtSeconds: Float): Boolean {
        var moving = false
        moving = widthPx.step(dtSeconds) || moving
        moving = heightPx.step(dtSeconds) || moving
        moving = centerX.step(dtSeconds) || moving
        moving = offsetY.step(dtSeconds) || moving
        moving = fill.step(dtSeconds) || moving
        moving = alpha.step(dtSeconds) || moving
        moving = highlight.step(dtSeconds) || moving
        return moving
    }

    fun destroy() {
        handler.removeCallbacks(autoHideRunnable)
    }

    private fun currentBaseWidthPx(): Float {
        return when (mode) {
            Mode.WIDE -> wideWidthPx
            Mode.NARROW -> narrowWidthPx
            Mode.DRAGGING -> dragWidthPx
            Mode.HIDDEN -> wideWidthPx
        }
    }

    private fun currentBaseCenterX(): Float {
        return when (mode) {
            Mode.WIDE -> wideCenterX
            Mode.NARROW -> narrowCenterX
            Mode.DRAGGING -> dragCenterX
            Mode.HIDDEN -> wideCenterX
        }
    }

    private fun applyGeometryTargets(
        isUp: Boolean,
        isPressed: Boolean,
        hitBoundary: Boolean,
        impulseTap: Boolean
    ) {
        val baseW = currentBaseWidthPx()
        val baseCX = currentBaseCenterX()
        val baseH = baseHeightPxValue

        if (hitBoundary) {
            // Symmetrical center-aligned squeeze down to ultra-thin iOS overshoot pill
            widthPx.target = overshootWidthPx
            centerX.target = narrowCenterX
            heightPx.target = baseH * 1.18f
            offsetY.target = if (isUp) -overshootOffsetYPx else overshootOffsetYPx
            if (impulseTap) {
                // Gentle weighted poke instead of light snappy bounce
                offsetY.impulse(if (isUp) -dp(48f) else dp(48f))
            }
            return
        }

        centerX.target = baseCX
        offsetY.target = 0f

        if (isPressed) {
            // Sustained hold state: Volume Down stays compressed, Volume Up slightly expanded
            if (isUp) {
                widthPx.target = baseW * 1.05f
                heightPx.target = baseH * 1.035f
            } else {
                widthPx.target = baseW * 0.90f
                heightPx.target = baseH * 0.935f
            }
        } else {
            // Calm weighted tap pulse
            widthPx.target = baseW
            heightPx.target = baseH
            if (impulseTap) {
                if (isUp) {
                    heightPx.impulse(dp(72f))
                    offsetY.impulse(-dp(14f))
                } else {
                    heightPx.impulse(-dp(68f))
                    offsetY.impulse(dp(14f))
                }
            }
        }
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(autoHideRunnable)
        handler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
    }
}
