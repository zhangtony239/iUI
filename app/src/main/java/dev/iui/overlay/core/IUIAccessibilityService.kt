package dev.iui.overlay.core

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.PowerManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import dev.iui.overlay.ui.OverlayManager
import java.lang.ref.WeakReference

/**
 * Core service powering iUI:
 * - Intercepts volume keys when screen is on and foreground is NOT `dev.idroid.panel`.
 * - Tracks foreground package to enforce complete iDroid silence.
 * - Drives low-frequency luminance sampling for the bottom home indicator bar.
 * - Owns the OverlayManager lifecycle and handles global HOME action.
 */
class IUIAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        private var instanceRef: WeakReference<IUIAccessibilityService>? = null

        @Volatile
        var isRunning: Boolean = false
            private set

        @Volatile
        var currentForegroundPackage: String = ""
            private set

        @Volatile
        var isSilenced: Boolean = false
            private set

        @Volatile
        var isLightBackground: Boolean = false
            private set

        @Volatile
        var lastLuminance: Float = 0.0f
            private set

        fun current(): IUIAccessibilityService? = instanceRef?.get()
    }

    private lateinit var powerManager: PowerManager
    private lateinit var foregroundMonitor: ForegroundMonitor
    private lateinit var luminanceSampler: HomeBarLuminanceSampler
    private lateinit var volumeController: VolumeController
    private lateinit var overlayManager: OverlayManager

    private var screenReceiverRegistered = false
    private var isScreenInteractive = true

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenInteractive = false
                    volumeController.cancelAndRelease()
                    luminanceSampler.cancelPending()
                    overlayManager.onScreenInteractiveChanged(false)
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    isScreenInteractive = powerManager.isInteractive
                    overlayManager.onScreenInteractiveChanged(isScreenInteractive)
                    if (isScreenInteractive && !foregroundMonitor.isSilenced) {
                        foregroundMonitor.refreshFromActiveWindow()
                        luminanceSampler.scheduleSample(immediate = false)
                    }
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instanceRef = WeakReference(this)
        isRunning = true

        powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        isScreenInteractive = powerManager.isInteractive

        overlayManager = OverlayManager(
            service = this,
            onTriggerHome = {
                volumeController.playHomeTick()
                performGlobalAction(GLOBAL_ACTION_HOME)
            },
            onVolumeDragRatio = { ratio ->
                volumeController.setNormalizedVolumeFromDrag(ratio)
            },
            onVolumeDragStart = {
                volumeController.startDrag()
            },
            onVolumeDragEnd = {
                volumeController.resetDragTracking()
            },
            onVolumeLongPressHaptic = {
                volumeController.playHomeTick()
            }
        )

        luminanceSampler = HomeBarLuminanceSampler(this) { lightBg, lum ->
            isLightBackground = lightBg
            lastLuminance = lum
            overlayManager.setHomeBarLightBackground(lightBg)
        }
        luminanceSampler.setCanCapturePredicate {
            isRunning && isScreenInteractive && !foregroundMonitor.isSilenced
        }

        volumeController = VolumeController(
            context = this,
            listener = object : VolumeController.Listener {
                override fun onVolumeStep(
                    isUp: Boolean,
                    normalizedVolume: Float,
                    isHoldRepeat: Boolean,
                    hitBoundary: Boolean
                ) {
                    overlayManager.onVolumeStep(
                        isUp = isUp,
                        normalizedVolume = normalizedVolume,
                        isHoldRepeat = isHoldRepeat,
                        hitBoundary = hitBoundary
                    )
                }

                override fun onVolumeHoldStarted(isUp: Boolean) {
                    overlayManager.onVolumeHoldStarted(isUp)
                }

                override fun onVolumeKeyReleased(isUp: Boolean) {
                    overlayManager.onVolumeKeyReleased(isUp)
                }

                override fun onPhysicalKeyStateChanged(isUpDown: Boolean, isDownDown: Boolean) {
                    overlayManager.onPhysicalVolumeKeysChanged(isUpDown, isDownDown)
                }

                override fun onVolumeScrubbed(normalizedVolume: Float, hitBoundary: Boolean) {
                    overlayManager.onVolumeScrubbed(normalizedVolume, hitBoundary)
                }
            }
        )
        volumeController.windowHapticFallback = { isBoundary ->
            overlayManager.performWindowHaptic(isBoundary)
        }

        foregroundMonitor = ForegroundMonitor(
            service = this,
            onSilenceChanged = { silenced, pkg ->
                isSilenced = silenced
                currentForegroundPackage = pkg
                if (silenced) {
                    volumeController.cancelAndRelease()
                    luminanceSampler.cancelPending()
                }
                overlayManager.setSilenced(silenced)
                if (!silenced && isScreenInteractive) {
                    luminanceSampler.scheduleSample(immediate = true)
                }
            },
            onForegroundAppChanged = { pkg ->
                currentForegroundPackage = pkg
                if (!foregroundMonitor.isSilenced && isScreenInteractive) {
                    luminanceSampler.scheduleSample(immediate = false)
                }
            }
        )

        registerScreenReceiver()

        // Initialize fallback appearance and mount overlays
        isLightBackground = luminanceSampler.currentIsLightBackground()
        lastLuminance = luminanceSampler.currentLuminance()
        overlayManager.attach()
        overlayManager.setHomeBarLightBackground(isLightBackground)
        overlayManager.onScreenInteractiveChanged(isScreenInteractive)

        foregroundMonitor.refreshFromActiveWindow()
        if (isScreenInteractive && !foregroundMonitor.isSilenced) {
            luminanceSampler.scheduleSample(immediate = true)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!::foregroundMonitor.isInitialized) return
        foregroundMonitor.onAccessibilityEvent(event)
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event == null || !::volumeController.isInitialized) return false
        if (!isScreenInteractive || foregroundMonitor.isSilenced) {
            return false
        }
        return volumeController.handleKeyEvent(event)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!::overlayManager.isInitialized) return
        overlayManager.onConfigurationChanged()
        if (isScreenInteractive && !foregroundMonitor.isSilenced) {
            luminanceSampler.scheduleSample(afterRotation = true)
        } else {
            luminanceSampler.applySystemFallback()
        }
    }

    override fun onInterrupt() {
        if (::volumeController.isInitialized) {
            volumeController.cancelAndRelease()
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanup()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    private fun registerScreenReceiver() {
        if (screenReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true
    }

    private fun cleanup() {
        isRunning = false
        isSilenced = false
        instanceRef = null

        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        if (::volumeController.isInitialized) {
            volumeController.destroy()
        }
        if (::luminanceSampler.isInitialized) {
            luminanceSampler.destroy()
        }
        if (::overlayManager.isInitialized) {
            overlayManager.detach()
        }
    }
}
