package dev.iui.overlay.ui

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager

/**
 * Owns the four ultra-lightweight `TYPE_ACCESSIBILITY_OVERLAY` windows:
 * 1. Full-screen non-touchable dim scrim (fades in while touch-dragging volume).
 * 2. Left-edge non-touchable recessed black mask (emerges on hold).
 * 3. Left-edge Liquid Glass volume capsule (dynamic touchability).
 * 4. Bottom interactive Home Indicator bar (iPhone 14 proportions).
 */
class OverlayManager(
    private val service: AccessibilityService,
    private val onTriggerHome: () -> Unit,
    private val onVolumeDragRatio: (rawRatio: Float) -> Unit,
    private val onVolumeDragStart: () -> Float,
    private val onVolumeDragEnd: () -> Unit,
    private val onVolumeLongPressHaptic: () -> Unit = {}
) {
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var attached = false
    private var isLandscapeAttached = false
    private var lastScreenW = 0
    private var lastScreenH = 0
    private var silenced = false
    private var screenInteractive = true
    private var volumeTouchable = false
    private var lastLightBg = false

    private var homeBarView: HomeBarOverlayView? = null
    private var homeBarParams: WindowManager.LayoutParams? = null
    private var homeBarTouchView: View? = null
    private var homeBarTouchParams: WindowManager.LayoutParams? = null

    private var scrimView: DimScrimOverlayView? = null
    private var scrimParams: WindowManager.LayoutParams? = null

    private var maskView: RecessedMaskOverlayView? = null
    private var maskParams: WindowManager.LayoutParams? = null

    private var volumeView: VolumeHudOverlayView? = null
    private var landscapeVolumeView: LandscapeVolumeHudOverlayView? = null
    private var volumeParams: WindowManager.LayoutParams? = null

    private fun density(): Float = service.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density()).toInt()

    private var maskMaxDepthPx = 0f

    fun attach() {
        if (attached) return
        val bounds = windowManager.maximumWindowMetrics.bounds
        val screenW = bounds.width()
        val screenH = bounds.height()
        if (screenW <= 0 || screenH <= 0) return

        val isLandscape = screenW > screenH
        isLandscapeAttached = isLandscape
        lastScreenW = screenW
        lastScreenH = screenH

        // 1. Bottom Home Indicator bar
        //    - Portrait (iPhone 14): 134 / 390 of screen width
        //    - Landscape (calibrated from real iOS capture: 412 / 1602 = 0.2572 of screen width)
        val pillW = if (isLandscape) {
            (screenW * 0.2572f).coerceIn(dp(172f).toFloat(), dp(268f).toFloat())
        } else {
            (screenW * (134f / 390f)).coerceIn(dp(104f).toFloat(), dp(156f).toFloat())
        }
        val pillH = dp(5f).toFloat().coerceAtLeast(10f)
        val restBottom = if (isLandscape) dp(8.5f).toFloat() else dp(9f).toFloat()

        val homeWinW = (pillW + dp(40f)).toInt().coerceAtMost(screenW)
        // Decouple visual and touch windows (zero updateViewLayout, zero Surface resize jitter):
        // - Visual window stays permanently 56dp (FLAG_NOT_TOUCHABLE) for full 26dp lift headroom.
        // - Touch window stays permanently 28dp so bottom App controls above 28dp stay clickable
        //   while active drags keep tracking past 28dp via InputDispatcher + event.rawY.
        val homeVisualH = dp(56f)
        val homeTouchH = dp(28f)

        val homeLp = createBaseParams(
            width = homeWinW,
            height = homeVisualH,
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            extraFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        )

        val home = HomeBarOverlayView(
            context = service,
            pillWidthPx = pillW,
            pillHeightPx = pillH,
            restingBottomMarginPx = restBottom,
            onTriggerHome = onTriggerHome
        )

        val homeTouchLp = createBaseParams(
            width = homeWinW,
            height = homeTouchH,
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            extraFlags = 0
        )

        val homeTouch = object : View(service) {
            @SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(event: MotionEvent): Boolean {
                return home.onTouchEvent(event)
            }
        }.apply {
            isClickable = true
            isFocusable = false
            setWillNotDraw(true)
        }

        // 0. Full-screen background dim scrim (sits beneath HUD while touch-dragging)
        val scrimLp = createBaseParams(
            width = screenW,
            height = screenH,
            gravity = Gravity.TOP or Gravity.START,
            extraFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        ).apply {
            x = 0
            y = 0
        }
        val scrim = DimScrimOverlayView(context = service)

        if (isLandscape) {
            // Unified top-center horizontal volume HUD for both landscape orientations:
            // - WIDE pill calibrated from real iOS landscape capture (0.2310*W x 0.0750*H, top 0.0250*H)
            // - NARROW pill reuses exact portrait narrow thickness (0.024 / 0.019 / 0.0111 of short side)
            // - No side recessed black mask in landscape
            maskMaxDepthPx = 0f
            val wideLen = (screenW * 0.2310f).coerceIn(dp(168f).toFloat(), dp(248f).toFloat())
            val wideThick = (screenH * 0.0750f).coerceIn(dp(26f).toFloat(), dp(38f).toFloat())
            val wideTop = (screenH * 0.0250f).coerceIn(dp(7f).toFloat(), dp(16f).toFloat())

            val narrowLen = (screenW * 0.275f).coerceIn(dp(180f).toFloat(), dp(296f).toFloat())
            val narrowThick = (screenH * 0.024f).coerceIn(dp(7.5f).toFloat(), dp(11f).toFloat())
            val narrowHoldThick = (screenH * 0.019f).coerceIn(dp(6f).toFloat(), dp(9f).toFloat())
            val overshootThick = (screenH * 0.0111f).coerceIn(dp(3.5f).toFloat(), dp(5.5f).toFloat())
            val narrowTop = (screenH * 0.0152f).coerceIn(dp(4.8f).toFloat(), dp(7.6f).toFloat())

            val dragLen = (wideLen * 1.12f).coerceAtMost(screenW * 0.55f)
            val dragThick = (wideThick * 1.16f).coerceIn(dp(32f).toFloat(), dp(46f).toFloat())
            val dragTop = wideTop + dp(4f).toFloat()

            val volWinW = (maxOf(dragLen + dp(176f).toFloat(), narrowLen * 1.12f + dp(96f).toFloat())).toInt().coerceAtMost(screenW)
            val volWinH = (dragTop + dragThick + dp(72f).toFloat()).toInt().coerceAtMost(screenH)

            val volLp = createBaseParams(
                width = volWinW,
                height = volWinH,
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                extraFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            ).apply {
                x = 0
                y = 0
            }

            val landVol = LandscapeVolumeHudOverlayView(
                context = service,
                wideLengthPx = wideLen,
                wideThicknessPx = wideThick,
                wideTopPx = wideTop,
                narrowLengthPx = narrowLen,
                narrowThicknessPx = narrowThick,
                narrowHoldThicknessPx = narrowHoldThick,
                overshootThicknessPx = overshootThick,
                narrowTopPx = narrowTop,
                dragLengthPx = dragLen,
                dragThicknessPx = dragThick,
                dragTopPx = dragTop,
                screenWidthPx = screenW.toFloat(),
                onTouchabilityChanged = { touchable ->
                    updateVolumeTouchability(touchable)
                },
                onLongPressHaptic = onVolumeLongPressHaptic,
                onDragStart = {
                    scrimView?.setDimmed(true)
                    onVolumeDragStart()
                },
                onDragRatio = onVolumeDragRatio,
                onDragEnd = {
                    scrimView?.setDimmed(false)
                    onVolumeDragEnd()
                }
            )

            runCatching {
                windowManager.addView(scrim, scrimLp)
                windowManager.addView(landVol, volLp)
                windowManager.addView(home, homeLp)
                windowManager.addView(homeTouch, homeTouchLp)
                scrimView = scrim
                scrimParams = scrimLp
                landscapeVolumeView = landVol
                volumeParams = volLp
                homeBarView = home
                homeBarParams = homeLp
                homeBarTouchView = homeTouch
                homeBarTouchParams = homeTouchLp
                attached = true
            }.onFailure {
                runCatching { windowManager.removeView(homeTouch) }
                runCatching { windowManager.removeView(home) }
                runCatching { windowManager.removeView(landVol) }
                runCatching { windowManager.removeView(scrim) }
            }
            return
        }

        // Portrait Volume HUD & split Up/Down flat recessed masks pixel-calibrated from real iOS captures:
        // - WIDE pill: left ≈ 0.0256*W (wider than narrowGapPx!), width ≈ 0.1189*W
        // - NARROW pill: constant gap ≈ 0.0152*W from the live black mask edge (11px @ 724px);
        //   when mask=0 (idle) left = 0.0152*W, when mask=9px (holding) left = 0.0276*W
        // - OVERSHOOT pill: ultra-thin ≈ 0.0111*W, left pinned at mask + narrowGapPx
        // - Resting centerY ≈ 0.352*H (midpoint between physical Up/Down masks!)
        // - Volume UP flat mask: centerY ≈ 0.300*H (-0.052*H), total height ≈ 0.113*H
        // - Volume DOWN flat mask: centerY ≈ 0.404*H (+0.052*H), total height ≈ 0.113*H
        // - Mask max depth ≈ 0.0134*W
        val wideW = (screenW * 0.1189f).coerceIn(dp(38f).toFloat(), dp(56f).toFloat())
        val wideLeft = (screenW * 0.0256f).coerceIn(dp(8f).toFloat(), dp(14f).toFloat())

        val narrowW = (screenW * 0.024f).coerceIn(dp(7.5f).toFloat(), dp(11f).toFloat())
        val narrowHoldW = (screenW * 0.019f).coerceIn(dp(6f).toFloat(), dp(9f).toFloat())
        val narrowGapPx = (screenW * 0.0152f).coerceIn(dp(4.8f).toFloat(), dp(7.6f).toFloat())
        val overshootW = (screenW * 0.0111f).coerceIn(dp(3.5f).toFloat(), dp(5.5f).toFloat())

        val dragW = (screenW * 0.130f).coerceIn(dp(42f).toFloat(), dp(60f).toFloat())
        val dragCenterX = wideLeft + dragW * 0.5f

        val baseH = (screenH * 0.155f).coerceIn(dp(126f).toFloat(), dp(164f).toFloat())

        val maskMaxDepth = (screenW * 0.0134f).coerceIn(dp(4.2f).toFloat(), dp(6.8f).toFloat())
        maskMaxDepthPx = maskMaxDepth
        val maskHalfHeight = screenH * 0.0633f
        val maskOffsetUpY = -screenH * 0.051f
        val maskOffsetDownY = screenH * 0.051f

        val volumeWinW = (wideLeft + dragW + dp(26f)).toInt().coerceAtMost(screenW)
        val volumeWinH = (screenH * 0.265f).toInt().coerceAtLeast((baseH + dp(112f)).toInt())
        val volumeCenterY = (screenH * 0.351f).toInt()
        val volumeTopY = (volumeCenterY - volumeWinH / 2).coerceAtLeast(dp(48f))

        // 2. Recessed left-edge black mask (non-touchable, short flat plateau tracking Up/Down)
        val maskLp = createBaseParams(
            width = dp(18f),
            height = volumeWinH,
            gravity = Gravity.TOP or Gravity.START,
            extraFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        ).apply {
            x = 0
            y = volumeTopY
        }
        val mask = RecessedMaskOverlayView(
            context = service,
            maskHalfHeightPx = maskHalfHeight,
            maskOffsetUpYPx = maskOffsetUpY,
            maskOffsetDownYPx = maskOffsetDownY,
            onMaskDepthChanged = { depthPx ->
                volumeView?.stateMachine?.setLiveMaskDepth(depthPx)
            }
        )

        // 3. Volume HUD capsule (starts NOT_TOUCHABLE so zero left-edge interference when hidden)
        val volLp = createBaseParams(
            width = volumeWinW,
            height = volumeWinH,
            gravity = Gravity.TOP or Gravity.START,
            extraFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        ).apply {
            x = 0
            y = volumeTopY
        }
        val vol = VolumeHudOverlayView(
            context = service,
            wideWidthPx = wideW,
            narrowWidthPx = narrowW,
            narrowHoldWidthPx = narrowHoldW,
            overshootWidthPx = overshootW,
            dragWidthPx = dragW,
            baseHeightPx = baseH,
            wideLeftPx = wideLeft,
            narrowGapPx = narrowGapPx,
            dragCenterX = dragCenterX,
            screenHeightPx = screenH.toFloat(),
            maskMaxDepthPx = maskMaxDepth,
            onMaskTargetsChanged = { _, _ ->
                // Black bezel masks are now driven directly by independent physical key states
                // via OverlayManager.onPhysicalVolumeKeysChanged() so both can recess together!
            },
            onTouchabilityChanged = { touchable ->
                updateVolumeTouchability(touchable)
            },
            onDragStart = {
                scrimView?.setDimmed(true)
                onVolumeDragStart()
            },
            onDragRatio = onVolumeDragRatio,
            onDragEnd = {
                scrimView?.setDimmed(false)
                onVolumeDragEnd()
            }
        )

        runCatching {
            windowManager.addView(scrim, scrimLp)
            windowManager.addView(mask, maskLp)
            windowManager.addView(vol, volLp)
            windowManager.addView(home, homeLp)
            windowManager.addView(homeTouch, homeTouchLp)
            scrimView = scrim
            scrimParams = scrimLp
            maskView = mask
            maskParams = maskLp
            volumeView = vol
            volumeParams = volLp
            homeBarView = home
            homeBarParams = homeLp
            homeBarTouchView = homeTouch
            homeBarTouchParams = homeTouchLp
            attached = true
        }.onFailure {
            runCatching { windowManager.removeView(homeTouch) }
            runCatching { windowManager.removeView(home) }
            runCatching { windowManager.removeView(vol) }
            runCatching { windowManager.removeView(mask) }
            runCatching { windowManager.removeView(scrim) }
        }
    }

    fun detach() {
        if (!attached) return
        attached = false
        volumeView?.destroy()
        landscapeVolumeView?.destroy()
        maskView?.destroy()
        scrimView?.destroy()
        homeBarView?.destroy()

        homeBarTouchView?.let { runCatching { windowManager.removeView(it) } }
        homeBarView?.let { runCatching { windowManager.removeView(it) } }
        volumeView?.let { runCatching { windowManager.removeView(it) } }
        landscapeVolumeView?.let { runCatching { windowManager.removeView(it) } }
        maskView?.let { runCatching { windowManager.removeView(it) } }
        scrimView?.let { runCatching { windowManager.removeView(it) } }

        homeBarTouchView = null
        homeBarView = null
        volumeView = null
        landscapeVolumeView = null
        maskView = null
        scrimView = null
        homeBarTouchParams = null
        homeBarParams = null
        volumeParams = null
        maskParams = null
        scrimParams = null
        volumeTouchable = false
    }

    fun onConfigurationChanged() {
        if (!attached) return
        val bounds = windowManager.maximumWindowMetrics.bounds
        val screenW = bounds.width()
        val screenH = bounds.height()
        if (screenW <= 0 || screenH <= 0) return
        if (screenW == lastScreenW && screenH == lastScreenH) {
            return
        }
        detach()
        attach()
        homeBarView?.snapLightBackground(lastLightBg)
        maskView?.setDarkBackground(!lastLightBg)
        volumeView?.setDarkBackground(!lastLightBg)
        landscapeVolumeView?.setDarkBackground(!lastLightBg)
        if (silenced || !screenInteractive) {
            hideAllImmediately()
        } else {
            homeBarView?.visibility = View.VISIBLE
            homeBarTouchView?.visibility = View.VISIBLE
            volumeView?.visibility = View.VISIBLE
            landscapeVolumeView?.visibility = View.VISIBLE
            maskView?.visibility = View.VISIBLE
        }
    }

    fun setSilenced(isSilenced: Boolean) {
        if (silenced == isSilenced) return
        silenced = isSilenced
        applyGlobalVisibility()
    }

    fun onScreenInteractiveChanged(interactive: Boolean) {
        screenInteractive = interactive
        applyGlobalVisibility()
    }

    fun setHomeBarLightBackground(isLightBg: Boolean) {
        lastLightBg = isLightBg
        val isDarkBg = !isLightBg
        homeBarView?.setLightBackground(isLightBg)
        maskView?.setDarkBackground(isDarkBg)
        volumeView?.setDarkBackground(isDarkBg)
        landscapeVolumeView?.setDarkBackground(isDarkBg)
    }

    fun onVolumeStep(
        isUp: Boolean,
        normalizedVolume: Float,
        isHoldRepeat: Boolean,
        hitBoundary: Boolean
    ) {
        if (!attached || silenced || !screenInteractive) return
        volumeView?.stateMachine?.onVolumeStep(isUp, normalizedVolume, isHoldRepeat, hitBoundary)
        landscapeVolumeView?.stateMachine?.onVolumeStep(isUp, normalizedVolume, isHoldRepeat, hitBoundary)
    }

    fun onVolumeHoldStarted(isUp: Boolean) {
        if (!attached || silenced || !screenInteractive) return
        volumeView?.stateMachine?.onHoldStarted(isUp)
        landscapeVolumeView?.stateMachine?.onHoldStarted(isUp)
    }

    fun onVolumeKeyReleased(isUp: Boolean) {
        volumeView?.stateMachine?.onKeyReleased(isUp)
        landscapeVolumeView?.stateMachine?.onKeyReleased()
    }

    fun onPhysicalVolumeKeysChanged(isUpDown: Boolean, isDownDown: Boolean) {
        if (isLandscapeAttached || !attached || silenced || !screenInteractive) {
            maskView?.setButtonTargets(0f, 0f)
            return
        }
        val upTarget = if (isUpDown) maskMaxDepthPx else 0f
        val downTarget = if (isDownDown) maskMaxDepthPx else 0f
        maskView?.setButtonTargets(upTarget, downTarget)
    }

    fun onVolumeScrubbed(normalizedVolume: Float, hitBoundary: Boolean) {
        // State machine already updates smoothly inside touch listener
    }

    @Suppress("DEPRECATION")
    fun performWindowHaptic(isBoundary: Boolean): Boolean {
        val target = homeBarView ?: volumeView ?: landscapeVolumeView ?: return false
        val constant = if (isBoundary) {
            HapticFeedbackConstants.CONTEXT_CLICK
        } else {
            HapticFeedbackConstants.CLOCK_TICK
        }
        return target.performHapticFeedback(
            constant,
            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
        )
    }

    private fun applyGlobalVisibility() {
        if (!attached) return
        val shouldShowHome = !silenced && screenInteractive
        if (shouldShowHome) {
            homeBarView?.visibility = View.VISIBLE
            homeBarTouchView?.visibility = View.VISIBLE
            homeBarView?.setBarVisible(true)
            volumeView?.visibility = View.VISIBLE
            landscapeVolumeView?.visibility = View.VISIBLE
            maskView?.visibility = View.VISIBLE
            scrimView?.visibility = if (scrimView?.isDimActive() == true) View.VISIBLE else View.GONE
        } else {
            hideAllImmediately()
        }
    }

    private fun hideAllImmediately() {
        volumeView?.hideImmediately()
        landscapeVolumeView?.hideImmediately()
        maskView?.hideImmediately()
        scrimView?.hideImmediately()
        homeBarView?.hideImmediately()
        homeBarView?.visibility = View.GONE
        homeBarTouchView?.visibility = View.GONE
        volumeView?.visibility = View.GONE
        landscapeVolumeView?.visibility = View.GONE
        maskView?.visibility = View.GONE
        scrimView?.visibility = View.GONE
        updateVolumeTouchability(false)
    }

    private fun updateVolumeTouchability(touchable: Boolean) {
        val desired = touchable && !silenced && screenInteractive
        if (volumeTouchable == desired) return
        volumeTouchable = desired

        val v: View = volumeView ?: landscapeVolumeView ?: return
        val lp = volumeParams ?: return

        if (desired) {
            lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        } else {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        runCatching { windowManager.updateViewLayout(v, lp) }
    }

    private fun createBaseParams(
        width: Int,
        height: Int,
        gravity: Int,
        extraFlags: Int
    ): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
            extraFlags

        return WindowManager.LayoutParams(
            width,
            height,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            this.gravity = gravity
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }
}
