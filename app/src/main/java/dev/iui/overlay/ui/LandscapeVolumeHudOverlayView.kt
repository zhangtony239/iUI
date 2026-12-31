package dev.iui.overlay.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Horizontal top-center Liquid Glass volume capsule for both landscape orientations.
 *
 * - Unified across left & right landscape: left = 0%, right = 100%, top-center.
 * - Direct taps and swipes are ignored; a short long-press enters horizontal scrubbing.
 * - Safely degrades when Canvas is software-rendered so rotation never crashes.
 */
class LandscapeVolumeHudOverlayView(
    context: Context,
    wideLengthPx: Float,
    wideThicknessPx: Float,
    wideTopPx: Float,
    narrowLengthPx: Float,
    narrowThicknessPx: Float,
    narrowHoldThicknessPx: Float,
    overshootThicknessPx: Float,
    narrowTopPx: Float,
    dragLengthPx: Float,
    dragThicknessPx: Float,
    dragTopPx: Float,
    screenWidthPx: Float,
    private val onTouchabilityChanged: (touchable: Boolean) -> Unit,
    private val onLongPressHaptic: () -> Unit,
    private val onDragStart: () -> Float,
    private val onDragRatio: (rawRatio: Float) -> Unit,
    private val onDragEnd: () -> Unit
) : View(context), Choreographer.FrameCallback {

    companion object {
        private const val LONG_PRESS_DELAY_MS = 280L
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val blurBridge = SystemBlurBridge(context)
    private val blurRadiusPx = dp(22f).roundToInt().coerceIn(24, 96)

    private val shader = RuntimeShader(LiquidGlassShaders.LIQUID_GLASS_VOLUME_AGSL)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.shader = this@LandscapeVolumeHudOverlayView.shader
    }

    private val fallbackTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fallbackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fallbackRect = RectF()
    private val fallbackClipPath = Path()

    private val glyphFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glyphStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val speakerPath = Path()
    private val arcRect = RectF()
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.create(Typeface.DEFAULT, 500, false)
        setShadowLayer(dp(4f), 0f, dp(1f), Color.argb(95, 0, 0, 0))
    }

    private val choreographer = Choreographer.getInstance()
    private var loopRunning = false
    private var lastFrameNanos = 0L

    private val touchHandler = Handler(Looper.getMainLooper())
    private val touchSlopPx = dp(10f)
    private var longPressPending = false
    private var downX = 0f
    private var downY = 0f
    private var isDragging = false
    private var dragStartX = 0f
    private var dragStartRatio = 0f
    private var darkBackground = false

    private val longPressRunnable = Runnable {
        if (!longPressPending || stateMachine.mode == LandscapeVolumeHudStateMachine.Mode.HIDDEN) {
            return@Runnable
        }
        longPressPending = false
        isDragging = true
        dragStartX = downX
        dragStartRatio = onDragStart().coerceIn(0f, 1f)
        onLongPressHaptic()
        stateMachine.onDragStart(dragStartRatio)
    }

    val stateMachine = LandscapeVolumeHudStateMachine(
        density = density,
        wideLengthPx = wideLengthPx,
        wideThicknessPx = wideThicknessPx,
        wideTopPx = wideTopPx,
        narrowLengthPx = narrowLengthPx,
        narrowThicknessPx = narrowThicknessPx,
        narrowHoldThicknessPx = narrowHoldThicknessPx,
        overshootThicknessPx = overshootThicknessPx,
        narrowTopPx = narrowTopPx,
        dragLengthPx = dragLengthPx,
        dragThicknessPx = dragThicknessPx,
        dragTopPx = dragTopPx,
        screenWidthPx = screenWidthPx,
        onWakeLoop = { ensureLoopRunning() },
        onTouchabilityChanged = onTouchabilityChanged
    )

    init {
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
    }

    fun setDarkBackground(isDark: Boolean) {
        if (darkBackground == isDark) return
        darkBackground = isDark
        if (stateMachine.alpha.value > 0.003f) {
            invalidate()
        }
    }

    fun hideImmediately() {
        cancelPendingLongPress()
        isDragging = false
        blurBridge.clear()
        stateMachine.hideImmediately()
        stopLoop()
        invalidate()
    }

    fun destroy() {
        cancelPendingLongPress()
        stopLoop()
        blurBridge.detach()
        stateMachine.destroy()
    }

    private fun cancelPendingLongPress() {
        longPressPending = false
        touchHandler.removeCallbacks(longPressRunnable)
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
        blurBridge.attach(this)
        if (stateMachine.mode != LandscapeVolumeHudStateMachine.Mode.HIDDEN || stateMachine.alpha.value > 0.005f) {
            ensureLoopRunning()
        }
    }

    override fun onDetachedFromWindow() {
        cancelPendingLongPress()
        blurBridge.detach()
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

        val moving = stateMachine.stepAll(dt)
        invalidate()

        if (moving) {
            choreographer.postFrameCallback(this)
        } else {
            loopRunning = false
        }
    }

    override fun onDraw(canvas: Canvas) {
        val currentAlpha = stateMachine.alpha.value
        if (currentAlpha <= 0.003f || width <= 0 || height <= 0) {
            blurBridge.clear()
            return
        }

        val w = stateMachine.widthPx.value.coerceAtLeast(16f)
        val h = stateMachine.heightPx.value.coerceAtLeast(2f)
        val centerX = width * 0.5f + stateMachine.offsetX.value
        val centerY = stateMachine.centerY.value
        val fillRatio = stateMachine.fill.value.coerceIn(0f, 1f)
        val clampedAlpha = currentAlpha.coerceIn(0f, 1f)

        if (!canvas.isHardwareAccelerated) {
            blurBridge.clear()
            drawSoftwareFallback(canvas, centerX, centerY, w, h, fillRatio, clampedAlpha)
            drawSpeakerGlyph(canvas, centerX, centerY, w, h, fillRatio, clampedAlpha)
            drawVolumeLabel(canvas, centerX - w * 0.5f, centerY, clampedAlpha)
            return
        }

        val inset = 0.5f
        val blurLeft = (centerX - w * 0.5f + inset).roundToInt()
        val blurTop = (centerY - h * 0.5f + inset).roundToInt()
        val blurRight = (centerX + w * 0.5f - inset).roundToInt()
        val blurBottom = (centerY + h * 0.5f - inset).roundToInt()
        val blurCornerRadius = (minOf(w, h) * 0.5f - inset).coerceAtLeast(0f)
        val blurActive = blurBridge.draw(
            canvas = canvas,
            left = blurLeft,
            top = blurTop,
            right = blurRight,
            bottom = blurBottom,
            cornerRadius = blurCornerRadius,
            blurRadiusPx = blurRadiusPx,
            alpha = (clampedAlpha * 255f).roundToInt()
        )

        shader.setFloatUniform("uSize", width.toFloat(), height.toFloat())
        shader.setFloatUniform("uCapsuleCenter", centerX, centerY)
        shader.setFloatUniform("uCapsuleSize", w, h)
        shader.setFloatUniform("uFill", fillRatio)
        shader.setFloatUniform("uAlpha", clampedAlpha)
        shader.setFloatUniform("uHighlightBoost", stateMachine.highlight.value.coerceIn(0f, 1f))
        shader.setFloatUniform("uScale", (density / 2.75f).coerceIn(0.75f, 1.5f))
        shader.setFloatUniform("uBlurActive", if (blurActive) 1f else 0f)
        shader.setFloatUniform("uHorizontal", 1f)
        shader.setFloatUniform("uDarkMode", if (darkBackground) 1f else 0f)
        shader.setFloatUniform("uDragShadow", stateMachine.labelAlpha().coerceIn(0f, 1f))

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)

        drawSpeakerGlyph(canvas, centerX, centerY, w, h, fillRatio, clampedAlpha)
        drawVolumeLabel(canvas, centerX - w * 0.5f, centerY, clampedAlpha)
    }

    private fun drawSoftwareFallback(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        w: Float,
        h: Float,
        fillRatio: Float,
        hudAlpha: Float
    ) {
        val left = centerX - w * 0.5f
        val top = centerY - h * 0.5f
        val right = centerX + w * 0.5f
        val bottom = centerY + h * 0.5f
        val r = minOf(w, h) * 0.5f

        fallbackRect.set(left, top, right, bottom)
        fallbackTrackPaint.color = Color.argb((hudAlpha * 0.52f * 255f).roundToInt(), 36, 36, 40)
        canvas.drawRoundRect(fallbackRect, r, r, fallbackTrackPaint)

        if (fillRatio > 0.002f) {
            fallbackClipPath.reset()
            fallbackClipPath.addRoundRect(fallbackRect, r, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(fallbackClipPath)
            fallbackFillPaint.color = Color.argb((hudAlpha * 0.88f * 255f).roundToInt(), 252, 253, 255)
            canvas.drawRect(left, top, left + w * fillRatio, bottom, fallbackFillPaint)
            canvas.restore()
        }
    }

    private fun drawVolumeLabel(
        canvas: Canvas,
        capsuleLeftX: Float,
        centerY: Float,
        hudAlpha: Float
    ) {
        val labelAlpha = (stateMachine.labelAlpha() * hudAlpha).coerceIn(0f, 1f)
        if (labelAlpha <= 0.01f) return

        val dragH = stateMachine.dragThicknessPx()
        // Calibrated from landscape drag screenshot: label height ~0.34*thick, gap ~0.44*thick,
        // right-aligned to the left of the capsule and vertically centered on the pill midline.
        labelPaint.textSize = (dragH * 0.34f).coerceIn(dp(11.5f), dp(15f))
        labelPaint.alpha = (labelAlpha * 255f).roundToInt().coerceIn(0, 255)
        labelPaint.setShadowLayer(
            dp(4f),
            0f,
            dp(1f),
            Color.argb((labelAlpha * 95f).roundToInt().coerceIn(0, 255), 0, 0, 0)
        )

        val gapPx = (dragH * 0.44f).coerceIn(dp(12f), dp(20f))
        val fm = labelPaint.fontMetrics
        val baselineY = centerY - (fm.ascent + fm.descent) * 0.5f
        canvas.drawText("音量", capsuleLeftX - gapPx, baselineY, labelPaint)
    }

    private fun drawSpeakerGlyph(
        canvas: Canvas,
        centerX: Float,
        centerY: Float,
        w: Float,
        h: Float,
        fillRatio: Float,
        hudAlpha: Float
    ) {
        val narrow = stateMachine.narrowThicknessPx()
        val wide = stateMachine.wideThicknessPx()
        val span = (wide - narrow).coerceAtLeast(1f)
        val thickFactor = (((h - narrow) / span) - 0.35f) / 0.55f
        val glyphAlpha = (thickFactor.coerceIn(0f, 1f) * hudAlpha.coerceIn(0f, 1f))
        if (glyphAlpha <= 0.02f) return

        // Calibrated directly from iOS landscape screenshot: size ≈ 0.43*H, centerX = left + 0.68*H
        val iconSize = (h * 0.43f).coerceIn(dp(12f), dp(22f))
        val iconCenterX = (centerX - w * 0.5f) + h * 0.68f
        val iconCenterY = centerY

        val fillRightX = (centerX - w * 0.5f) + w * fillRatio
        val coveredByFill = fillRightX >= iconCenterX + iconSize * 0.25f
        val baseRgb = if (coveredByFill) {
            Color.rgb(122, 124, 130)
        } else {
            Color.rgb(225, 228, 234)
        }
        val finalColor = Color.argb(
            (glyphAlpha * if (coveredByFill) 235f else 205f).roundToInt().coerceIn(0, 255),
            Color.red(baseRgb),
            Color.green(baseRgb),
            Color.blue(baseRgb)
        )

        glyphFillPaint.color = finalColor
        glyphStrokePaint.color = finalColor
        glyphStrokePaint.strokeWidth = (iconSize * 0.105f).coerceAtLeast(1.8f)

        val bodyLeft = iconCenterX - iconSize * 0.44f
        val coneRight = iconCenterX - iconSize * 0.03f
        val boxHalfH = iconSize * 0.18f
        val coneHalfH = iconSize * 0.38f

        speakerPath.reset()
        speakerPath.moveTo(bodyLeft, iconCenterY - boxHalfH)
        speakerPath.lineTo(bodyLeft + iconSize * 0.18f, iconCenterY - boxHalfH)
        speakerPath.lineTo(coneRight, iconCenterY - coneHalfH)
        speakerPath.lineTo(coneRight, iconCenterY + coneHalfH)
        speakerPath.lineTo(bodyLeft + iconSize * 0.18f, iconCenterY + boxHalfH)
        speakerPath.lineTo(bodyLeft, iconCenterY + boxHalfH)
        speakerPath.close()
        canvas.drawPath(speakerPath, glyphFillPaint)

        val originX = coneRight - iconSize * 0.02f
        if (fillRatio <= 0.005f) {
            val s = iconSize * 0.42f
            canvas.drawLine(
                iconCenterX - s * 0.85f,
                iconCenterY - s * 0.85f,
                iconCenterX + s * 0.90f,
                iconCenterY + s * 0.85f,
                glyphStrokePaint
            )
            return
        }

        val waveCount = when {
            fillRatio >= 0.66f -> 3
            fillRatio >= 0.33f -> 2
            else -> 1
        }
        for (i in 1..waveCount) {
            val r = iconSize * (0.17f + i * 0.125f)
            arcRect.set(originX - r, iconCenterY - r, originX + r, iconCenterY + r)
            val sweep = 66f + i * 6f
            canvas.drawArc(arcRect, -sweep * 0.5f, sweep, false, glyphStrokePaint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (stateMachine.mode == LandscapeVolumeHudStateMachine.Mode.HIDDEN && !isDragging) {
            return false
        }

        val bounds = stateMachine.currentHitBounds()
        val pillCX = width * 0.5f + bounds[0]
        val pillTop = bounds[1]
        val pillW = bounds[2]
        val pillH = bounds[3]
        val pad = dp(12f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val insidePill = event.x >= pillCX - pillW * 0.5f - pad &&
                    event.x <= pillCX + pillW * 0.5f + pad &&
                    event.y >= pillTop - pad &&
                    event.y <= pillTop + pillH + pad
                if (!insidePill) return false

                // Direct taps and quick swipes are ignored; only a sustained long-press starts dragging
                downX = event.x
                downY = event.y
                longPressPending = true
                touchHandler.removeCallbacks(longPressRunnable)
                touchHandler.postDelayed(longPressRunnable, LONG_PRESS_DELAY_MS)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (longPressPending) {
                    val moved = abs(event.x - downX) > touchSlopPx || abs(event.y - downY) > touchSlopPx
                    if (moved) {
                        cancelPendingLongPress()
                        return false
                    }
                    return true
                }
                if (!isDragging) return false
                dispatchRelativeDragX(event.x)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (longPressPending) {
                    cancelPendingLongPress()
                    return false
                }
                if (!isDragging) return false
                isDragging = false
                stateMachine.onDragEnd()
                onDragEnd()
                return true
            }
        }
        return isDragging
    }

    private fun dispatchRelativeDragX(x: Float) {
        val trackLen = stateMachine.dragLengthPx().coerceAtLeast(1f)
        val rawRatio = dragStartRatio + (x - dragStartX) / trackLen
        val clamped = rawRatio.coerceIn(0f, 1f)
        stateMachine.onDragScrub(clamped, rawRatio)
        onDragRatio(rawRatio)
    }
}
