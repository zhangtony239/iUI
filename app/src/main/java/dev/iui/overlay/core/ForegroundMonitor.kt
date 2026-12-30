package dev.iui.overlay.core

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Tracks the active foreground app package and decides when iUI must go
 * completely silent (when iDroid `dev.idroid.panel` is in the foreground).
 */
class ForegroundMonitor(
    private val service: AccessibilityService,
    private val onSilenceChanged: (isSilenced: Boolean, packageName: String) -> Unit,
    private val onForegroundAppChanged: (packageName: String) -> Unit
) {
    companion object {
        const val IDROID_PACKAGE = "dev.idroid.panel"
        const val SELF_PACKAGE = "dev.iui.overlay"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    }

    var currentPackage: String = ""
        private set

    var isSilenced: Boolean = false
        private set

    fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val eventType = event.eventType
        if (eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            return
        }

        val candidate = when (eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                event.packageName?.toString()
                    ?.takeIf { it.isNotBlank() }
                    ?: resolveActiveWindowPackage()
            }
            else -> resolveActiveWindowPackage()
        } ?: return

        // Ignore our own overlay windows and transient SystemUI overlays so
        // interacting with our bar or pulling notifications never causes flicker.
        if (candidate == SELF_PACKAGE || candidate == SYSTEM_UI_PACKAGE) {
            return
        }

        applyPackage(candidate)
    }

    fun refreshFromActiveWindow() {
        val activePkg = resolveActiveWindowPackage() ?: return
        if (activePkg == SELF_PACKAGE || activePkg == SYSTEM_UI_PACKAGE) return
        applyPackage(activePkg)
    }

    private fun applyPackage(pkg: String) {
        val previousPackage = currentPackage
        val previousSilence = isSilenced
        val nextSilence = (pkg == IDROID_PACKAGE)

        currentPackage = pkg
        isSilenced = nextSilence

        if (previousSilence != nextSilence) {
            onSilenceChanged(nextSilence, pkg)
        }

        if (previousPackage != pkg) {
            onForegroundAppChanged(pkg)
        }
    }

    private fun resolveActiveWindowPackage(): String? {
        return try {
            service.rootInActiveWindow?.packageName?.toString()?.takeIf { it.isNotBlank() }
        } catch (_: Throwable) {
            null
        }
    }
}
