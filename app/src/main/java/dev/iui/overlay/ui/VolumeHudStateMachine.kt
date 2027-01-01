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

        // Exact 2nd-order critically damped spring fitted from 120fps animation_speed_20261231_145112.mp4:
        // WIDE -> NARROW right edge fits ω = 15.0 rad/s (k = 225, ζ = 1.0), RMSE = 0.78px (vs old exp 55ms).
        private const val GEOMETRY_SPRING_K = 225f
        private const val GEOMETRY_SPRING_ZETA = 1.0f

        // Exact narrow slide-left retract fitted from 120fps animation_speed_20261231_145112.mp4 (f=215..230):
        // Locked width/height, alpha = 1.0 (no fade, no shrink), pure horizontal slide to just past x=0
        // following p^1.3 over 176ms (RMSE = 0.99px vs old ~33ms exponential overshoot to -115px).
        private const val NARROW_RETRACT_DURATION_S = 0.176f
        private const val NARROW_RETRACT_POWER = 1.3f

        // Exact 3D (CX, Z=scale) trajectory fitted from 120fps wide_retract_20261231_140952.mp4:
        // - Locked aspect ratio (H/W ≈ 3.057) and fixed centerY
        // - Hidden pose behind left bezel: Z=0.42, CX ≈ -(wideW * 0.42 * 0.5 + 2dp) (R ≈ -2dp)
        // - Enter: CX exp τ=105ms (RMSE=2.79px), Z exp τ=145ms (RMSE=0.0111), no alpha fade
        // - Retract: exact spatial inverse ("原路返回") of the Enter (CX, Z) curve over 160ms
        //   via 1 - uX = (1 - uZ)^(TAU_WIDE_Z_IN / TAU_WIDE_CX_IN), with uZ eased by 1 - p^1.5.
        private const val WIDE_HIDDEN_SCALE = 0.42f
        private const val TAU_WIDE_CX_IN = 0.105f
        private const val TAU_WIDE_Z_IN = 0.145f
        private const val WIDE_RETRACT_DURATION_S = 0.160f
        private const val WIDE_RETRACT_Z_POWER = 1.5f
        private const val WIDE_CX_Z_EXP = TAU_WIDE_Z_IN / TAU_WIDE_CX_IN

        // Decoupled rate-buffered fill pipeline fitted from 120fps 0to100_20261231_093326.mp4
        // (hold cruise 1.522/s, t(0.835->1.00)=124ms) & 082146.mp4:
        // Hardware steps feed `hardwareFillTarget`; `virtualFillTarget` glides toward it at
        // 1.50/s (just below 16/40ms = 1.5625/s so the buffer stays full under Binder jitter);
        // exact critically damped spring ω=34 rad/s (k=1156, ζ=1.0, lag=59ms) tracks it crisply.
        private const val MAX_FILL_RATE = 1.50f
        private const val FILL_SPRING_K = 1156f
        private const val FILL_SPRING_ZETA = 1.0f

        // Derivative-compensated visual wall detection: triggers right as the meniscus enters
        // the top/bottom cap while velocity is still live (x≈0.978, v≈0.56/s) instead of waiting
        // through the slow final 0.2/s spring tail (prevents both early thinning & sluggish lag).
        private const val VISUAL_WALL_EPS = 0.025f
        private const val VISUAL_WALL_LEAD_S = 0.032f

        private const val SETTLE_EPS = 0.0015f
    }

    private fun dp(v: Float): Float = v * density
    private fun expApproach(cur: Float, target: Float, dt: Float, tau: Float): Float {
        val factor = 1f - exp((-dt / tau.coerceAtLeast(0.005f)).toDouble()).toFloat()
        return cur + (target - cur) * factor
    }

    private val wideRestCenterX = wideLeftPx + wideWidthPx * 0.5f
    private val hiddenCenterX = -(wideWidthPx * 0.65f + dp(12f))
    private val hiddenLeftPx = hiddenCenterX - wideWidthPx * 0.5f
    private val hiddenNarrowLeftPx = -(narrowWidthPx + dp(1f))
    private val hiddenWideWidthPx = wideWidthPx * WIDE_HIDDEN_SCALE
    private val hiddenWideHeightPx = baseHeightPxValue * WIDE_HIDDEN_SCALE
    private val hiddenWideCenterX = -(hiddenWideWidthPx * 0.5f + dp(2f))
    private val hiddenWideLeftPx = hiddenWideCenterX - hiddenWideWidthPx * 0.5f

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
    private var pendingVisualWall: Boolean = false

    // Direct zero-lag animated base state (exposed as SpringValue-compatible holders)
    val widthPx = SpringValue(wideWidthPx, stiffness = 420f, dampingRatio = 0.90f)
    val heightPx = SpringValue(baseHeightPxValue, stiffness = 420f, dampingRatio = 0.90f)
    val centerX = SpringValue(hiddenCenterX, stiffness = 420f, dampingRatio = 0.90f)
    val offsetY = SpringValue(0f, stiffness = 420f, dampingRatio = 0.90f)

    // Smooth liquid fill: exact critically damped ω=24 rad/s spring chasing rate-buffered target
    val fill = SpringValue(0.5f, stiffness = FILL_SPRING_K, dampingRatio = FILL_SPRING_ZETA, epsilon = 0.0005f)
    val alpha = SpringValue(0f, stiffness = 360f, dampingRatio = 0.95f)
    val highlight = SpringValue(0f, stiffness = 300f, dampingRatio = 0.92f)

    // Decoupled hardware target vs smooth rate-limited virtual target (zero step stutter!)
    private var hardwareFillTarget: Float = 0.5f
    private var virtualFillTarget: Float = 0.5f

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

    // 2nd-order critically damped springs (k=225, ζ=1.0) for WIDE <-> NARROW & DRAGGING transitions
    private val baseWSpring = SpringValue(wideWidthPx, stiffness = GEOMETRY_SPRING_K, dampingRatio = GEOMETRY_SPRING_ZETA, epsilon = 0.08f)
    private val baseHSpring = SpringValue(baseHeightPxValue, stiffness = GEOMETRY_SPRING_K, dampingRatio = GEOMETRY_SPRING_ZETA, epsilon = 0.08f)
    private val baseLeftSpring = SpringValue(hiddenLeftPx, stiffness = GEOMETRY_SPRING_K, dampingRatio = GEOMETRY_SPRING_ZETA, epsilon = 0.08f)

    // Wide pill 3D (CX, Z=scale) enter/retract state (independent of narrow slide-left retract)
    private var isWideEntering: Boolean = false
    private var isWideRetracting: Boolean = false
    private var wideAnimCX: Float = hiddenWideCenterX
    private var wideAnimZ: Float = WIDE_HIDDEN_SCALE
    private var wideRetractProgress: Float = 0f
    private var wideRetractStartCX: Float = wideRestCenterX
    private var wideRetractStartZ: Float = 1f

    // Narrow pill pure horizontal slide-left retract state (locked W/H, alpha = 1.0)
    private var isNarrowRetracting: Boolean = false
    private var narrowRetractProgress: Float = 0f
    private var narrowRetractStartLeft: Float = narrowGapPx
    private var narrowRetractStartW: Float = narrowWidthPx
    private var narrowRetractStartH: Float = baseHeightPxValue

    private fun syncBaseSpringsFromCur() {
        baseWSpring.snapTo(baseCurW)
        baseHSpring.snapTo(baseCurH)
        baseLeftSpring.snapTo(baseCurLeft)
    }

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

        hardwareFillTarget = normalizedVolume.coerceIn(0f, 1f)

        if (wasHidden) {
            virtualFillTarget = hardwareFillTarget
            fill.snapTo(hardwareFillTarget)
            onTouchabilityChanged(true)
            if (isNarrowRetracting) {
                isNarrowRetracting = false
                wideAnimCX = (baseCurLeft + baseCurW * 0.5f).coerceAtLeast(hiddenWideCenterX)
                wideAnimZ = WIDE_HIDDEN_SCALE
            } else if (!isWideRetracting) {
                wideAnimCX = hiddenWideCenterX
                wideAnimZ = WIDE_HIDDEN_SCALE
                baseCurW = hiddenWideWidthPx
                baseCurH = hiddenWideHeightPx
                baseCurLeft = hiddenWideLeftPx
            }
            isWideRetracting = false
            isWideEntering = true
            syncBaseSpringsFromCur()
            alpha.snapTo(1f)
        } else {
            if (mode != Mode.WIDE) {
                isWideEntering = false
            }
            isWideRetracting = false
            isNarrowRetracting = false
            alpha.target = 1f
        }

        holdingIsUp = isUp
        hitBoundaryNow = hitBoundary
        highlight.target = if (isHoldRepeat) 0.48f else 0.78f
        if (!isHoldRepeat) {
            highlight.impulse(if (isUp) 1.3f else 0.85f)
        }

        val visualWall = hitBoundary && isVisuallyAtWall(isUp)
        pendingVisualWall = hitBoundary && !visualWall
        applyTargets(isUp = isUp, isPressed = isHoldRepeat, hitBoundary = visualWall)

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
        val visualWall = hitBoundaryNow && isVisuallyAtWall(isUp)
        pendingVisualWall = hitBoundaryNow && !visualWall
        applyTargets(isUp = isUp, isPressed = true, hitBoundary = visualWall)
        scheduleAutoHide()
        onWakeLoop()
    }

    fun onKeyReleased(isUp: Boolean) {
        isHolding = false
        hitBoundaryNow = false
        pendingVisualWall = false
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
        pendingVisualWall = false
        isWideEntering = false
        isWideRetracting = false
        isNarrowRetracting = false
        strainTarget = 0f
        dragStrainTarget = 0f
        dragLabelAlphaTarget = 1f
        wideSwellTarget = 0f
        if (initialVolume != null) {
            val v = initialVolume.coerceIn(0f, 1f)
            hardwareFillTarget = v
            virtualFillTarget = v
            fill.target = v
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
        val v = normalizedVolume.coerceIn(0f, 1f)
        hardwareFillTarget = v
        virtualFillTarget = v
        fill.target = v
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
        val wasWide = (mode == Mode.WIDE)
        handler.removeCallbacks(autoHideRunnable)
        isHolding = false
        hitBoundaryNow = false
        pendingVisualWall = false
        isWideEntering = false
        mode = Mode.HIDDEN
        highlight.target = 0f
        strainTarget = 0f
        dragStrainTarget = 0f
        dragLabelAlphaTarget = 0f
        wideSwellTarget = 0f
        if (wasWide) {
            // Clockwise 3D (CX, Z) retract: exact spatial inverse of Enter over 160ms
            isNarrowRetracting = false
            isWideRetracting = true
            wideRetractProgress = 0f
            val curZ = (baseCurW / wideWidthPx.coerceAtLeast(1f)).coerceIn(WIDE_HIDDEN_SCALE, 1.2f)
            val curCX = baseCurLeft + baseCurW * 0.5f
            wideRetractStartZ = curZ
            wideRetractStartCX = curCX
            wideAnimZ = curZ
            wideAnimCX = curCX
            baseTargetW = hiddenWideWidthPx
            baseTargetH = hiddenWideHeightPx
            baseTargetLeft = hiddenWideLeftPx
            alpha.snapTo(1f)
        } else {
            // Narrow pill: exact pure horizontal slide-left retract (no fade, no height shrink)
            // fitted from animation_speed_20261231_145112.mp4: 176ms, p^1.3 (RMSE = 0.99px)
            isWideRetracting = false
            isNarrowRetracting = true
            narrowRetractProgress = 0f
            narrowRetractStartLeft = baseCurLeft
            narrowRetractStartW = baseCurW
            narrowRetractStartH = baseCurH
            baseTargetW = baseCurW
            baseTargetH = baseCurH
            baseTargetLeft = hiddenNarrowLeftPx
            alpha.snapTo(1f)
        }
        onMaskTargetsChanged(0f, 0f)
        onTouchabilityChanged(false)
        onWakeLoop()
    }

    fun hideImmediately() {
        handler.removeCallbacks(autoHideRunnable)
        isHolding = false
        hitBoundaryNow = false
        pendingVisualWall = false
        isWideEntering = false
        isWideRetracting = false
        isNarrowRetracting = false
        narrowRetractProgress = 0f
        wideAnimCX = hiddenWideCenterX
        wideAnimZ = WIDE_HIDDEN_SCALE
        wideRetractProgress = 0f
        mode = Mode.HIDDEN
        hardwareFillTarget = fill.value
        virtualFillTarget = fill.value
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
        baseCurW = hiddenWideWidthPx
        baseTargetW = wideWidthPx
        baseCurH = hiddenWideHeightPx
        baseTargetH = baseHeightPxValue
        baseCurLeft = hiddenWideLeftPx
        baseTargetLeft = hiddenWideLeftPx
        syncBaseSpringsFromCur()
        liveMaskDepthPx = 0f
        prevLiveMaskDepthPx = 0f
        widthPx.snapTo(hiddenWideWidthPx)
        heightPx.snapTo(hiddenWideHeightPx)
        centerX.snapTo(hiddenWideLeftPx + hiddenWideWidthPx * 0.5f)
        offsetY.snapTo(0f)
        onMaskTargetsChanged(0f, 0f)
        onTouchabilityChanged(false)
    }

    fun stepAll(dtSeconds: Float): Boolean {
        val dt = dtSeconds.coerceIn(0.001f, 0.032f)
        var moving = false

        if (mode == Mode.DRAGGING) {
            virtualFillTarget = hardwareFillTarget
        } else {
            val diff = hardwareFillTarget - virtualFillTarget
            val maxStep = MAX_FILL_RATE * dt
            if (abs(diff) <= maxStep) {
                virtualFillTarget = hardwareFillTarget
            } else {
                virtualFillTarget += if (diff > 0f) maxStep else -maxStep
                moving = true
            }
        }
        fill.target = virtualFillTarget
        moving = fill.step(dt) || moving

        // Trigger wall stretch / swell at the exact frame the visual liquid reaches 0% / 100%
        if (pendingVisualWall && mode != Mode.HIDDEN && mode != Mode.DRAGGING && isVisuallyAtWall(holdingIsUp)) {
            pendingVisualWall = false
            applyTargets(isUp = holdingIsUp, isPressed = isHolding, hitBoundary = true)
            moving = true
        }
        moving = alpha.step(dt) || moving
        moving = highlight.step(dt) || moving

        // 1. Base geometry:
        //    - Wide enter / retract: true 3D (CX, Z=scale) clockwise loop (X leads Z both ways, no alpha fade)
        //    - Narrow / drag / narrow retract: crisp exponential snap + zero-lag mask delta tracking
        val maskDelta = liveMaskDepthPx - prevLiveMaskDepthPx
        prevLiveMaskDepthPx = liveMaskDepthPx

        if (isWideRetracting) {
            wideRetractProgress = (wideRetractProgress + dt / WIDE_RETRACT_DURATION_S).coerceAtMost(1f)
            val p = wideRetractProgress
            val zRange = (1f - WIDE_HIDDEN_SCALE).coerceAtLeast(0.01f)
            val startUZ = ((wideRetractStartZ - WIDE_HIDDEN_SCALE) / zRange).coerceIn(0f, 1f)
            val startUX = (1f - Math.pow((1f - startUZ).toDouble(), WIDE_CX_Z_EXP.toDouble()).toFloat())
                .coerceAtLeast(0.001f)
            val uZ = startUZ * (1f - Math.pow(p.toDouble(), WIDE_RETRACT_Z_POWER.toDouble()).toFloat())
            val uX = 1f - Math.pow((1f - uZ).toDouble(), WIDE_CX_Z_EXP.toDouble()).toFloat()
            wideAnimZ = WIDE_HIDDEN_SCALE + zRange * uZ
            wideAnimCX = hiddenWideCenterX + (wideRetractStartCX - hiddenWideCenterX) * (uX / startUX)
            baseCurW = wideWidthPx * wideAnimZ
            baseCurH = baseHeightPxValue * wideAnimZ
            baseCurLeft = wideAnimCX - baseCurW * 0.5f
            syncBaseSpringsFromCur()
            if (p >= 1f) {
                isWideRetracting = false
                alpha.snapTo(0f)
            } else {
                moving = true
            }
        } else if (isNarrowRetracting) {
            narrowRetractProgress = (narrowRetractProgress + dt / NARROW_RETRACT_DURATION_S).coerceAtMost(1f)
            val p = narrowRetractProgress
            val ease = Math.pow(p.toDouble(), NARROW_RETRACT_POWER.toDouble()).toFloat()
            baseCurW = narrowRetractStartW
            baseCurH = narrowRetractStartH
            baseCurLeft = narrowRetractStartLeft + (hiddenNarrowLeftPx - narrowRetractStartLeft) * ease
            syncBaseSpringsFromCur()
            if (p >= 1f) {
                isNarrowRetracting = false
                alpha.snapTo(0f)
            } else {
                moving = true
            }
        } else if (isWideEntering && mode == Mode.WIDE) {
            wideAnimCX = expApproach(wideAnimCX, wideRestCenterX, dt, TAU_WIDE_CX_IN)
            wideAnimZ = expApproach(wideAnimZ, 1f, dt, TAU_WIDE_Z_IN)
            baseCurW = wideWidthPx * wideAnimZ
            baseCurH = baseHeightPxValue * wideAnimZ
            baseCurLeft = wideAnimCX - baseCurW * 0.5f
            syncBaseSpringsFromCur()
            val cxSettled = abs(wideAnimCX - wideRestCenterX) < 0.08f
            val zSettled = abs(wideAnimZ - 1f) < 0.001f
            if (cxSettled) wideAnimCX = wideRestCenterX else moving = true
            if (zSettled) wideAnimZ = 1f else moving = true
            if (cxSettled && zSettled) {
                baseCurW = wideWidthPx
                baseCurH = baseHeightPxValue
                baseCurLeft = wideLeftPx
                syncBaseSpringsFromCur()
                isWideEntering = false
            }
        } else {
            isWideEntering = false
            if (mode == Mode.NARROW && maskDelta != 0f) {
                baseLeftSpring.value += maskDelta
                baseTargetLeft = currentBaseLeftPx()
            } else if (mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
                baseTargetLeft = currentBaseLeftPx()
            }

            baseWSpring.target = baseTargetW
            baseHSpring.target = baseTargetH
            baseLeftSpring.target = baseTargetLeft

            val wMoving = baseWSpring.step(dt)
            val hMoving = baseHSpring.step(dt)
            val lMoving = baseLeftSpring.step(dt)

            baseCurW = baseWSpring.value
            baseCurH = baseHSpring.value
            baseCurLeft = baseLeftSpring.value

            if (mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
                val minLeft = liveMaskDepthPx + narrowGapPx
                if (baseCurLeft < minLeft) {
                    baseCurLeft = minLeft
                    baseLeftSpring.value = minLeft
                }
            }

            if (wMoving || hMoving || lMoving) {
                moving = true
            }
        }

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
            // Symmetric squeeze down to the measured 0.0111*W core around the narrow pill's
            // vertical centerline (matches iOS: cX stays locked while left & right edges pinch in).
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

        // Anchor centerX in DRAGGING, NARROW, and narrow-retract states so thinning/overshoot
        // squeezes symmetrically around the capsule's vertical centerline (verified 0.0px drift on iOS).
        val outCX = if (mode == Mode.DRAGGING || mode == Mode.NARROW || isNarrowRetracting) {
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

    private fun isVisuallyAtWall(isUp: Boolean): Boolean {
        val predicted = fill.value + fill.velocity * VISUAL_WALL_LEAD_S
        return if (isUp) {
            fill.value >= 1f - VISUAL_WALL_EPS || predicted >= 1f
        } else {
            fill.value <= VISUAL_WALL_EPS || predicted <= 0f
        }
    }

    private fun currentBaseWidthPx(pressed: Boolean): Float {
        return when (mode) {
            Mode.WIDE -> wideWidthPx
            Mode.NARROW -> if (pressed) narrowHoldWidthPx else narrowWidthPx
            Mode.DRAGGING -> dragWidthPx
            Mode.HIDDEN -> wideWidthPx
        }
    }

    private fun currentBaseLeftPx(targetWidthPx: Float = baseTargetW): Float {
        return when (mode) {
            Mode.WIDE -> maxOf(wideLeftPx, liveMaskDepthPx + narrowGapPx)
            Mode.NARROW -> liveMaskDepthPx + narrowGapPx + ((narrowWidthPx - targetWidthPx) * 0.5f).coerceAtLeast(0f)
            Mode.DRAGGING -> dragCenterX - dragWidthPx * 0.5f
            Mode.HIDDEN -> hiddenLeftPx
        }
    }

    private fun applyTargets(isUp: Boolean, isPressed: Boolean, hitBoundary: Boolean) {
        val baseW = currentBaseWidthPx(pressed = isPressed)
        val baseH = baseHeightPxValue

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
            baseTargetLeft = currentBaseLeftPx(baseTargetW)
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
        baseTargetLeft = currentBaseLeftPx(baseTargetW)
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(autoHideRunnable)
        handler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
    }
}
