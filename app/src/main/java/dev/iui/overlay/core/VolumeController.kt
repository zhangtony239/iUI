package dev.iui.overlay.core

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import kotlin.math.roundToInt

/**
 * Handles hardware volume key hijacking, active AudioManager stream selection,
 * continuous hold repeat cadence, direct touch scrubbing, and crisp linear-motor ticks.
 */
class VolumeController(
    private val context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onVolumeStep(isUp: Boolean, normalizedVolume: Float, isHoldRepeat: Boolean, hitBoundary: Boolean)
        fun onVolumeHoldStarted(isUp: Boolean)
        fun onVolumeKeyReleased(isUp: Boolean)
        fun onVolumeScrubbed(normalizedVolume: Float, hitBoundary: Boolean)
    }

    companion object {
        private const val INITIAL_HOLD_DELAY_MS = 260L
        private const val REPEAT_INTERVAL_MS = 110L
        private const val IOS_VOLUME_STEPS = 16
    }

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val vibrator: Vibrator? =
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator

    private val hardwareVibrationAttrs: VibrationAttributes =
        VibrationAttributes.Builder()
            .setUsage(VibrationAttributes.USAGE_HARDWARE_FEEDBACK)
            .build()

    private val touchVibrationAttrs: VibrationAttributes =
        VibrationAttributes.Builder()
            .setUsage(VibrationAttributes.USAGE_TOUCH)
            .build()

    private val supportsPrimitiveTick: Boolean by lazy {
        vibrator?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_TICK) == true
    }

    private val supportsPrimitiveClick: Boolean by lazy {
        vibrator?.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_CLICK) == true
    }

    var windowHapticFallback: ((isBoundary: Boolean) -> Boolean)? = null

    private val handler = Handler(Looper.getMainLooper())

    private var activeKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN
    private var holdStartedDispatched: Boolean = false
    private var lastScrubbedIndex: Int = -1
    private var lastScrubbedNotch: Int = -1
    private var lastBoundaryHapticAt: Long = 0L

    private val repeatRunnable = object : Runnable {
        override fun run() {
            val code = activeKeyCode
            if (code != KeyEvent.KEYCODE_VOLUME_UP && code != KeyEvent.KEYCODE_VOLUME_DOWN) {
                return
            }
            val isUp = (code == KeyEvent.KEYCODE_VOLUME_UP)
            if (!holdStartedDispatched) {
                holdStartedDispatched = true
                listener.onVolumeHoldStarted(isUp)
            }
            performStep(isUp = isUp, isHoldRepeat = true)
            handler.postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }

    fun getNormalizedVolume(): Float {
        val stream = resolveActiveStream()
        val minVol = audioManager.getStreamMinVolume(stream)
        val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(minVol + 1)
        val current = audioManager.getStreamVolume(stream).coerceIn(minVol, maxVol)
        return (current - minVol).toFloat() / (maxVol - minVol).toFloat()
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        if (keyCode != KeyEvent.KEYCODE_VOLUME_UP && keyCode != KeyEvent.KEYCODE_VOLUME_DOWN) {
            return false
        }

        val isUp = (keyCode == KeyEvent.KEYCODE_VOLUME_UP)

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount > 0) {
                    // Self-managed repeat loop drives uniform tick cadence
                    return true
                }
                cancelPendingHold()
                activeKeyCode = keyCode
                holdStartedDispatched = false

                performStep(isUp = isUp, isHoldRepeat = false)
                handler.postDelayed(repeatRunnable, INITIAL_HOLD_DELAY_MS)
                return true
            }

            KeyEvent.ACTION_UP -> {
                if (activeKeyCode == keyCode || event.isCanceled) {
                    cancelPendingHold()
                    listener.onVolumeKeyReleased(isUp)
                }
                return true
            }
        }
        return true
    }

    fun setNormalizedVolumeFromDrag(rawRatio: Float) {
        val clamped = rawRatio.coerceIn(0f, 1f)
        val stream = resolveActiveStream()
        val minVol = audioManager.getStreamMinVolume(stream)
        val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(minVol + 1)
        val targetIndex = (minVol + clamped * (maxVol - minVol)).roundToInt().coerceIn(minVol, maxVol)

        if (targetIndex != lastScrubbedIndex) {
            lastScrubbedIndex = targetIndex
            runCatching {
                audioManager.setStreamVolume(stream, targetIndex, 0)
            }
            val notch = (clamped * IOS_VOLUME_STEPS).roundToInt()
            if (notch != lastScrubbedNotch || targetIndex == minVol || targetIndex == maxVol) {
                lastScrubbedNotch = notch
                playTickHaptic(isBoundary = targetIndex == minVol || targetIndex == maxVol)
            }
        }

        val hitBoundary = rawRatio <= 0f || rawRatio >= 1f
        listener.onVolumeScrubbed(clamped, hitBoundary)
    }

    fun resetDragTracking() {
        lastScrubbedIndex = -1
        lastScrubbedNotch = -1
    }

    fun cancelAndRelease() {
        val code = activeKeyCode
        cancelPendingHold()
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            listener.onVolumeKeyReleased(code == KeyEvent.KEYCODE_VOLUME_UP)
        }
    }

    fun destroy() {
        cancelPendingHold()
    }

    fun playHomeTick() {
        playTickHaptic(isBoundary = false, useTouchUsage = true)
    }

    private fun cancelPendingHold() {
        handler.removeCallbacks(repeatRunnable)
        activeKeyCode = KeyEvent.KEYCODE_UNKNOWN
        holdStartedDispatched = false
    }

    private fun performStep(isUp: Boolean, isHoldRepeat: Boolean) {
        val stream = resolveActiveStream()
        val minVol = audioManager.getStreamMinVolume(stream)
        val maxVol = audioManager.getStreamMaxVolume(stream).coerceAtLeast(minVol + 1)
        val range = maxVol - minVol
        val current = audioManager.getStreamVolume(stream).coerceIn(minVol, maxVol)

        val next = computeNextVolume(current, minVol, maxVol, isUp)
        val hitBoundary = (isUp && current >= maxVol) || (!isUp && current <= minVol)

        if (next != current) {
            runCatching {
                audioManager.setStreamVolume(stream, next, 0)
            }
            playTickHaptic(isBoundary = next == minVol || next == maxVol)
        } else if (hitBoundary) {
            playBoundaryTickIfAllowed()
        }

        val normalized = (next - minVol).toFloat() / range.toFloat()
        listener.onVolumeStep(
            isUp = isUp,
            normalizedVolume = normalized,
            isHoldRepeat = isHoldRepeat,
            hitBoundary = hitBoundary
        )
    }

    /**
     * Normalizes coarse vs fine ROM volume scales (e.g., Xiaomi/HyperOS uses 150 steps
     * for STREAM_MUSIC instead of 15) into crisp 16-notch iOS-style steps.
     */
    private fun computeNextVolume(current: Int, minVol: Int, maxVol: Int, isUp: Boolean): Int {
        val range = maxVol - minVol
        if (range <= IOS_VOLUME_STEPS) {
            return (current + if (isUp) 1 else -1).coerceIn(minVol, maxVol)
        }

        val stepFloat = range.toFloat() / IOS_VOLUME_STEPS.toFloat()
        val rel = current - minVol

        return if (isUp) {
            if (current >= maxVol) return maxVol
            // Advance to the next strictly higher notch so every tap visibly moves
            val currentNotch = (rel / stepFloat).toInt()
            var candidate = minVol + kotlin.math.round((currentNotch + 1) * stepFloat).toInt()
            if (candidate <= current) {
                candidate = minVol + kotlin.math.round((currentNotch + 2) * stepFloat).toInt()
            }
            candidate.coerceIn(minVol, maxVol)
        } else {
            if (current <= minVol) return minVol
            val currentNotch = kotlin.math.ceil(rel / stepFloat).toInt()
            var candidate = minVol + kotlin.math.round((currentNotch - 1) * stepFloat).toInt()
            if (candidate >= current) {
                candidate = minVol + kotlin.math.round((currentNotch - 2) * stepFloat).toInt()
            }
            candidate.coerceIn(minVol, maxVol)
        }
    }

    private fun resolveActiveStream(): Int {
        return when (audioManager.mode) {
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION -> AudioManager.STREAM_VOICE_CALL
            else -> AudioManager.STREAM_MUSIC
        }
    }

    private fun playBoundaryTickIfAllowed() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastBoundaryHapticAt >= 180L) {
            lastBoundaryHapticAt = now
            playTickHaptic(isBoundary = true)
        }
    }

    private fun playTickHaptic(isBoundary: Boolean, useTouchUsage: Boolean = false) {
        val vib = vibrator
        val attrs = if (useTouchUsage) touchVibrationAttrs else hardwareVibrationAttrs

        if (vib != null && vib.hasVibrator()) {
            // Tier 1: RichTap / X-axis linear motor primitive composition (crispest on Xiaomi 13 / HyperOS)
            val primitiveId = if (isBoundary) {
                VibrationEffect.Composition.PRIMITIVE_CLICK
            } else {
                VibrationEffect.Composition.PRIMITIVE_TICK
            }
            val hasPrimitive = if (isBoundary) supportsPrimitiveClick else supportsPrimitiveTick
            if (hasPrimitive) {
                val ok = runCatching {
                    val effect = VibrationEffect.startComposition()
                        .addPrimitive(primitiveId, if (isBoundary) 1.0f else 0.72f)
                        .compose()
                    vib.vibrate(effect, attrs)
                }.isSuccess
                if (ok) return
            }

            // Tier 2: Predefined system effect with explicit VibrationAttributes (required on HyperOS!)
            val predefinedOk = runCatching {
                val effect = if (isBoundary) {
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_HEAVY_CLICK)
                } else {
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
                }
                vib.vibrate(effect, attrs)
            }.isSuccess
            if (predefinedOk) return

            // Tier 3: Short crisp one-shot waveform fallback
            val oneShotOk = runCatching {
                val ms = if (isBoundary) 16L else 9L
                val amp = if (isBoundary) 235 else 170
                vib.vibrate(VibrationEffect.createOneShot(ms, amp), attrs)
            }.isSuccess
            if (oneShotOk) return
        }

        // Last resort: route via attached overlay WindowManager haptic feedback
        windowHapticFallback?.invoke(isBoundary)
    }
}
