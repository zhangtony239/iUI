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
        // Measured across 7 full 0->100 / 100->0 sweeps in dev.idroid.panel:
        // Total sweep duration = 619–637ms (mean ~629ms) for 16 steps => ~42ms/step.
        // Haptic ticks fire every 2 steps (~89.7ms apart => 8 ticks per full sweep).
        private const val INITIAL_HOLD_DELAY_MS = 135L
        private const val REPEAT_INTERVAL_MS = 42L
        private const val HAPTIC_HOLD_MIN_INTERVAL_MS = 84L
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
    private var lastStepHapticAt: Long = 0L
    private var holdStepCounter: Int = 0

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
                holdStepCounter = 0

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
        holdStepCounter = 0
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
            val now = android.os.SystemClock.elapsedRealtime()
            val hitEnd = (next == minVol || next == maxVol)
            if (!isHoldRepeat) {
                // Single tap (including 99->100 / 1->0 "咕咚" tap): always play crisp feedback
                lastStepHapticAt = now
                playTickHaptic(isBoundary = hitEnd, isBoundaryRepeat = false)
            } else {
                // Continuous sweep: match real iOS 8-tick cadence (~88–90ms, every 2 steps)
                holdStepCounter++
                if (hitEnd || (holdStepCounter % 2 == 0 && now - lastStepHapticAt >= HAPTIC_HOLD_MIN_INTERVAL_MS)) {
                    lastStepHapticAt = now
                    playTickHaptic(isBoundary = hitEnd, isBoundaryRepeat = false)
                }
            }
        } else if (hitBoundary) {
            playBoundaryTickIfAllowed(isHoldRepeat = isHoldRepeat)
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

    private fun playBoundaryTickIfAllowed(isHoldRepeat: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        val cooldown = if (isHoldRepeat) 170L else 110L
        if (now - lastBoundaryHapticAt >= cooldown) {
            lastBoundaryHapticAt = now
            playTickHaptic(isBoundary = true, isBoundaryRepeat = isHoldRepeat)
        }
    }

    private fun playTickHaptic(
        isBoundary: Boolean,
        isBoundaryRepeat: Boolean = false,
        useTouchUsage: Boolean = false
    ) {
        val vib = vibrator
        val attrs = if (useTouchUsage) touchVibrationAttrs else hardwareVibrationAttrs

        if (vib != null && vib.hasVibrator()) {
            // Tier 1: Hardware primitives (used on Pixel / devices exposing primitive compositions)
            val primitiveId = if (isBoundary && !isBoundaryRepeat) {
                VibrationEffect.Composition.PRIMITIVE_CLICK
            } else {
                VibrationEffect.Composition.PRIMITIVE_TICK
            }
            val hasPrimitive = if (isBoundary && !isBoundaryRepeat) supportsPrimitiveClick else supportsPrimitiveTick
            if (hasPrimitive) {
                val scale = when {
                    isBoundaryRepeat -> 0.42f
                    isBoundary -> 0.90f
                    else -> 0.62f
                }
                val ok = runCatching {
                    val effect = VibrationEffect.startComposition()
                        .addPrimitive(primitiveId, scale)
                        .compose()
                    vib.vibrate(effect, attrs)
                }.isSuccess
                if (ok) return
            }

            // Tier 2: Amplitude-controlled resonant micro-impulse (~175 Hz X-axis linear motor:
            // 1 cycle = 5.71ms). Bypasses HyperOS's heavy 57–61ms Prebaked=TICK fallback!
            if (vib.hasAmplitudeControl()) {
                val ok = runCatching {
                    val effect = when {
                        isBoundaryRepeat -> {
                            // Subtle taut micro-tick while pushing against mute/max polymer stop
                            VibrationEffect.createOneShot(5L, 86)
                        }
                        isBoundary -> {
                            // ~2 damped cycles for crisp wall impact stop without machine-gun rattle
                            VibrationEffect.createWaveform(
                                longArrayOf(6L, 6L),
                                intArrayOf(188, 56),
                                -1
                            )
                        }
                        useTouchUsage -> {
                            VibrationEffect.createOneShot(7L, 140)
                        }
                        else -> {
                            // ~1.05 resonant cycle crisp Taptic-like tick (6ms pulse, 84ms silence)
                            VibrationEffect.createOneShot(6L, 118)
                        }
                    }
                    vib.vibrate(effect, attrs)
                }.isSuccess
                if (ok) return
            }

            // Tier 3: Predefined system effect fallback (for non-amplitude motors)
            val predefinedOk = runCatching {
                val effect = if (isBoundary && !isBoundaryRepeat) {
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
                } else {
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
                }
                vib.vibrate(effect, attrs)
            }.isSuccess
            if (predefinedOk) return
        }

        // Last resort: route via attached overlay WindowManager haptic feedback
        windowHapticFallback?.invoke(isBoundary)
    }
}
