package dev.iui.overlay.ui

import android.os.Handler
import android.os.Looper
import kotlin.math.abs

/**
 * Physically coupled iOS volume HUD state machine & damped spring engine.
 *
 * Volume cadence derived from real iOS (`dev.idroid.panel`) measurements:
 * - 16 notches at 90ms repeat interval => nominal liquid velocity `0.694 bar/s`.
 *
 * Boundary overshoot models a "soccer ball hitting a viscoelastic polymer net":
 * - Tracks live liquid momentum (`fill.velocity`) right at 0% / 100% impact.
 * - Transfers that kinetic energy into a dimensionless polymer strain spring
 *   (`polymerStrain`: 0 = relaxed, +1 = max up stretch, -1 = max down stretch).
 * - Width, height (up to 1.18x measured), centerX (symmetrical around 0.0367*W),
 *   and vertical offset all derive cohesively from `polymerStrain` so the capsule
 *   deforms like one continuous incompressible piece of glass/polymer.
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
        // Derived from 1/16 step / 0.090s measured iOS hold interval
        private const val NOMINAL_FILL_VELOCITY = (1f / 16f) / 0.090f // ≈ 0.694 bar/s
        private const val MAX_POLYMER_STRETCH_RATIO = 0.18f // exact measured 1.18x height at full strain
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
    private var wasAtBoundary: Boolean = false
    private var wasStrained: Boolean = false

    // Core geometry springs (weighted, viscous glass feel)
    val widthPx = SpringValue(wideWidthPx, stiffness = 285f, dampingRatio = 0.88f)
    val heightPx = SpringValue(baseHeightPxValue, stiffness = 250f, dampingRatio = 0.88f)
    val centerX = SpringValue(hiddenCenterX, stiffness = 295f, dampingRatio = 0.89f)
    val offsetY = SpringValue(0f, stiffness = 240f, dampingRatio = 0.87f)

    // Smoothly tracks 90ms discrete notches into a continuous liquid wave with live velocity
    val fill = SpringValue(0.5f, stiffness = 480f, dampingRatio = 0.96f, epsilon = 0.0005f)

    // Viscoelastic polymer net strain: 0 = resting, +1 = max UP overshoot, -1 = max DOWN overshoot
    private val polymerStrain = SpringValue(0f, stiffness = 215f, dampingRatio = 0.86f, epsilon = 0.002f)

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

        // Soft viscoelastic polymer recovery on release
        polymerStrain.stiffness = 175f
        polymerStrain.dampingRatio = 0.92f
        polymerStrain.target = 0f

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
            polymerStrain.stiffness = 175f
            polymerStrain.dampingRatio = 0.92f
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

        // Continuously couple incompressible polymer deformation directly into geometry targets
        // whenever strain is active (non-zero) so width/height/centerX/offsetY move as one body.
        val s = polymerStrain.value
        val absS = abs(s).coerceIn(0f, 1.25f)
        if (absS > 0.002f) {
            wasStrained = true
            val baseW = currentBaseWidthPx()
            val baseCX = currentBaseCenterX()
            val stretchMix = absS.coerceIn(0f, 1.15f)
            val targetH = baseHeightPxValue * (1f + MAX_POLYMER_STRETCH_RATIO * stretchMix)
            val targetW = (baseW + (overshootWidthPx - baseW) * stretchMix.coerceIn(0f, 1f))
                .coerceAtLeast(overshootWidthPx * 0.92f)
            val targetCX = baseCX + (narrowCenterX - baseCX) * stretchMix.coerceIn(0f, 1f)
            val targetOY = -s * overshootOffsetYPx

            // Follow strain tightly with slight glassy lag
            widthPx.target = targetW
            heightPx.target = targetH
            centerX.target = targetCX
            offsetY.target = targetOY
        } else if (wasStrained) {
            wasStrained = false
            if (mode != Mode.HIDDEN) {
                widthPx.target = currentBaseWidthPx()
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
        enteringBoundary: Boolean,
        impactFillVelocity: Float,
        impulseTap: Boolean
    ) {
        val baseW = currentBaseWidthPx()
        val baseCX = currentBaseCenterX()
        val baseH = baseHeightPxValue

        if (hitBoundary) {
            val dir = if (isUp) 1f else -1f
            val speedNorm = (impactFillVelocity / NOMINAL_FILL_VELOCITY).coerceIn(0f, 1.4f)

            // Tune polymer elasticity for absorption (slightly firmer than recovery)
            polymerStrain.stiffness = 220f
            polymerStrain.dampingRatio = 0.85f

            if (isPressed) {
                // Continuous hold presses tautly into the polymer barrier
                polymerStrain.target = dir * 1.0f
                if (enteringBoundary) {
                    // Transfer actual incoming liquid momentum into the stretchy net!
                    val launchVel = (1.6f + speedNorm * 2.8f).coerceAtMost(4.8f)
                    polymerStrain.impulse(dir * launchVel)
                }
            } else {
                // Single tap against the wall: smaller momentum-coupled poke
                polymerStrain.target = dir * 0.62f
                val tapVel = (1.1f + speedNorm * 2.0f).coerceAtMost(3.4f)
                polymerStrain.impulse(dir * tapVel)
            }
            return
        }

        // Not at boundary: relax polymer net smoothly
        polymerStrain.stiffness = 195f
        polymerStrain.dampingRatio = 0.91f
        polymerStrain.target = 0f

        centerX.target = baseCX
        offsetY.target = 0f

        if (isPressed) {
            if (isUp) {
                widthPx.target = baseW * 1.045f
                heightPx.target = baseH * 1.032f
            } else {
                widthPx.target = baseW * 0.905f
                heightPx.target = baseH * 0.940f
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
