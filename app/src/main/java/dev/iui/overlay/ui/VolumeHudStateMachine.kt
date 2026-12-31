package dev.iui.overlay.ui

import android.os.Handler
import android.os.Looper
import kotlin.math.abs

/**
 * 120fps video-calibrated iOS volume HUD state machine & viscoelastic physics.
 *
 * Measured ground truth from 6 real `dev.idroid.panel` recordings:
 * - Full 0 <-> 100% sweep: ~630ms (42ms/step × 16 steps => 1.587 bar/s).
 * - Haptic ticks: 8 ticks per full sweep (~90ms apart, every 2 steps).
 * - WIDE -> NARROW width shrink: ~100ms, centered around 0.0367*W.
 * - Normal hold: Up expands height +6% (1.06×), Down compresses -6% (0.94×).
 * - Hold at 100% (or 0%): **one-sided viscous polymer stretch** over ~560ms:
 *   - Up: top stretches UP by -0.025*H while trailing bottom creeps UP -0.008*H.
 *   - Down: bottom stretches DOWN by +0.021*H while trailing top creeps DOWN +0.007*H.
 *   - Release snaps cleanly back in ~160ms.
 * - Single-tap 99->100 / 1->0 ("咕咚"): NO black mask; wide capsule gently swells
 *   (+11% width, +5% height) and settles smoothly over ~700ms.
 */
