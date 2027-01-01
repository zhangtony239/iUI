package dev.iui.overlay.ui

import android.os.Handler
import android.os.Looper
import kotlin.math.abs
import kotlin.math.exp

/**
 * Horizontal top-center volume HUD state machine for landscape orientations.
 *
 * Unified across both left- and right-landscape (`ROTATION_90` and `ROTATION_270`):
 * - Always anchored at the top center of the current screen orientation.
 * - Left = low volume (0%), Right = high volume (100%).
 * - WIDE mode is a dedicated sleek horizontal pill measured from real iOS landscape captures.
 * - NARROW mode reuses the exact portrait absolute narrow thickness.
 * - Direct taps/swipes are ignored; long-press transitions into horizontal touch scrubbing.
 */
class LandscapeVolumeHudStateMachine(
    private val density: Float,
    private val wideLengthPx: Float,
    private val wideThicknessPx: Float,
    private val wideTopPx: Float,
    private val narrowLengthPx: Float,
    private val narrowThicknessPx: Float,
    private val narrowHoldThicknessPx: Float,
    private val overshootThicknessPx: Float,
    private val narrowTopPx: Float,
    private val dragLengthPx: Float,
    private val dragThicknessPx: Float,
    private val dragTopPx: Float,
    private val screenWidthPx: Float,
    private val onWakeLoop: () -> Unit,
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

        private const val TAU_STRETCH_IN = 0.180f
        private const val TAU_STRETCH_OUT = 0.068f
        private const val TAU_DRAG_STRETCH_IN = 0.055f
        private const val TAU_DRAG_STRETCH_OUT = 0.085f
        private const val TAU_LABEL_IN = 0.070f
        private const val TAU_LABEL_OUT = 0.095f
        private const val TAU_WIDE_SWELL_IN = 0.105f
        private const val TAU_WIDE_SWELL_OUT = 0.220f

        private const val GEOMETRY_SPRING_K = 225f
        private const val GEOMETRY_SPRING_ZETA = 1.0f

        private const val NARROW_RETRACT_DURATION_S = 0.176f
        private const val NARROW_RETRACT_POWER = 1.3f

        private const val WIDE_HIDDEN_SCALE = 0.42f
        private const val TAU_WIDE_CY_IN = 0.105f
        private const val TAU_WIDE_Z_IN = 0.145f
        private const val WIDE_RETRACT_DURATION_S = 0.160f
        private const val WIDE_RETRACT_Z_POWER = 1.5f
        private const val WIDE_CY_Z_EXP = TAU_WIDE_Z_IN / TAU_WIDE_CY_IN

        // Continuous 120Hz hold sweep ramp & critically damped spring fitted from 120fps
        // 0to100_20261231_082146.mp4 (RMSE = 0.00240 vs 0.02533 for hard-stop linear).
        private const val HOLD_SWEEP_SPEED = 1.48f
        private const val HOLD_SWEEP_MAX_DRIFT = 0.18f
        private const val FILL_SPRING_K = 576f
        private const val FILL_SPRING_ZETA = 1.0f

        private const val SETTLE_EPS = 0.0015f
    }

    private fun dp(v: Float): Float = v * density
    private fun expApproach(cur: Float, target: Float, dt: Float, tau: Float): Float {
        val factor = 1f - exp((-dt / tau.coerceAtLeast(0.005f)).toDouble()).toFloat()
        return cur + (target - cur) * factor
    }

    private val wideRestCenterY = wideTopPx + wideThicknessPx * 0.5f
    private val hiddenNarrowTopPx = -(narrowThicknessPx + dp(1f))
    private val hiddenWideLengthPx = wideLengthPx * WIDE_HIDDEN_SCALE
    private val hiddenWideThicknessPx = wideThicknessPx * WIDE_HIDDEN_SCALE
    private val hiddenWideCenterY = -(hiddenWideThicknessPx * 0.5f + dp(2f))
    private val hiddenWideTopPx = hiddenWideCenterY - hiddenWideThicknessPx * 0.5f

    // Horizontal polymer stretch proportions matching portrait's calibrated feel
    private val stretchLeadRightPx = screenWidthPx * 0.025f
    private val stretchTrailRightPx = screenWidthPx * 0.008f
    private val stretchLeadLeftPx = screenWidthPx * 0.021f
    private val stretchTrailLeftPx = screenWidthPx * 0.007f

    // Centered rubbery stretch for touch-dragging past 0% / 100%
    private val dragStretchLeadPx = dragLengthPx * 0.105f
    private val dragStretchTrailPx = dragLengthPx * 0.038f

    private val handler = Handler(Looper.getMainLooper())
    private val autoHideRunnable = Runnable { hide() }

    var mode: Mode = Mode.HIDDEN
        private set

    private var isHolding: Boolean = false
    private var hitBoundaryNow: Boolean = false

    val widthPx = SpringValue(wideLengthPx, stiffness = 420f, dampingRatio = 0.90f)
    val heightPx = SpringValue(wideThicknessPx, stiffness = 420f, dampingRatio = 0.90f)
    val centerY = SpringValue(hiddenWideCenterY, stiffness = 420f, dampingRatio = 0.90f)
    val offsetX = SpringValue(0f, stiffness = 420f, dampingRatio = 0.90f)

    val fill = SpringValue(0.5f, stiffness = FILL_SPRING_K, dampingRatio = FILL_SPRING_ZETA, epsilon = 0.0005f)
    val alpha = SpringValue(0f, stiffness = 360f, dampingRatio = 0.95f)
    val highlight = SpringValue(0f, stiffness = 300f, dampingRatio = 0.92f)

    // Continuous hold sweep direction (+1 up, -1 down, 0 idle), virtual ramp target & latest AudioManager target
    private var holdSweepDir: Int = 0
    private var holdSweepTarget: Float = 0.5f
    private var lastVolumeTarget: Float = 0.5f

    // +1 = max UP hold (stretch right), -1 = max DOWN hold (stretch left)
    private var strain: Float = 0f
    private var strainTarget: Float = 0f

    private var dragStrain: Float = 0f
    private var dragStrainTarget: Float = 0f

    private var dragLabelAlpha: Float = 0f
    private var dragLabelAlphaTarget: Float = 0f

    private var wideSwell: Float = 0f
    private var wideSwellTarget: Float = 0f
    private var wideSwellDir: Float = 1f

    // Base geometry (without strain/swell overlays); anchored at top edge except when DRAGGING
    private var baseCurLen: Float = wideLengthPx
    private var baseCurThick: Float = wideThicknessPx
    private var baseCurTop: Float = hiddenWideTopPx

    private var baseTargetLen: Float = wideLengthPx
    private var baseTargetThick: Float = wideThicknessPx
    private var baseTargetTop: Float = hiddenWideTopPx

    private val baseLenSpring = SpringValue(wideLengthPx, stiffness = GEOMETRY_SPRING_K, dampingRatio = GEOMETRY_SPRING_ZETA, epsilon = 0.08f)
    private val baseThickSpring = SpringValue(wideThicknessPx, stiffness = GEOMETRY_SPRING_K, dampingRatio = GEOMETRY_SPRING_ZETA, epsilon = 0.08f)
    private val baseTopSpring = SpringValue(hiddenWideTopPx, stiffness = GEOMETRY_SPRING_K, dampingRatio = GEOMETRY_SPRING_ZETA, epsilon = 0.08f)

    private var isWideEntering: Boolean = false
    private var isWideRetracting: Boolean = false
    private var wideAnimCY: Float = hiddenWideCenterY
    private var wideAnimZ: Float = WIDE_HIDDEN_SCALE
    private var wideRetractProgress: Float = 0f
    private var wideRetractStartCY: Float = wideRestCenterY
    private var wideRetractStartZ: Float = 1f

    private var isNarrowRetracting: Boolean = false
    private var narrowRetractProgress: Float = 0f
    private var narrowRetractStartTop: Float = narrowTopPx
    private var narrowRetractStartLen: Float = narrowLengthPx
    private var narrowRetractStartThick: Float = narrowThicknessPx

    private fun syncBaseSpringsFromCur() {
        baseLenSpring.snapTo(baseCurLen)
        baseThickSpring.snapTo(baseCurThick)
        baseTopSpring.snapTo(baseCurTop)
    }

    fun wideThicknessPx(): Float = wideThicknessPx
    fun narrowThicknessPx(): Float = narrowThicknessPx
    fun dragLengthPx(): Float = dragLengthPx
    fun dragThicknessPx(): Float = dragThicknessPx
    fun labelAlpha(): Float = dragLabelAlpha

    fun currentHitBounds(): FloatArray {
        val w = widthPx.value.coerceAtLeast(2f)
        val h = heightPx.value.coerceAtLeast(2f)
        val cy = centerY.value
        return floatArrayOf(offsetX.value, cy - h * 0.5f, w, h)
    }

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

        lastVolumeTarget = normalizedVolume
        val hitEnd = (isUp && normalizedVolume >= 0.999f) || (!isUp && normalizedVolume <= 0.001f)

        if (wasHidden) {
            holdSweepDir = 0
            holdSweepTarget = normalizedVolume
            fill.snapTo(normalizedVolume)
            onTouchabilityChanged(true)
            if (isNarrowRetracting) {
                isNarrowRetracting = false
                wideAnimCY = (baseCurTop + baseCurThick * 0.5f).coerceAtLeast(hiddenWideCenterY)
                wideAnimZ = WIDE_HIDDEN_SCALE
            } else if (!isWideRetracting) {
                wideAnimCY = hiddenWideCenterY
                wideAnimZ = WIDE_HIDDEN_SCALE
                baseCurLen = hiddenWideLengthPx
                baseCurThick = hiddenWideThicknessPx
                baseCurTop = hiddenWideTopPx
            }
            isWideRetracting = false
            isWideEntering = true
            syncBaseSpringsFromCur()
            alpha.snapTo(1f)
        } else {
            if (isHoldRepeat && !hitBoundary && !hitEnd && mode != Mode.DRAGGING) {
                val nextDir = if (isUp) 1 else -1
                if (holdSweepDir != nextDir) {
                    holdSweepDir = nextDir
                    holdSweepTarget = fill.value
                }
                val drift = holdSweepTarget - normalizedVolume
                if (drift > HOLD_SWEEP_MAX_DRIFT) {
                    holdSweepTarget = normalizedVolume + HOLD_SWEEP_MAX_DRIFT
                } else if (drift < -HOLD_SWEEP_MAX_DRIFT) {
                    holdSweepTarget = normalizedVolume - HOLD_SWEEP_MAX_DRIFT
                }
            } else {
                holdSweepDir = 0
                holdSweepTarget = normalizedVolume
                fill.target = normalizedVolume
            }
            if (mode != Mode.WIDE) {
                isWideEntering = false
            }
            isWideRetracting = false
            isNarrowRetracting = false
            alpha.target = 1f
        }

        hitBoundaryNow = hitBoundary
        highlight.target = if (isHoldRepeat) 0.48f else 0.78f
        if (!isHoldRepeat) {
            highlight.impulse(if (isUp) 1.3f else 0.85f)
        }

        applyTargets(isUp = isUp, isPressed = isHoldRepeat, hitBoundary = hitBoundary)

        scheduleAutoHide()
        onWakeLoop()
    }

    fun onHoldStarted(isUp: Boolean) {
        if (mode == Mode.HIDDEN) return
        isHolding = true
        if (!hitBoundaryNow && mode != Mode.DRAGGING) {
            holdSweepDir = if (isUp) 1 else -1
            holdSweepTarget = fill.value
        }
        if (mode != Mode.DRAGGING) {
            mode = Mode.NARROW
        }
        applyTargets(isUp = isUp, isPressed = true, hitBoundary = hitBoundaryNow)
        scheduleAutoHide()
        onWakeLoop()
    }

    fun onKeyReleased() {
        isHolding = false
        hitBoundaryNow = false
        holdSweepDir = 0
        fill.target = lastVolumeTarget
        highlight.target = 0f

        strainTarget = 0f
        wideSwellTarget = 0f

        if (mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
            baseTargetLen = currentBaseLengthPx()
            baseTargetThick = currentBaseThicknessPx(pressed = false)
            baseTargetTop = currentBaseTopPx()
            scheduleAutoHide()
            onWakeLoop()
        }
    }

    fun onDragStart(initialVolume: Float? = null) {
        handler.removeCallbacks(autoHideRunnable)
        mode = Mode.DRAGGING
        holdSweepDir = 0
        isWideEntering = false
        isWideRetracting = false
        isNarrowRetracting = false
        strainTarget = 0f
        dragStrainTarget = 0f
        dragLabelAlphaTarget = 1f
        wideSwellTarget = 0f
        if (initialVolume != null) {
            fill.target = initialVolume.coerceIn(0f, 1f)
        }
        onTouchabilityChanged(true)
        alpha.target = 1f
        baseTargetLen = dragLengthPx
        baseTargetThick = dragThicknessPx
        baseTargetTop = dragTopPx
        highlight.target = 0.65f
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
            baseTargetLen = wideLengthPx
            baseTargetThick = wideThicknessPx
            baseTargetTop = wideTopPx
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
        holdSweepDir = 0
        fill.target = lastVolumeTarget
        isWideEntering = false
        mode = Mode.HIDDEN
        highlight.target = 0f
        strainTarget = 0f
        dragStrainTarget = 0f
        dragLabelAlphaTarget = 0f
        wideSwellTarget = 0f
        if (wasWide) {
            isNarrowRetracting = false
            isWideRetracting = true
            wideRetractProgress = 0f
            val curZ = (baseCurThick / wideThicknessPx.coerceAtLeast(1f)).coerceIn(WIDE_HIDDEN_SCALE, 1.2f)
            val curCY = baseCurTop + baseCurThick * 0.5f
            wideRetractStartZ = curZ
            wideRetractStartCY = curCY
            wideAnimZ = curZ
            wideAnimCY = curCY
            baseTargetLen = hiddenWideLengthPx
            baseTargetThick = hiddenWideThicknessPx
            baseTargetTop = hiddenWideTopPx
            alpha.snapTo(1f)
        } else {
            isWideRetracting = false
            isNarrowRetracting = true
            narrowRetractProgress = 0f
            narrowRetractStartTop = baseCurTop
            narrowRetractStartLen = baseCurLen
            narrowRetractStartThick = baseCurThick
            baseTargetLen = baseCurLen
            baseTargetThick = baseCurThick
            baseTargetTop = hiddenNarrowTopPx
            alpha.snapTo(1f)
        }
        onTouchabilityChanged(false)
        onWakeLoop()
    }

    fun hideImmediately() {
        handler.removeCallbacks(autoHideRunnable)
        isHolding = false
        hitBoundaryNow = false
        holdSweepDir = 0
        isWideEntering = false
        isWideRetracting = false
        isNarrowRetracting = false
        narrowRetractProgress = 0f
        wideAnimCY = hiddenWideCenterY
        wideAnimZ = WIDE_HIDDEN_SCALE
        wideRetractProgress = 0f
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
        baseCurLen = hiddenWideLengthPx
        baseTargetLen = wideLengthPx
        baseCurThick = hiddenWideThicknessPx
        baseTargetThick = wideThicknessPx
        baseCurTop = hiddenWideTopPx
        baseTargetTop = hiddenWideTopPx
        syncBaseSpringsFromCur()
        widthPx.snapTo(hiddenWideLengthPx)
        heightPx.snapTo(hiddenWideThicknessPx)
        centerY.snapTo(hiddenWideCenterY)
        offsetX.snapTo(0f)
        onTouchabilityChanged(false)
    }

    fun stepAll(dtSeconds: Float): Boolean {
        val dt = dtSeconds.coerceIn(0.001f, 0.032f)
        var moving = false

        if (holdSweepDir != 0 && mode != Mode.HIDDEN && mode != Mode.DRAGGING) {
            holdSweepTarget = (holdSweepTarget + holdSweepDir * HOLD_SWEEP_SPEED * dt).coerceIn(0f, 1f)
            fill.target = holdSweepTarget
            if ((holdSweepDir > 0 && holdSweepTarget >= 1f) || (holdSweepDir < 0 && holdSweepTarget <= 0f)) {
                holdSweepDir = 0
            }
            moving = fill.step(dt) || true
        } else {
            moving = fill.step(dt) || moving
        }
        moving = alpha.step(dt) || moving
        moving = highlight.step(dt) || moving

        if (isWideRetracting) {
            wideRetractProgress = (wideRetractProgress + dt / WIDE_RETRACT_DURATION_S).coerceAtMost(1f)
            val p = wideRetractProgress
            val zRange = (1f - WIDE_HIDDEN_SCALE).coerceAtLeast(0.01f)
            val startUZ = ((wideRetractStartZ - WIDE_HIDDEN_SCALE) / zRange).coerceIn(0f, 1f)
            val startUY = (1f - Math.pow((1f - startUZ).toDouble(), WIDE_CY_Z_EXP.toDouble()).toFloat())
                .coerceAtLeast(0.001f)
            val uZ = startUZ * (1f - Math.pow(p.toDouble(), WIDE_RETRACT_Z_POWER.toDouble()).toFloat())
            val uY = 1f - Math.pow((1f - uZ).toDouble(), WIDE_CY_Z_EXP.toDouble()).toFloat()
            wideAnimZ = WIDE_HIDDEN_SCALE + zRange * uZ
            wideAnimCY = hiddenWideCenterY + (wideRetractStartCY - hiddenWideCenterY) * (uY / startUY)
            baseCurLen = wideLengthPx * wideAnimZ
            baseCurThick = wideThicknessPx * wideAnimZ
            baseCurTop = wideAnimCY - baseCurThick * 0.5f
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
            baseCurLen = narrowRetractStartLen
            baseCurThick = narrowRetractStartThick
            baseCurTop = narrowRetractStartTop + (hiddenNarrowTopPx - narrowRetractStartTop) * ease
            syncBaseSpringsFromCur()
            if (p >= 1f) {
                isNarrowRetracting = false
                alpha.snapTo(0f)
            } else {
                moving = true
            }
        } else if (isWideEntering && mode == Mode.WIDE) {
            wideAnimCY = expApproach(wideAnimCY, wideRestCenterY, dt, TAU_WIDE_CY_IN)
            wideAnimZ = expApproach(wideAnimZ, 1f, dt, TAU_WIDE_Z_IN)
            baseCurLen = wideLengthPx * wideAnimZ
            baseCurThick = wideThicknessPx * wideAnimZ
            baseCurTop = wideAnimCY - baseCurThick * 0.5f
            syncBaseSpringsFromCur()
            val cySettled = abs(wideAnimCY - wideRestCenterY) < 0.08f
            val zSettled = abs(wideAnimZ - 1f) < 0.001f
            if (cySettled) wideAnimCY = wideRestCenterY else moving = true
            if (zSettled) wideAnimZ = 1f else moving = true
            if (cySettled && zSettled) {
                baseCurLen = wideLengthPx
                baseCurThick = wideThicknessPx
                baseCurTop = wideTopPx
                syncBaseSpringsFromCur()
                isWideEntering = false
            }
        } else {
            isWideEntering = false
            baseLenSpring.target = baseTargetLen
            baseThickSpring.target = baseTargetThick
            baseTopSpring.target = baseTargetTop

            val lMoving = baseLenSpring.step(dt)
            val tMoving = baseThickSpring.step(dt)
            val yMoving = baseTopSpring.step(dt)

            baseCurLen = baseLenSpring.value
            baseCurThick = baseThickSpring.value
            baseCurTop = baseTopSpring.value

            if (lMoving || tMoving || yMoving) {
                moving = true
            }
        }

        val strainTau = if (abs(strainTarget) > abs(strain)) TAU_STRETCH_IN else TAU_STRETCH_OUT
        strain = expApproach(strain, strainTarget, dt, strainTau)
        if (abs(strain - strainTarget) < SETTLE_EPS) strain = strainTarget else moving = true

        val dragStrainTau = if (abs(dragStrainTarget) > abs(dragStrain)) TAU_DRAG_STRETCH_IN else TAU_DRAG_STRETCH_OUT
        dragStrain = expApproach(dragStrain, dragStrainTarget, dt, dragStrainTau)
        if (abs(dragStrain - dragStrainTarget) < SETTLE_EPS) dragStrain = dragStrainTarget else moving = true

        val labelTau = if (dragLabelAlphaTarget > dragLabelAlpha) TAU_LABEL_IN else TAU_LABEL_OUT
        dragLabelAlpha = expApproach(dragLabelAlpha, dragLabelAlphaTarget, dt, labelTau)
        if (abs(dragLabelAlpha - dragLabelAlphaTarget) < SETTLE_EPS) dragLabelAlpha = dragLabelAlphaTarget else moving = true

        if (wideSwellTarget > 0f && wideSwell >= wideSwellTarget * 0.94f) {
            wideSwellTarget = 0f
        }
        val swellTau = if (wideSwellTarget > wideSwell) TAU_WIDE_SWELL_IN else TAU_WIDE_SWELL_OUT
        wideSwell = expApproach(wideSwell, wideSwellTarget, dt, swellTau)
        if (abs(wideSwell - wideSwellTarget) < SETTLE_EPS) wideSwell = wideSwellTarget else moving = true

        var outLen = baseCurLen
        var outThick = baseCurThick
        var outOX = 0f

        val absS = abs(strain).coerceIn(0f, 1.15f)
        if (absS > 0.0005f) {
            val deltaLeft: Float
            val deltaRight: Float
            if (strain > 0f) {
                deltaRight = stretchLeadRightPx * absS
                deltaLeft = stretchTrailRightPx * absS
            } else {
                deltaLeft = -stretchLeadLeftPx * absS
                deltaRight = -stretchTrailLeftPx * absS
            }
            val restLeft = -outLen * 0.5f
            val restRight = outLen * 0.5f
            val curLeft = restLeft + deltaLeft
            val curRight = restRight + deltaRight

            outLen = (curRight - curLeft).coerceAtLeast(narrowLengthPx * 0.90f)
            outOX = (curLeft + curRight) * 0.5f

            val thinMix = absS.coerceIn(0f, 1f)
            outThick = outThick + (overshootThicknessPx - outThick) * thinMix
        }

        val absDS = abs(dragStrain).coerceIn(0f, 1.0f)
        if (absDS > 0.0005f) {
            val deltaLeft: Float
            val deltaRight: Float
            if (dragStrain > 0f) {
                deltaRight = dragStretchLeadPx * absDS
                deltaLeft = dragStretchTrailPx * absDS
            } else {
                deltaLeft = -dragStretchLeadPx * absDS
                deltaRight = -dragStretchTrailPx * absDS
            }
            val restLeft = -outLen * 0.5f
            val restRight = outLen * 0.5f
            val curLeft = restLeft + deltaLeft
            val curRight = restRight + deltaRight

            outLen = (curRight - curLeft).coerceAtLeast(narrowLengthPx * 0.90f)
            outOX += (curLeft + curRight) * 0.5f
            outThick *= (1f - 0.068f * absDS)
        }

        val outCY = if (mode == Mode.DRAGGING) {
            baseCurTop + baseCurThick * 0.5f
        } else {
            baseCurTop + outThick * 0.5f
        }

        if (wideSwell > 0.0005f) {
            outThick *= (1f + 0.12f * wideSwell)
            outLen *= (1f + 0.055f * wideSwell)
            outOX += wideSwellDir * screenWidthPx * 0.0045f * wideSwell
        }

        widthPx.snapTo(outLen)
        heightPx.snapTo(outThick)
        centerY.snapTo(outCY)
        offsetX.snapTo(outOX)

        return moving
    }

    fun destroy() {
        handler.removeCallbacks(autoHideRunnable)
    }

    private fun currentBaseLengthPx(): Float {
        return when (mode) {
            Mode.WIDE -> wideLengthPx
            Mode.NARROW -> narrowLengthPx
            Mode.DRAGGING -> dragLengthPx
            Mode.HIDDEN -> wideLengthPx
        }
    }

    private fun currentBaseThicknessPx(pressed: Boolean): Float {
        return when (mode) {
            Mode.WIDE -> wideThicknessPx
            Mode.NARROW -> if (pressed) narrowHoldThicknessPx else narrowThicknessPx
            Mode.DRAGGING -> dragThicknessPx
            Mode.HIDDEN -> wideThicknessPx
        }
    }

    private fun currentBaseTopPx(): Float {
        return when (mode) {
            Mode.WIDE -> wideTopPx
            Mode.NARROW -> narrowTopPx
            Mode.DRAGGING -> dragTopPx
            Mode.HIDDEN -> hiddenWideTopPx
        }
    }

    private fun applyTargets(isUp: Boolean, isPressed: Boolean, hitBoundary: Boolean) {
        val baseLen = currentBaseLengthPx()
        val baseThick = currentBaseThicknessPx(pressed = isPressed)

        baseTargetTop = currentBaseTopPx()

        if (hitBoundary) {
            val dir = if (isUp) 1f else -1f
            if (isPressed) {
                strainTarget = dir * 1.0f
                wideSwellTarget = 0f
                baseTargetLen = baseLen
                baseTargetThick = baseThick
            } else if (mode == Mode.WIDE) {
                strainTarget = 0f
                wideSwellDir = dir
                wideSwellTarget = 1.0f
                baseTargetLen = wideLengthPx
                baseTargetThick = baseThick
            } else {
                strainTarget = dir * 0.65f
                wideSwellTarget = 0f
                baseTargetLen = baseLen
                baseTargetThick = baseThick
            }
            return
        }

        strainTarget = 0f
        wideSwellTarget = 0f

        if (isPressed) {
            if (isUp) {
                baseTargetLen = baseLen * 1.06f
                baseTargetThick = baseThick
            } else {
                baseTargetLen = baseLen * 0.94f
                baseTargetThick = baseThick * 0.88f
            }
        } else {
            baseTargetLen = baseLen
            baseTargetThick = baseThick
        }
    }

    private fun scheduleAutoHide() {
        handler.removeCallbacks(autoHideRunnable)
        handler.postDelayed(autoHideRunnable, AUTO_HIDE_DELAY_MS)
    }
}
