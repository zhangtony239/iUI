package dev.iui.overlay.ui

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * Owns the three ultra-lightweight `TYPE_ACCESSIBILITY_OVERLAY` windows:
 * 1. Bottom interactive Home Indicator bar (iPhone 14 proportions).
 * 2. Left-edge non-touchable recessed black mask (emerges on hold).
 * 3. Left-edge Liquid Glass volume capsule (dynamic touchability).
 */
class OverlayManager(
    private val service: AccessibilityService,
    private val onTriggerHome: () -> Unit,
    private val onVolumeDragRatio: (rawRatio: Float) -> Unit,
    private val onVolumeDragStart: () -> Unit,
    private val onVolumeDragEnd: () -> Unit
) {
    private val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var attached = false
    private var silenced = false
    private var screenInteractive = true
    private var volumeTouchable = false
    private var lastLightBg = false

    private var homeBarView: HomeBarOverlayView? = null
    private var homeBarParams: WindowManager.LayoutParams? = null

    private var maskView: RecessedMaskOverlayView? = null
    private var maskParams: WindowManager.LayoutParams? = null

    private var volumeView: VolumeHudOverlayView? = null
    private var volumeParams: WindowManager.LayoutParams? = null

    private fun density(): Float = service.resources.displayMetrics.density
    private fun dp(v: Float): Int = (v * density()).toInt()

    fun attach() {
        if (attached) return
        val bounds = windowManager.maximumWindowMetrics.bounds
        val screenW = bounds.width()
        val screenH = bounds.height()

        // 1. Bottom Home Indicator bar (iPhone 14 ratio: 134 / 390 of screen width)
        val pillW = (screenW * (134f / 390f)).coerceIn(dp(104f).toFloat(), dp(156f).toFloat())
        val pillH = dp(5f).toFloat().coerceAtLeast(10f)
        val restBottom = dp(9f).toFloat()

        val homeWinW = (pillW + dp(40f)).toInt().coerceAtMost(screenW)
        val homeWinH = dp(56f)

        val homeLp = createBaseParams(
            width = homeWinW,
            height = homeWinH,
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            extraFlags = 0
        )

        val home = HomeBarOverlayView(
            context = service,
            pillWidthPx = pillW,
            pillHeightPx = pillH,
            restingBottomMarginPx = restBottom,
            onTriggerHome = onTriggerHome
        )

        // Volume region Y offset aligned with classic iPhone 14 upper-left volume buttons
        val volumeWinH = dp(216f)
        val volumeCenterY = (screenH * 0.275f).toInt()
        val volumeTopY = (volumeCenterY - volumeWinH / 2).coerceAtLeast(dp(64f))

        // 2. Recessed left-edge black mask (non-touchable)
        val maskLp = createBaseParams(
            width = dp(28f),
            height = volumeWinH,
            gravity = Gravity.TOP or Gravity.START,
            extraFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        ).apply {
            x = 0
            y = volumeTopY
        }
        val mask = RecessedMaskOverlayView(service)

        // 3. Volume HUD capsule (starts NOT_TOUCHABLE so zero left-edge interference when hidden)
        val volLp = createBaseParams(
            width = dp(64f),
            height = volumeWinH,
            gravity = Gravity.TOP or Gravity.START,
            extraFlags = WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        ).apply {
            x = 0
            y = volumeTopY
        }
        val vol = VolumeHudOverlayView(
            context = service,
            onMaskTargetChanged = { depthPx, intensity ->
                if (!silenced && screenInteractive) {
                    mask.setTarget(depthPx, intensity)
                }
            },
            onTouchabilityChanged = { touchable ->
                updateVolumeTouchability(touchable)
            },
            onDragStart = onVolumeDragStart,
            onDragRatio = onVolumeDragRatio,
            onDragEnd = onVolumeDragEnd
        )

        runCatching {
            windowManager.addView(mask, maskLp)
            windowManager.addView(vol, volLp)
            windowManager.addView(home, homeLp)
            maskView = mask
            maskParams = maskLp
            volumeView = vol
            volumeParams = volLp
            homeBarView = home
            homeBarParams = homeLp
            attached = true
        }.onFailure {
            runCatching { windowManager.removeView(home) }
            runCatching { windowManager.removeView(vol) }
            runCatching { windowManager.removeView(mask) }
        }
    }

    fun detach() {
        if (!attached) return
        attached = false
        volumeView?.destroy()
        maskView?.destroy()
        homeBarView?.destroy()

        homeBarView?.let { runCatching { windowManager.removeView(it) } }
        volumeView?.let { runCatching { windowManager.removeView(it) } }
        maskView?.let { runCatching { windowManager.removeView(it) } }

        homeBarView = null
        volumeView = null
        maskView = null
        homeBarParams = null
        volumeParams = null
        maskParams = null
        volumeTouchable = false
    }

    fun onConfigurationChanged() {
        if (!attached) return
        detach()
        attach()
        homeBarView?.snapLightBackground(lastLightBg)
        if (silenced || !screenInteractive) {
            hideAllImmediately()
        } else {
            homeBarView?.visibility = View.VISIBLE
            volumeView?.visibility = View.VISIBLE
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
        homeBarView?.setLightBackground(isLightBg)
    }

    fun onVolumeStep(
        isUp: Boolean,
        normalizedVolume: Float,
        isHoldRepeat: Boolean,
        hitBoundary: Boolean
    ) {
        if (!attached || silenced || !screenInteractive) return
        volumeView?.stateMachine?.onVolumeStep(isUp, normalizedVolume, isHoldRepeat, hitBoundary)
    }

    fun onVolumeHoldStarted(isUp: Boolean) {
        if (!attached || silenced || !screenInteractive) return
        volumeView?.stateMachine?.onHoldStarted(isUp)
    }

    fun onVolumeKeyReleased(isUp: Boolean) {
        volumeView?.stateMachine?.onKeyReleased(isUp)
    }

    fun onVolumeScrubbed(normalizedVolume: Float, hitBoundary: Boolean) {
        // State machine already updates smoothly inside touch listener
    }

    private fun applyGlobalVisibility() {
        if (!attached) return
        val shouldShowHome = !silenced && screenInteractive
        if (shouldShowHome) {
            homeBarView?.visibility = View.VISIBLE
            homeBarView?.setBarVisible(true)
            volumeView?.visibility = View.VISIBLE
            maskView?.visibility = View.VISIBLE
        } else {
            hideAllImmediately()
        }
    }

    private fun hideAllImmediately() {
        volumeView?.hideImmediately()
        maskView?.hideImmediately()
        homeBarView?.hideImmediately()
        homeBarView?.visibility = View.GONE
        volumeView?.visibility = View.GONE
        maskView?.visibility = View.GONE
        updateVolumeTouchability(false)
    }

    private fun updateVolumeTouchability(touchable: Boolean) {
        val desired = touchable && !silenced && screenInteractive
        if (volumeTouchable == desired) return
        volumeTouchable = desired

        val v = volumeView ?: return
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