class VolumeHudStateMachine(
    private val density: Float,
    private val wideWidthPx: Float,
    private val narrowWidthPx: Float,
    private val narrowHoldWidthPx: Float,
    private val overshootWidthPx: Float,
    private val dragWidthPx: Float,
    private val baseHeightPxValue: Float,
    private val wideCenterX: Float,
    private val narrowCenterX: Float,
    private val dragCenterX: Float,
    private val screenHeightPx: Float,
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
        // Derived from 16 steps over ~630ms measured real iOS sweep
        private const val NOMINAL_FILL_VELOCITY = 1f / 0.630f // ≈ 1.587 bar/s
    }

    private fun dp(v: Float): Float = v * density

    private val hiddenCenterX = -(wideWidthPx * 0.65f + dp(12f))

    // Measured one-sided polymer stretch displacements (relative to screen height)
    private val stretchLeadUpPx = screenHeightPx * 0.025f     // top stretches UP 0.025H
    private val stretchTrailUpPx = screenHeightPx * 0.008f    // bottom creeps UP 0.008H
    private val stretchLeadDownPx = screenHeightPx * 0.021f   // bottom stretches DOWN 0.021H
    private val stretchTrailDownPx = screenHeightPx * 0.007f  // top creeps DOWN 0.007H

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { hide() }

    var mode: Mode = Mode.HIDDEN
        private set

    private var isHolding: Boolean = false
    private var holdingIsUp: Boolean = false
    private var hitBoundaryNow: Boolean = false
    private var wasAtBoundary: Boolean = false
    private var wasStrained: Boolean = false

    // Core geometry springs (weighted Liquid Glass feel)
    val widthPx = SpringValue(wideWidthPx, stiffness = 340f, dampingRatio = 0.88f)
    val heightPx = SpringValue(baseHeightPxValue, stiffness = 260f, dampingRatio = 0.88f)
    val centerX = SpringValue(hiddenCenterX, stiffness = 340f, dampingRatio = 0.89f)
    val offsetY = SpringValue(0f, stiffness = 250f, dampingRatio = 0.88f)

    // Tuned for 42ms/step continuous glassy liquid sweep (tracks 630ms 0->100% seamlessly)
    val fill = SpringValue(0.5f, stiffness = 620f, dampingRatio = 0.96f, epsilon = 0.0005f)

    // Viscoelastic polymer net strain: 0 = relaxed, +1 = max UP hold stretch, -1 = max DOWN hold stretch
    private val polymerStrain = SpringValue(0f, stiffness = 68f, dampingRatio = 0.94f, epsilon = 0.002f)

    val alpha = SpringValue(0f, stiffness = 280f, dampingRatio = 0.94f)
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
        val impactVelocity = abs(fill.velocity)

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

        val enteringBoundary = hitBoundary && !wasAtBoundary
        wasAtBoundary = hitBoundary
        hitBoundaryNow = hitBoundary

        highlight.target = if (isHoldRepeat) 0.48f else 0.74f
        highlight.impulse(if (isUp) 1.2f else 0.8f)

        applyGeometryTargets(
            isUp = isUp,
            isPressed = isHoldRepeat,
            hitBoundary = hitBoundary,
            enteringBoundary = enteringBoundary,
            impactFillVelocity = impactVelocity,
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

        // Real iOS narrows into the sleek active hold strip (~0.038–0.040W) while holding
        if (mode != Mode.DRAGGING) {
            mode = Mode.NARROW
        }
        applyGeometryTargets(
            isUp = isUp,
            isPressed = true,
            hitBoundary = hitBoundaryNow,
            enteringBoundary = false,
            impactFillVelocity = abs(fill.velocity),
            impulseTap = false
        )
        scheduleAutoHide()
        onWakeLoop()
    }

    fun onKeyReleased(isUp: Boolean) {
        isHolding = false
        hitBoundaryNow = false
        wasAtBoundary = false
        onMaskTargetChanged(0f, 0f, if (isUp) maskOffsetUpYPx else maskOffsetDownYPx)
        highlight.target = 0f

        // Crisp ~160ms release recovery from polymer hold stretch (measured in 081615 & 082215)
        polymerStrain.stiffness = 280f
        polymerStrain.dampingRatio = 0.90f
        polymerStrain.target = 0f

        if (mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
            widthPx.target = currentBaseWidthPx(pressed = false)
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
        wasAtBoundary = false
        polymerStrain.target = 0f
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
        polymerStrain.stiffness = 260f
        polymerStrain.dampingRatio = 0.88f
        when {
            rawRatio < 0f -> {
                val f = (-rawRatio).coerceAtMost(0.35f) / 0.35f
                polymerStrain.target = -f * 0.85f
            }
            rawRatio > 1f -> {
                val f = (rawRatio - 1f).coerceAtMost(0.35f) / 0.35f
                polymerStrain.target = f * 0.85f
            }
            else -> {
                polymerStrain.target = 0f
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
            polymerStrain.stiffness = 240f
            polymerStrain.dampingRatio = 0.90f
            polymerStrain.target = 0f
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
        wasAtBoundary = false
        mode = Mode.HIDDEN
        alpha.target = 0f
        highlight.target = 0f
        polymerStrain.target = 0f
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
        wasAtBoundary = false
        wasStrained = false
        mode = Mode.HIDDEN
        alpha.snapTo(0f)
        highlight.snapTo(0f)
        polymerStrain.snapTo(0f)
        centerX.snapTo(hiddenCenterX)
        offsetY.snapTo(0f)
        widthPx.snapTo(wideWidthPx)
        heightPx.snapTo(baseHeightPxValue)
        onMaskTargetChanged(0f, 0f, 0f)
        onTouchabilityChanged(false)
    }

    fun stepAll(dtSeconds: Float): Boolean {
        var moving = false
        moving = fill.step(dtSeconds) || moving
        moving = polymerStrain.step(dtSeconds) || moving

        val s = polymerStrain.value
        val absS = abs(s).coerceIn(0f, 1.25f)
        if (absS > 0.002f) {
            wasStrained = true
            val isUpStrain = s > 0f
            val baseW = currentBaseWidthPx(pressed = isHolding)
            val baseCX = currentBaseCenterX()

            // One-sided pinned polymer deformation matching 120fps iOS video captures:
            // - At 100% (Up): top shoots UP -0.025H, bottom creeps UP -0.008H
            // - At 0% (Down): bottom shoots DOWN +0.021H, top creeps DOWN +0.007H
            val deltaTop: Float
            val deltaBot: Float
            if (isUpStrain) {
                deltaTop = -stretchLeadUpPx * absS
                deltaBot = -stretchTrailUpPx * absS
            } else {
                deltaTop = stretchTrailDownPx * absS
                deltaBot = stretchLeadDownPx * absS
            }
            val restTop = -baseHeightPxValue * 0.5f
            val restBot = baseHeightPxValue * 0.5f
            val curTop = restTop + deltaTop
            val curBot = restBot + deltaBot

            val targetH = (curBot - curTop).coerceAtLeast(baseHeightPxValue * 0.90f)
            val targetOY = (curTop + curBot) * 0.5f

            val thinMix = absS.coerceIn(0f, 1f)
            val targetW = (baseW + (overshootWidthPx - baseW) * thinMix * 0.70f)
                .coerceAtLeast(overshootWidthPx)
            val targetCX = baseCX + (narrowCenterX - baseCX) * thinMix

            widthPx.target = targetW
            heightPx.target = targetH
            centerX.target = targetCX
            offsetY.target = targetOY
        } else if (wasStrained) {
            wasStrained = false
            if (mode != Mode.HIDDEN) {
                widthPx.target = currentBaseWidthPx(pressed = isHolding)
                heightPx.target = if (mode == Mode.DRAGGING) baseHeightPxValue * 1.03f else baseHeightPxValue
                centerX.target = currentBaseCenterX()
                offsetY.target = 0f
            }
        }

        moving = widthPx.step(dtSeconds) || moving
        moving = heightPx.step(dtSeconds) || moving
        moving = centerX.step(dtSeconds) || moving
        moving = offsetY.step(dtSeconds) || moving
        moving = alpha.step(dtSeconds) || moving
        moving = highlight.step(dtSeconds) || moving
        return moving
    }

    fun destroy() {
        handler.removeCallbacks(autoHideRunnable)
    }

    private fun currentBaseWidthPx(pressed: Boolean): Float {
        return when (mode) {
            Mode.WIDE -> wideWidthPx
            Mode.NARROW -> if (pressed) narrowHoldWidthPx else narrowWidthPx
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
        enteringBoundary: Boolean,
        impactFillVelocity: Float,
        impulseTap: Boolean
    ) {
        val baseW = currentBaseWidthPx(pressed = isPressed)
        val baseCX = currentBaseCenterX()
        val baseH = baseHeightPxValue

        if (hitBoundary) {
            val dir = if (isUp) 1f else -1f
            val speedNorm = (impactFillVelocity / NOMINAL_FILL_VELOCITY).coerceIn(0f, 1.35f)

            if (isPressed) {
                // Slow, viscous ~560ms polymer elongation while continuously pushing into 100% / 0%
                polymerStrain.stiffness = 68f
                polymerStrain.dampingRatio = 0.94f
                polymerStrain.target = dir * 1.0f
                if (enteringBoundary) {
                    // Transfer real incoming liquid momentum into the stretchy wall!
                    polymerStrain.impulse(dir * (0.9f + speedNorm * 1.8f).coerceAtMost(3.2f))
                }
            } else {
                // Single-tap "咕咚" into 100% / 0% (measured in 99to100_20261231_082027.mp4):
                // Wide capsule swells softly (+11% width, ~+5% height) and settles over ~700ms!
                if (mode == Mode.WIDE) {
                    widthPx.target = wideWidthPx
                    heightPx.target = baseH
                    centerX.target = wideCenterX
                    offsetY.target = 0f
                    widthPx.impulse(wideWidthPx * 2.1f)
                    heightPx.impulse(baseH * 0.95f)
                    offsetY.impulse(if (isUp) -dp(16f) else dp(16f))
                } else {
                    polymerStrain.stiffness = 110f
                    polymerStrain.dampingRatio = 0.90f
                    polymerStrain.target = 0f
                    polymerStrain.impulse(dir * (1.4f + speedNorm * 1.4f).coerceAtMost(2.8f))
                }
            }
            return
        }

        // Not at boundary: smoothly relax polymer strain
        polymerStrain.stiffness = 220f
        polymerStrain.dampingRatio = 0.90f
        polymerStrain.target = 0f

        centerX.target = baseCX
        offsetY.target = 0f

        if (isPressed) {
            // Measured real iOS hold scale: Up expands +6%, Down compresses -6%
            if (isUp) {
                widthPx.target = baseW
                heightPx.target = baseH * 1.06f
            } else {
                widthPx.target = baseW * 0.94f
                heightPx.target = baseH * 0.94f
            }
        } else {
            widthPx.target = baseW
            heightPx.target = baseH
            if (impulseTap) {
                if (isUp) {
                    heightPx.impulse(dp(58f))
                    offsetY.impulse(-dp(12f))
                } else {
                    heightPx.impulse(-dp(54f))
                    offsetY.impulse(dp(12f))
                }
            }
        }
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(autoHideRunnable)
        handler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
    }
}
