package dev.iui.overlay.ui

import android.os.Handler
import android.os.Looper

/**
 * State machine & spring targets faithfully modeling iOS volume HUD physics:
 *
 * - First press from HIDDEN -> pops into WIDE (full-width) capsule.
 * - Subsequent press before auto-retract (~2s) -> shrinks to NARROW pill.
 * - Volume Down tap/hold -> momentary shrink/compress; sustained hold reveals
 *   the recessed black left-edge mask.
 * - Volume Up tap/hold -> momentary slight expand; sustained hold reveals
 *   the recessed black left-edge mask.
 * - Overshoot at 0% (Down) or 100% (Up) -> stretches/pokes vertically past end
 *   while becoming thinnest (volume-preserving squash & stretch).
 * - Direct touch drag -> widens smoothly, tracks ratio 0..1 with rubber-band.
 * - Auto-retract after 2s idle.
 */
class VolumeHudStateMachine(
    private val density: Float,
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

        private const val WIDE_WIDTH_DP = 17f
        private const val NARROW_WIDTH_DP = 7.5f
        private const val DRAG_WIDTH_DP = 21f
        private const val BASE_HEIGHT_DP = 158f
        private const val REST_MARGIN_LEFT_DP = 11f
        private const val HIDDEN_OFFSET_X_DP = -26f
        private const val OVERSHOOT_OFFSET_Y_DP = 13f
        private const val MASK_MAX_DEPTH_DP = 10.5f
    }

    private fun dp(v: Float): Float = v * density

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { hide() }

    var mode: Mode = Mode.HIDDEN
        private set

    private var isHolding: Boolean = false
    private var holdingIsUp: Boolean = false
    private var hitBoundaryNow: Boolean = false

    val widthPx = SpringValue(dp(WIDE_WIDTH_DP), stiffness = 460f, dampingRatio = 0.78f)
    val heightPx = SpringValue(dp(BASE_HEIGHT_DP), stiffness = 440f, dampingRatio = 0.76f)
    val offsetX = SpringValue(dp(HIDDEN_OFFSET_X_DP), stiffness = 420f, dampingRatio = 0.80f)
    val offsetY = SpringValue(0f, stiffness = 480f, dampingRatio = 0.68f)
    val fill = SpringValue(0.5f, stiffness = 520f, dampingRatio = 0.86f)
    val alpha = SpringValue(0f, stiffness = 360f, dampingRatio = 0.92f)
    val highlight = SpringValue(0f, stiffness = 320f, dampingRatio = 0.85f)

    fun baseHeightPx(): Float = dp(BASE_HEIGHT_DP)
    fun maxWidthPx(): Float = dp(DRAG_WIDTH_DP)
    fun restMarginLeftPx(): Float = dp(REST_MARGIN_LEFT_DP)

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
        offsetX.target = dp(REST_MARGIN_LEFT_DP)

        scheduleAutoHide()
        onWakeLoop()
    }

    fun onHoldStarted(isUp: Boolean) {
        if (mode == Mode.HIDDEN) return
        isHolding = true
        holdingIsUp = isUp
        onMaskTargetChanged(dp(MASK_MAX_DEPTH_DP), 1f)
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
            // Return smoothly to clean resting width/height
            val baseW = currentBaseWidthPx()
            widthPx.target = baseW
            heightPx.target = dp(BASE_HEIGHT_DP)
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
        offsetX.target = dp(REST_MARGIN_LEFT_DP + 2f)
        widthPx.target = dp(DRAG_WIDTH_DP)
        heightPx.target = dp(BASE_HEIGHT_DP) * 1.03f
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
                heightPx.target = dp(BASE_HEIGHT_DP) * (1.03f + over * 0.22f)
                widthPx.target = dp(DRAG_WIDTH_DP) * (1f - over * 0.55f)
            }
            rawRatio > 1f -> {
                val over = (rawRatio - 1f).coerceAtMost(0.35f)
                offsetY.target = -dp(OVERSHOOT_OFFSET_Y_DP) * (over / 0.35f)
                heightPx.target = dp(BASE_HEIGHT_DP) * (1.03f + over * 0.22f)
                widthPx.target = dp(DRAG_WIDTH_DP) * (1f - over * 0.55f)
            }
            else -> {
                offsetY.target = 0f
                heightPx.target = dp(BASE_HEIGHT_DP) * 1.03f
                widthPx.target = dp(DRAG_WIDTH_DP)
            }
        }
        onWakeLoop()
    }

    fun onDragEnd() {
        if (mode == Mode.DRAGGING) {
            mode = Mode.WIDE
            widthPx.target = dp(WIDE_WIDTH_DP)
            heightPx.target = dp(BASE_HEIGHT_DP)
            offsetX.target = dp(REST_MARGIN_LEFT_DP)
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
        offsetX.target = dp(HIDDEN_OFFSET_X_DP)
        offsetY.target = 0f
        heightPx.target = dp(BASE_HEIGHT_DP) * 0.94f
        widthPx.target = dp(NARROW_WIDTH_DP)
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
        offsetX.snapTo(dp(HIDDEN_OFFSET_X_DP))
        offsetY.snapTo(0f)
        widthPx.snapTo(dp(WIDE_WIDTH_DP))
        heightPx.snapTo(dp(BASE_HEIGHT_DP))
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
            Mode.WIDE -> dp(WIDE_WIDTH_DP)
            Mode.NARROW -> dp(NARROW_WIDTH_DP)
            Mode.DRAGGING -> dp(DRAG_WIDTH_DP)
            Mode.HIDDEN -> dp(WIDE_WIDTH_DP)
        }
    }

    private fun applyGeometryTargets(
        isUp: Boolean,
        isPressed: Boolean,
        hitBoundary: Boolean,
        impulseTap: Boolean
    ) {
        val baseW = currentBaseWidthPx()
        val baseH = dp(BASE_HEIGHT_DP)

        if (hitBoundary) {
            // Rubber-band poke at 0% (Down) or 100% (Up): thinnest width + stretch past end
            widthPx.target = dp(NARROW_WIDTH_DP) * 0.72f
            heightPx.target = baseH * 1.09f
            offsetY.target = if (isUp) -dp(OVERSHOOT_OFFSET_Y_DP) else dp(OVERSHOOT_OFFSET_Y_DP)
            if (impulseTap) {
                offsetY.impulse(if (isUp) -dp(135f) else dp(135f))
                widthPx.impulse(-dp(36f))
            }
            return
        }

        offsetY.target = 0f

        if (isPressed) {
            // Sustained hold state: Volume Down stays compressed, Volume Up slightly expanded
            if (isUp) {
                widthPx.target = baseW * 1.08f
                heightPx.target = baseH * 1.04f
            } else {
                widthPx.target = baseW * 0.88f
                heightPx.target = baseH * 0.93f
            }
        } else {
            // Tap state settles cleanly while receiving a tactile velocity impulse
            widthPx.target = baseW
            heightPx.target = baseH
            if (impulseTap) {
                if (isUp) {
                    widthPx.impulse(dp(55f))
                    heightPx.impulse(dp(190f))
                    offsetY.impulse(-dp(28f))
                } else {
                    widthPx.impulse(-dp(45f))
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
