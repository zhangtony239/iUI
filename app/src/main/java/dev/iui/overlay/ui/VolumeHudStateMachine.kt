package dev.iui.overlay.ui

import android.os.Handler
import android.os.Looper

/**
 * State machine & spring targets faithfully modeling iOS volume HUD physics,
 * proportioned from the real screen dimensions (matching iPhone 14 layout):
 *
 * - First press from HIDDEN -> pops into WIDE (~11.6% screen width) capsule.
 * - Subsequent press before auto-retract (~2s) -> shrinks to NARROW pill (~2.6% width).
 * - Volume Down tap/hold -> momentary shrink/compress; sustained hold reveals
 *   the subtle flat recessed black left-edge mask.
 * - Volume Up tap/hold -> momentary slight expand; sustained hold reveals
 *   the subtle flat recessed black left-edge mask.
 * - Overshoot at 0% (Down) or 100% (Up) -> stretches/pokes vertically past end
 *   while becoming thinnest (volume-preserving squash & stretch).
 * - Direct touch drag -> widens smoothly, tracks ratio 0..1 with rubber-band.
 * - Auto-retract after 2s idle.
 */
class VolumeHudStateMachine(
    private val density: Float,
    private val wideWidthPx: Float,
    private val narrowWidthPx: Float,
    private val dragWidthPx: Float,
    private val baseHeightPxValue: Float,
    private val restMarginLeftPxValue: Float,
    private val maskMaxDepthPx: Float,
    private val onWakeLoop: () -> Unit,
    private val onMaskTargetChanged: (depthPx: Float, intensity: Float) -> Unit,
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
        private const val OVERSHOOT_OFFSET_Y_DP = 13f
    }

    private fun dp(v: Float): Float = v * density

    private val hiddenOffsetX = -(wideWidthPx + dp(18f))

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { hide() }

    var mode: Mode = Mode.HIDDEN
        private set

    private var isHolding: Boolean = false
    private var holdingIsUp: Boolean = false
    private var hitBoundaryNow: Boolean = false

    val widthPx = SpringValue(wideWidthPx, stiffness = 460f, dampingRatio = 0.78f)
    val heightPx = SpringValue(baseHeightPxValue, stiffness = 440f, dampingRatio = 0.76f)
    val offsetX = SpringValue(hiddenOffsetX, stiffness = 420f, dampingRatio = 0.80f)
    val offsetY = SpringValue(0f, stiffness = 480f, dampingRatio = 0.68f)
    val fill = SpringValue(0.5f, stiffness = 520f, dampingRatio = 0.86f)
    val alpha = SpringValue(0f, stiffness = 360f, dampingRatio = 0.92f)
    val highlight = SpringValue(0f, stiffness = 320f, dampingRatio = 0.85f)

    fun baseHeightPx(): Float = baseHeightPxValue
    fun wideWidthPx(): Float = wideWidthPx
    fun narrowWidthPx(): Float = narrowWidthPx
    fun maxWidthPx(): Float = dragWidthPx
    fun restMarginLeftPx(): Float = restMarginLeftPxValue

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
        highlight.target = if (isHoldRepeat) 0.55f else 0.85f
        highlight.impulse(if (isUp) 2.2f else 1.4f)

        applyGeometryTargets(
            isUp = isUp,
            isPressed = isHoldRepeat,
            hitBoundary = hitBoundary,
            impulseTap = !isHoldRepeat
        )

        alpha.target = 1f
        offsetX.target = restMarginLeftPxValue

        scheduleAutoHide()
        onWakeLoop()
    }

    fun onHoldStarted(isUp: Boolean) {
        if (mode == Mode.HIDDEN) return
        isHolding = true
        holdingIsUp = isUp
        onMaskTargetChanged(maskMaxDepthPx, 1f)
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
        onMaskTargetChanged(0f, 0f)
        highlight.target = 0f

        if (mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
            widthPx.target = currentBaseWidthPx()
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
        offsetX.target = restMarginLeftPxValue + dp(2f)
        widthPx.target = dragWidthPx
        heightPx.target = baseHeightPxValue * 1.03f
        highlight.target = 0.7f
        onMaskTargetChanged(0f, 0f)
        onWakeLoop()
    }

    fun onDragScrub(normalizedVolume: Float, rawRatio: Float) {
        fill.target = normalizedVolume
        when {
            rawRatio < 0f -> {
                val over = (-rawRatio).coerceAtMost(0.35f)
                offsetY.target = dp(OVERSHOOT_OFFSET_Y_DP) * (over / 0.35f)
                heightPx.target = baseHeightPxValue * (1.03f + over * 0.22f)
                widthPx.target = dragWidthPx * (1f - over * 0.55f)
            }
            rawRatio > 1f -> {
                val over = (rawRatio - 1f).coerceAtMost(0.35f)
                offsetY.target = -dp(OVERSHOOT_OFFSET_Y_DP) * (over / 0.35f)
                heightPx.target = baseHeightPxValue * (1.03f + over * 0.22f)
                widthPx.target = dragWidthPx * (1f - over * 0.55f)
            }
            else -> {
                offsetY.target = 0f
                heightPx.target = baseHeightPxValue * 1.03f
                widthPx.target = dragWidthPx
            }
        }
        onWakeLoop()
    }

    fun onDragEnd() {
        if (mode == Mode.DRAGGING) {
            mode = Mode.WIDE
            widthPx.target = wideWidthPx
            heightPx.target = baseHeightPxValue
            offsetX.target = restMarginLeftPxValue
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
        offsetX.target = hiddenOffsetX
        offsetY.target = 0f
        heightPx.target = baseHeightPxValue * 0.94f
        widthPx.target = narrowWidthPx
        onMaskTargetChanged(0f, 0f)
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
        offsetX.snapTo(hiddenOffsetX)
        offsetY.snapTo(0f)
        widthPx.snapTo(wideWidthPx)
        heightPx.snapTo(baseHeightPxValue)
        onMaskTargetChanged(0f, 0f)
        onTouchabilityChanged(false)
    }

    fun stepAll(dtSeconds: Float): Boolean {
        var moving = false
        moving = widthPx.step(dtSeconds) || moving
        moving = heightPx.step(dtSeconds) || moving
        moving = offsetX.step(dtSeconds) || moving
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

    private fun applyGeometryTargets(
        isUp: Boolean,
        isPressed: Boolean,
        hitBoundary: Boolean,
        impulseTap: Boolean
    ) {
        val baseW = currentBaseWidthPx()
        val baseH = baseHeightPxValue

        if (hitBoundary) {
            // Rubber-band poke at 0% (Down) or 100% (Up): thinnest width + stretch past end
            widthPx.target = narrowWidthPx * 0.68f
            heightPx.target = baseH * 1.09f
            offsetY.target = if (isUp) -dp(OVERSHOOT_OFFSET_Y_DP) else dp(OVERSHOOT_OFFSET_Y_DP)
            if (impulseTap) {
                offsetY.impulse(if (isUp) -dp(135f) else dp(135f))
                widthPx.impulse(-dp(40f))
            }
            return
        }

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
            // Tap state settles cleanly while receiving a tactile velocity impulse
            widthPx.target = baseW
            heightPx.target = baseH
            if (impulseTap) {
                if (isUp) {
                    widthPx.impulse(dp(65f))
                    heightPx.impulse(dp(190f))
                    offsetY.impulse(-dp(28f))
                } else {
                    widthPx.impulse(-dp(55f))
                    heightPx.impulse(-dp(180f))
                    offsetY.impulse(dp(28f))
                }
            }
        }
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(autoHideRunnable)
        handler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
    }
}
