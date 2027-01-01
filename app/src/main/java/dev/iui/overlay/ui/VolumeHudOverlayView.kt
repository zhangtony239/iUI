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
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Custom View hosting the Liquid Glass volume capsule composited over Android's
 * native system `BackgroundBlurDrawable` (with seamless fallback tint if disabled),
 * 120Hz spring physics, dynamic speaker/mute glyph, and direct vertical touch scrubbing.
 */
class VolumeHudOverlayView(
    context: Context,
    wideWidthPx: Float,
    narrowWidthPx: Float,
    narrowHoldWidthPx: Float,
    overshootWidthPx: Float,
    dragWidthPx: Float,
    baseHeightPx: Float,
    wideLeftPx: Float,
    narrowGapPx: Float,
    dragCenterX: Float,
    screenHeightPx: Float,
    maskMaxDepthPx: Float,
    private val onMaskTargetsChanged: (depthUpPx: Float, depthDownPx: Float) -> Unit,
    private val onTouchabilityChanged: (touchable: Boolean) -> Unit,
    private val onDragStart: () -> Float,
    private val onDragRatio: (rawRatio: Float) -> Unit,
    private val onDragEnd: () -> Unit
) : View(context), Choreographer.FrameCallback {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density

    private val blurBridge = SystemBlurBridge(context)
    private val blurRadiusPx = dp(22f).roundToInt().coerceIn(24, 96)

    private val shader = RuntimeShader(LiquidGlassShaders.LIQUID_GLASS_VOLUME_AGSL)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.shader = this@VolumeHudOverlayView.shader
    }

    private val fallbackTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fallbackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fallbackRect = RectF()
    private val fallbackClipPath = Path()

    private val speakerIcon = SpeakerIconRenderer()
    private var speakerNeedsSnap = true
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, 500, false)
        setShadowLayer(dp(4f), 0f, dp(1f), Color.argb(95, 0, 0, 0))
    }

    private val choreographer = Choreographer.getInstance()
    private var loopRunning = false
    private var lastFrameNanos = 0L

    private var isDragging = false
    private var dragStartY = 0f
    private var dragStartRatio = 0f
    private var darkBackground = false

    val stateMachine = VolumeHudStateMachine(
        density = density,
        wideWidthPx = wideWidthPx,
        narrowWidthPx = narrowWidthPx,
        narrowHoldWidthPx = narrowHoldWidthPx,
        overshootWidthPx = overshootWidthPx,
        dragWidthPx = dragWidthPx,
        baseHeightPxValue = baseHeightPx,
        wideLeftPx = wideLeftPx,
        narrowGapPx = narrowGapPx,
        dragCenterX = dragCenterX,
        screenHeightPx = screenHeightPx,
        maskMaxDepthPx = maskMaxDepthPx,
        onWakeLoop = { ensureLoopRunning() },
        onMaskTargetsChanged = onMaskTargetsChanged,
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
        isDragging = false
        speakerNeedsSnap = true
        blurBridge.clear()
        stateMachine.hideImmediately()
        stopLoop()
        invalidate()
    }

    fun destroy() {
        stopLoop()
        blurBridge.detach()
        stateMachine.destroy()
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
        if (stateMachine.mode != VolumeHudStateMachine.Mode.HIDDEN || stateMachine.alpha.value > 0.005f) {
            ensureLoopRunning()
        }
    }

    override fun onDetachedFromWindow() {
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

        val stateMoving = stateMachine.stepAll(dt)
        val iconTargetFill = stateMachine.fill.target
        val iconMoving = if (speakerNeedsSnap && stateMachine.alpha.value > 0.003f) {
            speakerIcon.snapToFill(iconTargetFill)
            speakerNeedsSnap = false
            false
        } else if (stateMachine.alpha.value > 0.003f) {
            speakerIcon.step(dt, iconTargetFill)
        } else {
            speakerNeedsSnap = true
            false
        }
        val moving = stateMoving || iconMoving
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

        val w = stateMachine.widthPx.value.coerceAtLeast(2f)
        val h = stateMachine.heightPx.value.coerceAtLeast(16f)
        val centerX = stateMachine.centerX.value
        val centerY = height * 0.5f + stateMachine.offsetY.value
        val fillRatio = stateMachine.fill.value.coerceIn(0f, 1f)
        val clampedAlpha = currentAlpha.coerceIn(0f, 1f)

        if (!canvas.isHardwareAccelerated) {
            blurBridge.clear()
            drawSoftwareFallback(canvas, centerX, centerY, w, h, fillRatio, clampedAlpha)
            drawSpeakerGlyph(canvas, centerX, centerY, w, h, fillRatio, clampedAlpha)
            drawVolumeLabel(canvas, centerX, centerY - h * 0.5f, clampedAlpha)
            return
        }

        // Inset the system blur rect by 0.5px so zero blurred pixels peek outside the dark outer bezel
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
        shader.setFloatUniform("uHorizontal", 0f)
        shader.setFloatUniform("uDarkMode", if (darkBackground) 1f else 0f)
        shader.setFloatUniform("uDragShadow", 0f)

        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)

        drawSpeakerGlyph(canvas, centerX, centerY, w, h, fillRatio, clampedAlpha)
        drawVolumeLabel(canvas, centerX, centerY - h * 0.5f, clampedAlpha)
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
            canvas.drawRect(left, bottom - h * fillRatio, right, bottom, fallbackFillPaint)
            canvas.restore()
        }
    }

    private fun drawVolumeLabel(
        canvas: Canvas,
        centerX: Float,
        capsuleTopY: Float,
        hudAlpha: Float
    ) {
        val labelAlpha = (stateMachine.labelAlpha() * hudAlpha).coerceIn(0f, 1f)
        if (labelAlpha <= 0.01f) return

        val dragW = stateMachine.dragWidthPx()
        labelPaint.textSize = (dragW * 0.225f).coerceIn(dp(11.5f), dp(15f))
        labelPaint.alpha = (labelAlpha * 255f).roundToInt().coerceIn(0, 255)
        labelPaint.setShadowLayer(
            dp(4f),
            0f,
            dp(1f),
            Color.argb((labelAlpha * 95f).roundToInt().coerceIn(0, 255), 0, 0, 0)
        )

        val gapPx = dragW * 0.16f
        val baselineY = capsuleTopY - gapPx - labelPaint.fontMetrics.descent
        canvas.drawText("音量", centerX, baselineY, labelPaint)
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
        val narrow = stateMachine.narrowWidthPx()
        val wide = stateMachine.wideWidthPx()
        val span = (wide - narrow).coerceAtLeast(1f)
        val widthFactor = (((w - narrow) / span) - 0.35f) / 0.55f
        val glyphAlpha = (widthFactor.coerceIn(0f, 1f) * hudAlpha.coerceIn(0f, 1f))
        if (glyphAlpha <= 0.02f) return

        // Calibrated directly from 120fps speaker_icon capture: cone height = 52/163 ≈ 0.32*W,
        // vertically centered inside the bottom semicircle (≈ 0.49*W above capsule bottom edge).
        val bodyH = (w * 0.32f).coerceIn(dp(10f), dp(21f))
        val iconCenterY = centerY + h * 0.5f - w * 0.49f

        if (speakerNeedsSnap) {
            speakerIcon.snapToFill(stateMachine.fill.target)
            speakerNeedsSnap = false
        }
        speakerIcon.draw(canvas, centerX, iconCenterY, bodyH, glyphAlpha)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (stateMachine.mode == VolumeHudStateMachine.Mode.HIDDEN && !isDragging) {
            return false
        }

        val baseH = stateMachine.baseHeightPx()
        val trackTop = (height - baseH) * 0.5f
        val trackBottom = trackTop + baseH
        val hitRight = stateMachine.dragRightBoundPx()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.x > hitRight || event.y < trackTop - dp(24f) || event.y > trackBottom + dp(24f)) {
                    return false
                }
                isDragging = true
                dragStartY = event.y
                dragStartRatio = onDragStart().coerceIn(0f, 1f)
                stateMachine.onDragStart(dragStartRatio)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!isDragging) return false
                dispatchRelativeDragY(event.y, baseH)
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!isDragging) return false
                isDragging = false
                stateMachine.onDragEnd()
                onDragEnd()
                return true
            }
        }
        return isDragging
    }

    private fun dispatchRelativeDragY(y: Float, trackHeight: Float) {
        // Keep dragStartY anchored for the full gesture so reversing after overscroll waits to cross 0/1
        val rawRatio = dragStartRatio + (dragStartY - y) / trackHeight.coerceAtLeast(1f)
        val clamped = rawRatio.coerceIn(0f, 1f)
        stateMachine.onDragScrub(clamped, rawRatio)
        onDragRatio(rawRatio)
    }
}
