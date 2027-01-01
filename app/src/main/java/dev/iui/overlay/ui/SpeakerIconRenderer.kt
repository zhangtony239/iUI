package dev.iui.overlay.ui

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Clean-room SF Symbols–proportioned volume speaker renderer with 120Hz animations.
 *
 * Geometry calibrated from 120fps `speaker_icon_20270101_083001.mp4` (normalized to cone height H = 1.0):
 * - Rounded speaker body with smooth shoulder fillets, left edge = -0.688H, front edge = 0.0,
 *   back box height = 0.500H, cone height = 1.000H.
 * - Three concentric sound waves sharing center (-0.088H, 0.0), radii 0.381H / 0.664H / 0.942H
 *   (fitted RMSE = 0.160px), half-sweep 31.5°, stroke width 0.118H, round caps.
 *   Each wave expands/retracts symmetrically from the middle outward toward top & bottom ends.
 * - Mute slash at exact 45° drawing diagonally from top-left to bottom-right with a co-moving
 *   `PorterDuff.Mode.CLEAR` cutout channel inside a tightly-bounded offscreen layer so the true
 *   blurred background shows cleanly through the gap splitting the speaker body.
 * - Continuous horizontal auto-centering glides the speaker smoothly left as waves 1 -> 2 -> 3
 *   expand, keeping the full glyph visually centered just like iOS.
 */
class SpeakerIconRenderer {

    companion object {
        // Wave thresholds calibrated from real iOS volume HUD capture
        private const val MUTE_THRESHOLD = 0.005f
        private const val WAVE2_THRESHOLD = 1f / 3f
        private const val WAVE3_THRESHOLD = 2f / 3f

        // Animation durations (seconds) measured from 120fps video
        private const val WAVE_DURATION_S = 0.155f
        private const val SLASH_DURATION_S = 0.210f

        // Measured SF Symbol normalized dimensions (H = full speaker cone height)
        private const val BODY_LEFT = -0.688f
        private const val BOX_HALF_H = 0.250f
        private const val CONE_HALF_H = 0.500f

        private const val WAVE_ORIGIN_X = -0.088f
        private const val WAVE_STROKE_W = 0.118f
        private const val WAVE_HALF_SWEEP_DEG = 31.5f
        private const val WAVE1_R = 0.381f
        private const val WAVE2_R = 0.664f
        private const val WAVE3_R = 0.942f

        // Slash crosses slightly right of body center at exact 45°
        private const val SLASH_CROSS_X = -0.275f
        private const val SLASH_HALF_SPAN = 0.465f
        private const val SLASH_STROKE_W = 0.088f
        private const val SLASH_CUTOUT_W = 0.208f

        // Neutral grey measured identically over both white liquid fill & dark smoked glass
        // (bg=253 -> 147, bg=108 -> 147), preventing harsh color jumps when the liquid crosses the icon.
        private const val ICON_R = 148
        private const val ICON_G = 148
        private const val ICON_B = 150
        private const val BODY_BASE_ALPHA = 238f
        private const val SLASH_BASE_ALPHA = 228f

        private const val EPS = 0.001f
    }

