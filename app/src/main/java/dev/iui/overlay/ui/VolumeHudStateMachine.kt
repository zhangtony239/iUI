package dev.iui.overlay.ui

import android.os.Handler
import android.os.Looper
import kotlin.math.abs
import kotlin.math.exp

/**
 * 120fps curve-fitted iOS volume HUD state machine.
 *
 * Key findings from fitting real `dev.idroid.panel` 120fps frame trajectories:
 * - Max/mute hold stretch follows a sharp-launch exponential curve:
 *   `1 - exp(-t / 0.180)` (RMSE = 0.0138 vs 0.0754 for 2nd-order crit-damped).
 *   That instant initial velocity followed by asymptotic viscous creep is what
 *   makes the capsule feel like a fast ball decelerating into a taut polymer wall
 *   — cascading a spring into another spring kills that initial snap!
 * - `99->100` / `1->0` wide "咕咚" swell fits `tau = 0.105s` (+12% width).
 * - Measured inner bright core widths (excluding outer glow):
 *   - `WIDE`: ~0.115*W (swells to ~0.128*W on 99->100)
 *   - `NARROW` idle: ~0.024*W, holding: ~0.020*W
 *   - `OVERSHOOT` max stretch: ~0.0111*W (12px/1080px, centerX = 0.0366*W)
 * - Full 0 <-> 100% sweep: ~630ms (42ms/step × 16), 8 haptic ticks (~90ms apart).
 */
