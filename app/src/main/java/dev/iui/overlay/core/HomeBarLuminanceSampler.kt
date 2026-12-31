package dev.iui.overlay.core

import android.accessibilityservice.AccessibilityService
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Display
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Low-frequency luminance detector for the bottom home indicator bar.
 *
 * Uses `AccessibilityService.takeScreenshot()` strictly when the foreground
 * app/window changes (with settle delay and cooldown), samples only a tiny
 * horizontal strip right behind the home bar, and falls back to system `uiMode`
 * on rate limits, secure/DRM windows, or errors.
 */
class HomeBarLuminanceSampler(
    private val service: AccessibilityService,
    private val onResult: (isLightBackground: Boolean, luminance: Float) -> Unit
) {
    companion object {
        private const val SETTLE_DELAY_MS = 220L
        private const val MIN_COOLDOWN_MS = 1200L
        private const val SWITCH_TO_DARK_BAR_LUM = 0.60f
        private const val SWITCH_TO_LIGHT_BAR_LUM = 0.46f
        private const val SAMPLE_STEP_PX = 6
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executor { task -> mainHandler.post(task) }
    private val inFlight = AtomicBoolean(false)

    private var lastAttemptMs: Long = 0L
    private var lastIsLightBackground: Boolean = !isSystemNightMode()
    private var lastLuminance: Float = if (lastIsLightBackground) 0.90f else 0.10f
    private var canCapturePredicate: () -> Boolean = { true }

    private val sampleRunnable = Runnable {
        if (!canCapturePredicate()) return@Runnable
        captureAndSample()
    }

    fun setCanCapturePredicate(predicate: () -> Boolean) {
        canCapturePredicate = predicate
    }

    fun currentIsLightBackground(): Boolean = lastIsLightBackground

    fun currentLuminance(): Float = lastLuminance

    fun applySystemFallback() {
        val lightBg = !isSystemNightMode()
        lastIsLightBackground = lightBg
        lastLuminance = if (lightBg) 0.90f else 0.10f
        onResult(lightBg, lastLuminance)
    }

    fun scheduleSample(immediate: Boolean = false) {
        if (!canCapturePredicate()) return
        mainHandler.removeCallbacks(sampleRunnable)

        val now = android.os.SystemClock.elapsedRealtime()
        val elapsedSinceLast = now - lastAttemptMs
        val cooldownWait = (MIN_COOLDOWN_MS - elapsedSinceLast).coerceAtLeast(0L)
        val baseDelay = if (immediate) 80L else SETTLE_DELAY_MS
        val delay = max(baseDelay, cooldownWait)

        mainHandler.postDelayed(sampleRunnable, delay)
    }

    fun cancelPending() {
        mainHandler.removeCallbacks(sampleRunnable)
    }

    fun destroy() {
        cancelPending()
    }

    private fun captureAndSample() {
        if (!inFlight.compareAndSet(false, true)) return
        lastAttemptMs = android.os.SystemClock.elapsedRealtime()

        try {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        try {
                            val luminance = extractBottomBarLuminance(screenshot)
                            if (luminance != null) {
                                val nextLightBg = when {
                                    lastIsLightBackground && luminance < SWITCH_TO_LIGHT_BAR_LUM -> false
                                    !lastIsLightBackground && luminance > SWITCH_TO_DARK_BAR_LUM -> true
                                    else -> lastIsLightBackground
                                }
                                lastLuminance = luminance
                                lastIsLightBackground = nextLightBg
                                onResult(nextLightBg, luminance)
                            } else {
                                applySystemFallback()
                            }
                        } finally {
                            inFlight.set(false)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        inFlight.set(false)
                        // Secure windows (DRM/banking), rate-limit, etc.: gracefully fall back to uiMode
                        applySystemFallback()
                    }
                }
            )
        } catch (_: Throwable) {
            inFlight.set(false)
            applySystemFallback()
        }
    }

    private fun extractBottomBarLuminance(
        screenshot: AccessibilityService.ScreenshotResult
    ): Float? {
        val hwBuffer = screenshot.hardwareBuffer
        var wrapped: Bitmap? = null
        var software: Bitmap? = null
        return try {
            wrapped = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace) ?: return null
            val width = wrapped.width
            val height = wrapped.height
            if (width <= 0 || height <= 0) return null

            // Copy to software bitmap so we can read only the small strip behind the home bar
            software = wrapped.copy(Bitmap.Config.ARGB_8888, false) ?: return null

            val barRatio = if (width > height) 0.2572f else (134f / 390f)
            val barHalfWidth = (width * barRatio * 0.5f).toInt().coerceAtLeast(24)
            val centerX = width / 2
            val xStart = max(0, centerX - barHalfWidth)
            val xEnd = min(width - 1, centerX + barHalfWidth)

            // Sample just above and across the typical iPhone 14 home bar resting band
            val yStart = (height - (height * 0.032f).toInt()).coerceIn(0, height - 1)
            val yEnd = (height - (height * 0.010f).toInt()).coerceIn(yStart, height - 1)

            var sumLum = 0.0
            var count = 0

            var y = yStart
            while (y <= yEnd) {
                var x = xStart
                while (x <= xEnd) {
                    val pixel = software.getPixel(x, y)
                    val r = Color.red(pixel) / 255.0
                    val g = Color.green(pixel) / 255.0
                    val b = Color.blue(pixel) / 255.0
                    sumLum += 0.2126 * r + 0.7152 * g + 0.0722 * b
                    count++
                    x += SAMPLE_STEP_PX
                }
                y += SAMPLE_STEP_PX
            }

            if (count == 0) null else (sumLum / count).toFloat().coerceIn(0f, 1f)
        } catch (_: Throwable) {
            null
        } finally {
            software?.recycle()
            wrapped?.recycle()
            try {
                hwBuffer.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun isSystemNightMode(): Boolean {
        val uiMode = service.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return uiMode == Configuration.UI_MODE_NIGHT_YES
    }
}