    private val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val slashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val cutoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.TRANSPARENT
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
    }

    private val bodyPath = Path()
    private val arcRect = RectF()
    private val layerRect = RectF()

    // Linear animation progresses [0, 1]
    private var wave1P = 1f
    private var wave2P = 1f
    private var wave3P = 0f
    private var slashP = 0f

    private var wave1Target = 1f
    private var wave2Target = 1f
    private var wave3Target = 0f
    private var slashTarget = 0f

    fun snapToFill(fillRatio: Float) {
        updateTargets(fillRatio)
        wave1P = wave1Target
        wave2P = wave2Target
        wave3P = wave3Target
        slashP = slashTarget
    }

    fun step(dtSeconds: Float, fillRatio: Float): Boolean {
        updateTargets(fillRatio)
        val dt = dtSeconds.coerceIn(0.001f, 0.032f)
        val waveStep = dt / WAVE_DURATION_S
        val slashStep = dt / SLASH_DURATION_S

        var moving = false
        wave1P = moveToward(wave1P, wave1Target, waveStep).also { if (abs(it - wave1Target) > EPS) moving = true }
        wave2P = moveToward(wave2P, wave2Target, waveStep).also { if (abs(it - wave2Target) > EPS) moving = true }
        wave3P = moveToward(wave3P, wave3Target, waveStep).also { if (abs(it - wave3Target) > EPS) moving = true }
        slashP = moveToward(slashP, slashTarget, slashStep).also { if (abs(it - slashTarget) > EPS) moving = true }
        return moving
    }

    fun draw(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        bodyHeightPx: Float,
        alpha: Float
    ) {
        val clampedAlpha = alpha.coerceIn(0f, 1f)
        if (clampedAlpha <= 0.015f || bodyHeightPx <= 1f) return

        val h = bodyHeightPx
        val w1 = easeOutCubic(wave1P)
        val w2 = easeOutCubic(wave2P)
        val w3 = easeOutCubic(wave3P)
        val sl = easeInOutCubic(slashP)

        // Dynamic auto-centering bounds matching real iOS horizontal shift per wave
        val tlX = SLASH_CROSS_X - SLASH_HALF_SPAN
        val brX = SLASH_CROSS_X + SLASH_HALF_SPAN
        val slashLeft = tlX - SLASH_STROKE_W * 0.45f
        val slashRight = tlX + (brX - tlX) * sl + SLASH_STROKE_W * 0.3f

        val w1Right = WAVE_ORIGIN_X + WAVE1_R + WAVE_STROKE_W * 0.5f
        val w2Right = WAVE_ORIGIN_X + WAVE2_R + WAVE_STROKE_W * 0.5f
        val w3Right = WAVE_ORIGIN_X + WAVE3_R + WAVE_STROKE_W * 0.5f

        val leftBound = if (sl > 0.01f) {
            lerp(BODY_LEFT, min(BODY_LEFT, slashLeft), sl.coerceAtMost(0.85f))
        } else {
            BODY_LEFT
        }
        val waveRight = max(
            0f,
            max(
                lerp(0f, w1Right, w1),
                max(lerp(0f, w2Right, w2), lerp(0f, w3Right, w3))
            )
        )
        val rightBound = max(waveRight, if (sl > 0.01f) slashRight else 0f)
        val frontX = centerX - (leftBound + rightBound) * 0.5f * h

        val bodyAlpha = (clampedAlpha * BODY_BASE_ALPHA).toInt().coerceIn(0, 255)
        bodyPaint.color = Color.argb(bodyAlpha, ICON_R, ICON_G, ICON_B)
        wavePaint.strokeWidth = max(WAVE_STROKE_W * h, 1.5f)

        buildSpeakerBodyPath(frontX, centerY, h)

        if (sl > 0.005f) {
            val pad = h * 0.22f
            layerRect.set(
                frontX + min(BODY_LEFT, tlX) * h - pad,
                centerY - CONE_HALF_H * h - pad,
                frontX + max(rightBound, brX) * h + pad,
                centerY + CONE_HALF_H * h + pad
            )
            val saved = canvas.saveLayer(layerRect, null)
            canvas.drawPath(bodyPath, bodyPaint)

            val x0 = frontX + tlX * h
            val y0 = centerY - SLASH_HALF_SPAN * h
            val x1 = frontX + (tlX + (brX - tlX) * sl) * h
            val y1 = centerY + (-SLASH_HALF_SPAN + SLASH_HALF_SPAN * 2f * sl) * h

            // Co-moving transparent cutout punches cleanly through the speaker body
            cutoutPaint.strokeWidth = max(SLASH_CUTOUT_W * h, 2.5f)
            canvas.drawLine(x0, y0, x1, y1, cutoutPaint)

            // Crisp round-capped diagonal slash
            val slashAlpha = (clampedAlpha * SLASH_BASE_ALPHA).toInt().coerceIn(0, 255)
            slashPaint.color = Color.argb(slashAlpha, ICON_R, ICON_G, ICON_B)
            slashPaint.strokeWidth = max(SLASH_STROKE_W * h, 1.4f)
            canvas.drawLine(x0, y0, x1, y1, slashPaint)

            canvas.restoreToCount(saved)
        } else {
            canvas.drawPath(bodyPath, bodyPaint)
        }

        // Draw waves expanding symmetrically from the middle outward toward top & bottom
        val ox = frontX + WAVE_ORIGIN_X * h
        drawWave(canvas, ox, centerY, WAVE1_R * h, w1, clampedAlpha)
        drawWave(canvas, ox, centerY, WAVE2_R * h, w2, clampedAlpha)
        drawWave(canvas, ox, centerY, WAVE3_R * h, w3, clampedAlpha)
    }

    private fun drawWave(
        canvas: Canvas,
        originX: Float,
        centerY: Float,
        radius: Float,
        easedProgress: Float,
        hudAlpha: Float
    ) {
        if (easedProgress <= 0.01f) return
        val fade = smoothstep(0.0f, 0.55f, easedProgress)
        val alphaInt = (hudAlpha * fade * BODY_BASE_ALPHA).toInt().coerceIn(0, 255)
        if (alphaInt <= 1) return

        val halfSweep = WAVE_HALF_SWEEP_DEG * easedProgress
        val sweep = max(halfSweep * 2f, 0.5f)

        wavePaint.color = Color.argb(alphaInt, ICON_R, ICON_G, ICON_B)
        arcRect.set(originX - radius, centerY - radius, originX + radius, centerY + radius)
        canvas.drawArc(arcRect, -sweep * 0.5f, sweep, false, wavePaint)
    }

    /**
     * Smooth SF Symbols speaker silhouette with rounded back box,
     * gentle concave shoulder transition, and softly rounded front cone tips.
     */
    private fun buildSpeakerBodyPath(frontX: Float, cy: Float, h: Float) {
        fun px(nx: Float): Float = frontX + nx * h
        fun py(ny: Float): Float = cy + ny * h

        val backR = 0.112f
        val boxEnd = -0.408f
        val slopeStartX = -0.336f
        val slopeEndX = -0.108f
        val tipR = 0.082f

        bodyPath.reset()
        // Left vertical edge going up (symmetric top-to-bottom)
        bodyPath.moveTo(px(BODY_LEFT), py(-BOX_HALF_H + backR))
        // Top-left rounded corner
        bodyPath.quadTo(px(BODY_LEFT), py(-BOX_HALF_H), px(BODY_LEFT + backR), py(-BOX_HALF_H))
        // Top edge of back box
        bodyPath.lineTo(px(boxEnd), py(-BOX_HALF_H))
        // Smooth concave shoulder into upper cone slope
        bodyPath.quadTo(px(-0.366f), py(-BOX_HALF_H), px(slopeStartX), py(-BOX_HALF_H - 0.036f))
        // Upper cone slope up to softly rounded top tip
        bodyPath.lineTo(px(slopeEndX), py(-CONE_HALF_H + 0.032f))
        // Rounded top-front cone tip meeting vertical front face
        bodyPath.cubicTo(
            px(-0.044f), py(-CONE_HALF_H - 0.014f),
            px(0.0f), py(-CONE_HALF_H + 0.018f),
            px(0.0f), py(-CONE_HALF_H + tipR)
        )
        // Flat vertical front face
        bodyPath.lineTo(px(0.0f), py(CONE_HALF_H - tipR))
        // Rounded bottom-front cone tip
        bodyPath.cubicTo(
            px(0.0f), py(CONE_HALF_H - 0.018f),
            px(-0.044f), py(CONE_HALF_H + 0.014f),
            px(slopeEndX), py(CONE_HALF_H - 0.032f)
        )
        // Lower cone slope back to bottom shoulder
        bodyPath.lineTo(px(slopeStartX), py(BOX_HALF_H + 0.036f))
        // Smooth concave lower shoulder
        bodyPath.quadTo(px(-0.366f), py(BOX_HALF_H), px(boxEnd), py(BOX_HALF_H))
        // Bottom edge of back box
        bodyPath.lineTo(px(BODY_LEFT + backR), py(BOX_HALF_H))
        // Bottom-left rounded corner
        bodyPath.quadTo(px(BODY_LEFT), py(BOX_HALF_H), px(BODY_LEFT), py(BOX_HALF_H - backR))
        bodyPath.close()
    }

    private fun updateTargets(fillRatio: Float) {
        val f = fillRatio.coerceIn(0f, 1f)
        val muted = f <= MUTE_THRESHOLD
        slashTarget = if (muted) 1f else 0f
        wave1Target = if (!muted) 1f else 0f
        wave2Target = if (!muted && f >= WAVE2_THRESHOLD) 1f else 0f
        wave3Target = if (!muted && f >= WAVE3_THRESHOLD) 1f else 0f
    }

    private fun moveToward(cur: Float, target: Float, maxDelta: Float): Float {
        return when {
            cur < target -> min(cur + maxDelta, target)
            cur > target -> max(cur - maxDelta, target)
            else -> cur
        }
    }

    private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t

    private fun easeOutCubic(t: Float): Float {
        val u = 1f - t.coerceIn(0f, 1f)
        return 1f - u * u * u
    }

    private fun easeInOutCubic(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return if (x < 0.5f) {
            4f * x * x * x
        } else {
            val u = -2f * x + 2f
            1f - (u * u * u) * 0.5f
        }
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(0.0001f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