class VolumeHudStateMachine(
    private val density: Float,
    private val wideWidthPx: Float,
    private val narrowWidthPx: Float,
    private val narrowHoldWidthPx: Float,
    private val overshootWidthPx: Float,
    private val dragWidthPx: Float,
    private val baseHeightPxValue: Float,
    private val wideLeftPx: Float,
    private val narrowGapPx: Float,
    private val dragCenterX: Float,
    private val screenHeightPx: Float,
    private val maskMaxDepthPx: Float,
    private val onWakeLoop: () -> Unit,
    private val onMaskTargetsChanged: (depthUpPx: Float, depthDownPx: Float) -> Unit,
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

        // Exact curve-fitted time constants from 120fps iOS video captures
        private const val TAU_STRETCH_IN = 0.180f    // RMSE = 0.0138 on 082215 max hold
        private const val TAU_STRETCH_OUT = 0.068f   // ~160ms clean release snap-back
        private const val TAU_DRAG_STRETCH_IN = 0.055f
        private const val TAU_DRAG_STRETCH_OUT = 0.085f
        private const val TAU_LABEL_IN = 0.070f
        private const val TAU_LABEL_OUT = 0.095f
        private const val TAU_WIDE_SWELL_IN = 0.105f // RMSE = 0.0267 on 082027 99->100
        private const val TAU_WIDE_SWELL_OUT = 0.220f
        private const val TAU_GEOMETRY_SNAP = 0.055f // crisp ~100ms WIDE <-> NARROW

        private const val SETTLE_EPS = 0.0015f
    }

    private fun dp(v: Float): Float = v * density
    private fun expApproach(cur: Float, target: Float, dt: Float, tau: Float): Float {
        val factor = 1f - exp((-dt / tau.coerceAtLeast(0.005f)).toDouble()).toFloat()
        return cur + (target - cur) * factor
    }

    private val hiddenCenterX = -(wideWidthPx * 0.65f + dp(12f))
    private val hiddenLeftPx = hiddenCenterX - wideWidthPx * 0.5f

    // Exact measured one-sided polymer stretch displacements (relative to screen height)
    private val stretchLeadUpPx = screenHeightPx * 0.025f     // top stretches UP -0.025H
    private val stretchTrailUpPx = screenHeightPx * 0.008f    // bottom creeps UP -0.008H
    private val stretchLeadDownPx = screenHeightPx * 0.021f   // bottom stretches DOWN +0.021H
    private val stretchTrailDownPx = screenHeightPx * 0.007f  // top creeps DOWN +0.007H

    // Touch-drag overscroll stretch (calibrated from real iOS comparison screenshots):
    // stays centered on dragCenterX (zero left squeeze), volume-preserving ~6.8% symmetric squash,
    // gentle shift along the vertical axis (lead +10.5% baseH, trail +3.8% baseH).
    private val dragStretchLeadPx = baseHeightPxValue * 0.105f
    private val dragStretchTrailPx = baseHeightPxValue * 0.038f

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { hide() }

    var mode: Mode = Mode.HIDDEN
        private set

    private var isHolding: Boolean = false
    private var holdingIsUp: Boolean = false
    private var hitBoundaryNow: Boolean = false

    // Direct zero-lag animated base state (exposed as SpringValue-compatible holders)
    val widthPx = SpringValue(wideWidthPx, stiffness = 420f, dampingRatio = 0.90f)
    val heightPx = SpringValue(baseHeightPxValue, stiffness = 420f, dampingRatio = 0.90f)
    val centerX = SpringValue(hiddenCenterX, stiffness = 420f, dampingRatio = 0.90f)
    val offsetY = SpringValue(0f, stiffness = 420f, dampingRatio = 0.90f)

    // Smooth liquid fill tracking 42ms/step continuous 630ms sweep
    val fill = SpringValue(0.5f, stiffness = 780f, dampingRatio = 0.97f, epsilon = 0.0005f)
    val alpha = SpringValue(0f, stiffness = 360f, dampingRatio = 0.95f)
    val highlight = SpringValue(0f, stiffness = 300f, dampingRatio = 0.92f)

    // Direct exponential strain: +1 = max UP hold, -1 = max DOWN hold, 0 = relaxed (hardware keys)
    private var strain: Float = 0f
    private var strainTarget: Float = 0f

    // Dedicated centered rubbery strain for touch-dragging past 0% / 100% (no left-edge shrink)
    private var dragStrain: Float = 0f
    private var dragStrainTarget: Float = 0f

    // Fade factor (0..1) for the "音量" label displayed above the capsule during touch-dragging
    private var dragLabelAlpha: Float = 0f
    private var dragLabelAlphaTarget: Float = 0f

    // Direct exponential swell for wide 99->100 / 1->0 "咕咚" tap (+1 = peak swell)
    private var wideSwell: Float = 0f
    private var wideSwellTarget: Float = 0f
    private var wideSwellDir: Float = 1f

    // Base geometry (without strain/swell overlays) — left edge tracks mask depth rigidly in NARROW mode
    private var baseCurW: Float = wideWidthPx
    private var baseCurH: Float = baseHeightPxValue
    private var baseCurLeft: Float = hiddenLeftPx

    private var baseTargetW: Float = wideWidthPx
    private var baseTargetH: Float = baseHeightPxValue
    private var baseTargetLeft: Float = hiddenLeftPx

    // Live black bezel recess depth (0..maskMaxDepthPx) pushed from RecessedMaskOverlayView
    private var liveMaskDepthPx: Float = 0f
    private var prevLiveMaskDepthPx: Float = 0f

    fun setLiveMaskDepth(depthPx: Float) {
        val clamped = depthPx.coerceAtLeast(0f)
        if (clamped == liveMaskDepthPx) return
        liveMaskDepthPx = clamped
        if (mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
            baseTargetLeft = currentBaseLeftPx()
            onWakeLoop()
        }
    }

    fun baseHeightPx(): Float = baseHeightPxValue
    fun wideWidthPx(): Float = wideWidthPx
    fun narrowWidthPx(): Float = narrowWidthPx
    fun dragWidthPx(): Float = dragWidthPx
    fun maxWidthPx(): Float = dragWidthPx
    fun labelAlpha(): Float = dragLabelAlpha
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
        highlight.target = if (isHoldRepeat) 0.48f else 0.78f
        highlight.impulse(if (isUp) 1.3f else 0.85f)

        applyTargets(isUp = isUp, isPressed = isHoldRepeat, hitBoundary = hitBoundary)

        alpha.target = 1f
        scheduleAutoHide()
        onWakeLoop()
    }

    fun onHoldStarted(isUp: Boolean) {
        if (mode == Mode.HIDDEN) return
        isHolding = true
        holdingIsUp = isUp
        if (isUp) {
            onMaskTargetsChanged(maskMaxDepthPx, 0f)
        } else {
            onMaskTargetsChanged(0f, maskMaxDepthPx)
        }
        if (mode != Mode.DRAGGING) {
            mode = Mode.NARROW
        }
        applyTargets(isUp = isUp, isPressed = true, hitBoundary = hitBoundaryNow)
        scheduleAutoHide()
        onWakeLoop()
    }

    fun onKeyReleased(isUp: Boolean) {
        isHolding = false
        hitBoundaryNow = false
        onMaskTargetsChanged(0f, 0f)
        highlight.target = 0f

        strainTarget = 0f
        wideSwellTarget = 0f

        if (mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
            baseTargetW = currentBaseWidthPx(pressed = false)
            baseTargetLeft = currentBaseLeftPx()
            baseTargetH = baseHeightPxValue
            scheduleAutoHide()
            onWakeLoop()
        }
    }

    fun onDragStart(initialVolume: Float? = null) {
        handler.removeCallbacks(autoHideRunnable)
        mode = Mode.DRAGGING
        strainTarget = 0f
        dragStrainTarget = 0f
        dragLabelAlphaTarget = 1f
        wideSwellTarget = 0f
        if (initialVolume != null) {
            fill.target = initialVolume.coerceIn(0f, 1f)
        }
        onTouchabilityChanged(true)
        alpha.target = 1f
        baseTargetW = dragWidthPx
        baseTargetLeft = dragCenterX - dragWidthPx * 0.5f
        baseTargetH = baseHeightPxValue * 1.03f
        highlight.target = 0.65f
        onMaskTargetsChanged(0f, 0f)
        onWakeLoop()
    }

    fun onDragScrub(normalizedVolume: Float, rawRatio: Float) {
        fill.target = normalizedVolume
        dragStrainTarget = when {
            rawRatio < 0f -> {
                val over = -rawRatio
                -(1f - exp((-over / 0.30f).toDouble()).toFloat())
            }
            rawRatio > 1f -> {
                val over = rawRatio - 1f
                1f - exp((-over / 0.30f).toDouble()).toFloat()
            }
            else -> 0f
        }
        onWakeLoop()
    }

    fun onDragEnd() {
        if (mode == Mode.DRAGGING) {
            mode = Mode.WIDE
            strainTarget = 0f
            dragStrainTarget = 0f
            dragLabelAlphaTarget = 0f
            baseTargetW = wideWidthPx
            baseTargetLeft = maxOf(wideLeftPx, liveMaskDepthPx + narrowGapPx)
            baseTargetH = baseHeightPxValue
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
        strainTarget = 0f
        dragStrainTarget = 0f
        dragLabelAlphaTarget = 0f
        wideSwellTarget = 0f
        baseTargetW = narrowWidthPx
        baseTargetLeft = hiddenCenterX - narrowWidthPx * 0.5f
        baseTargetH = baseHeightPxValue * 0.94f
        onMaskTargetsChanged(0f, 0f)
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
        strain = 0f
        strainTarget = 0f
        dragStrain = 0f
        dragStrainTarget = 0f
        dragLabelAlpha = 0f
        dragLabelAlphaTarget = 0f
        wideSwell = 0f
        wideSwellTarget = 0f
        baseCurW = wideWidthPx
        baseTargetW = wideWidthPx
        baseCurH = baseHeightPxValue
        baseTargetH = baseHeightPxValue
        baseCurLeft = hiddenLeftPx
        baseTargetLeft = hiddenLeftPx
        liveMaskDepthPx = 0f
        prevLiveMaskDepthPx = 0f
        widthPx.snapTo(wideWidthPx)
        heightPx.snapTo(baseHeightPxValue)
        centerX.snapTo(hiddenCenterX)
        offsetY.snapTo(0f)
        onMaskTargetsChanged(0f, 0f)
        onTouchabilityChanged(false)
    }

    fun stepAll(dtSeconds: Float): Boolean {
        val dt = dtSeconds.coerceIn(0.001f, 0.032f)
        var moving = false

        moving = fill.step(dt) || moving
        moving = alpha.step(dt) || moving
        moving = highlight.step(dt) || moving

        // 1. Direct exponential base geometry (~100ms WIDE <-> NARROW, zero extra phase lag)
        // Track exact frame-by-frame mask depth delta so NARROW pill keeps a constant gap from the black recess
        val maskDelta = liveMaskDepthPx - prevLiveMaskDepthPx
        prevLiveMaskDepthPx = liveMaskDepthPx
        if (mode == Mode.NARROW && maskDelta != 0f) {
            baseCurLeft += maskDelta
            baseTargetLeft = currentBaseLeftPx()
        } else if (mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
            baseTargetLeft = currentBaseLeftPx()
        }

        val geoTau = if (mode == Mode.HIDDEN) 0.090f else TAU_GEOMETRY_SNAP
        baseCurW = expApproach(baseCurW, baseTargetW, dt, geoTau)
        baseCurH = expApproach(baseCurH, baseTargetH, dt, geoTau)
        baseCurLeft = expApproach(baseCurLeft, baseTargetLeft, dt, geoTau)

        if (mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
            val minLeft = liveMaskDepthPx + narrowGapPx
            if (baseCurLeft < minLeft) {
                baseCurLeft = minLeft
            }
        }

        if (abs(baseCurW - baseTargetW) < 0.08f) baseCurW = baseTargetW else moving = true
        if (abs(baseCurH - baseTargetH) < 0.08f) baseCurH = baseTargetH else moving = true
        if (abs(baseCurLeft - baseTargetLeft) < 0.08f) baseCurLeft = baseTargetLeft else moving = true

        // 2. Direct curve-fitted exponential polymer stretch (hardware keys, RMSE = 0.0138 match!)
        val strainTau = if (abs(strainTarget) > abs(strain)) TAU_STRETCH_IN else TAU_STRETCH_OUT
        strain = expApproach(strain, strainTarget, dt, strainTau)
        if (abs(strain - strainTarget) < SETTLE_EPS) strain = strainTarget else moving = true

        // 2b. Touch-drag centered rubbery overscroll + "音量" label fade
        val dragStrainTau = if (abs(dragStrainTarget) > abs(dragStrain)) TAU_DRAG_STRETCH_IN else TAU_DRAG_STRETCH_OUT
        dragStrain = expApproach(dragStrain, dragStrainTarget, dt, dragStrainTau)
        if (abs(dragStrain - dragStrainTarget) < SETTLE_EPS) dragStrain = dragStrainTarget else moving = true

        val labelTau = if (dragLabelAlphaTarget > dragLabelAlpha) TAU_LABEL_IN else TAU_LABEL_OUT
        dragLabelAlpha = expApproach(dragLabelAlpha, dragLabelAlphaTarget, dt, labelTau)
        if (abs(dragLabelAlpha - dragLabelAlphaTarget) < SETTLE_EPS) dragLabelAlpha = dragLabelAlphaTarget else moving = true

        // 3. Direct curve-fitted wide "咕咚" swell (tau = 0.105s up, 0.220s settle)
        if (wideSwellTarget > 0f && wideSwell >= wideSwellTarget * 0.94f) {
            wideSwellTarget = 0f
        }
        val swellTau = if (wideSwellTarget > wideSwell) TAU_WIDE_SWELL_IN else TAU_WIDE_SWELL_OUT
        wideSwell = expApproach(wideSwell, wideSwellTarget, dt, swellTau)
        if (abs(wideSwell - wideSwellTarget) < SETTLE_EPS) wideSwell = wideSwellTarget else moving = true

        // 4. Compose final rendered geometry directly — zero secondary spring lag!
        var outW = baseCurW
        var outH = baseCurH
        var outOY = 0f

        val absS = abs(strain).coerceIn(0f, 1.15f)
        if (absS > 0.0005f) {
            val isUpStrain = strain > 0f
            val deltaTop: Float
            val deltaBot: Float
            if (isUpStrain) {
                deltaTop = -stretchLeadUpPx * absS
                deltaBot = -stretchTrailUpPx * absS
            } else {
                deltaTop = stretchTrailDownPx * absS
                deltaBot = stretchLeadDownPx * absS
            }
            val restTop = -outH * 0.5f
            val restBot = outH * 0.5f
            val curTop = restTop + deltaTop
            val curBot = restBot + deltaBot

            outH = (curBot - curTop).coerceAtLeast(baseHeightPxValue * 0.90f)
            outOY = (curTop + curBot) * 0.5f

            val thinMix = absS.coerceIn(0f, 1f)
            // Full symmetric squeeze directly down to exact measured 0.0111*W core!
            // Left edge stays pinned at baseCurLeft (= liveMaskDepthPx + narrowGapPx in NARROW mode).
            outW = outW + (overshootWidthPx - outW) * thinMix
        }

        val absDS = abs(dragStrain).coerceIn(0f, 1.0f)
        if (absDS > 0.0005f) {
            val deltaTop: Float
            val deltaBot: Float
            if (dragStrain > 0f) {
                deltaTop = -dragStretchLeadPx * absDS
                deltaBot = -dragStretchTrailPx * absDS
            } else {
                deltaTop = dragStretchTrailPx * absDS
                deltaBot = dragStretchLeadPx * absDS
            }
            val restTop = -outH * 0.5f
            val restBot = outH * 0.5f
            val curTop = restTop + deltaTop
            val curBot = restBot + deltaBot

            outH = (curBot - curTop).coerceAtLeast(baseHeightPxValue * 0.90f)
            outOY += (curTop + curBot) * 0.5f
            // Keep centerX locked on dragCenterX; subtle symmetric volume-preserving squash (~6.8%)
            outW *= (1f - 0.068f * absDS)
        }

        // In DRAGGING mode anchor centerX so symmetric squash stays dead-center;
        // otherwise anchor left edge so narrow bar keeps constant gap from the black mask.
        val outCX = if (mode == Mode.DRAGGING) {
            baseCurLeft + baseCurW * 0.5f
        } else {
            baseCurLeft + outW * 0.5f
        }

        if (wideSwell > 0.0005f) {
            // 99->100 / 1->0 wide "咕咚": +12% width, +5% height, gentle directional lift
            outW *= (1f + 0.12f * wideSwell)
            outH *= (1f + 0.055f * wideSwell)
            outOY -= wideSwellDir * screenHeightPx * 0.0045f * wideSwell
        }

        widthPx.snapTo(outW)
        heightPx.snapTo(outH)
        centerX.snapTo(outCX)
        offsetY.snapTo(outOY)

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

    private fun currentBaseLeftPx(): Float {
        return when (mode) {
            Mode.WIDE -> maxOf(wideLeftPx, liveMaskDepthPx + narrowGapPx)
            Mode.NARROW -> liveMaskDepthPx + narrowGapPx
            Mode.DRAGGING -> dragCenterX - dragWidthPx * 0.5f
            Mode.HIDDEN -> hiddenLeftPx
        }
    }

    private fun applyTargets(isUp: Boolean, isPressed: Boolean, hitBoundary: Boolean) {
        val baseW = currentBaseWidthPx(pressed = isPressed)
        val baseH = baseHeightPxValue

        baseTargetLeft = currentBaseLeftPx()

        if (hitBoundary) {
            val dir = if (isUp) 1f else -1f
            if (isPressed) {
                // Direct τ=180ms fast-launch viscous stretch to 100% / 0% core bounds
                strainTarget = dir * 1.0f
                wideSwellTarget = 0f
                baseTargetW = baseW
                baseTargetH = baseH
            } else if (mode == Mode.WIDE) {
                // Wide 99->100 / 1->0 "咕咚" swell (NO black mask)
                strainTarget = 0f
                wideSwellDir = dir
                wideSwellTarget = 1.0f
                baseTargetW = wideWidthPx
                baseTargetH = baseH
            } else {
                // Quick narrow tap against wall: animate smoothly outward from current strain
                // (never teleport `strain` or set target back to 0 while the key is still down,
                // otherwise it jumps -> rebounds -> dives again when hold kicks in at 135ms!)
                strainTarget = dir * 0.65f
                wideSwellTarget = 0f
                baseTargetW = baseW
                baseTargetH = baseH
            }
            return
        }

        strainTarget = 0f
        wideSwellTarget = 0f

        if (isPressed) {
            // Active hold: Up expands +6%, Down compresses -6%
            if (isUp) {
                baseTargetW = baseW
                baseTargetH = baseH * 1.06f
            } else {
                baseTargetW = baseW * 0.88f
                baseTargetH = baseH * 0.94f
            }
        } else {
            baseTargetW = baseW
            baseTargetH = baseH
        }
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(autoHideRunnable)
        handler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
    }
}
