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
        fun onPhysicalKeyStateChanged(isUpDown: Boolean, isDownDown: Boolean)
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

    private val vibratorManager: VibratorManager? =
        context.getSystemService(VibratorManager::class.java)

    private val vibrator: Vibrator? =
        vibratorManager?.defaultVibrator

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
    private var isUpKeyPressed: Boolean = false
    private var isDownKeyPressed: Boolean = false
    private var lastScrubbedIndex: Int = -1
    private var lastScrubbedNotch: Int = -1
    private var lastStepHapticAt: Long = 0L
    private var holdStepCounter: Int = 0
    private var nextRepeatDeadlineMs: Long = 0L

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
            // Deadline-based scheduling absorbs AudioManager.setStreamVolume IPC latency
            // so total 0 <-> 100% sweep locks right onto real iOS ~630ms (~88ms per tick).
            val now = android.os.SystemClock.elapsedRealtime()
            nextRepeatDeadlineMs += REPEAT_INTERVAL_MS
            val delay = (nextRepeatDeadlineMs - now).coerceAtLeast(12L)
            if (delay == 12L) {
                nextRepeatDeadlineMs = now + 12L
            }
            handler.postDelayed(this, delay)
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
                val wasAlreadyDown = if (isUp) isUpKeyPressed else isDownKeyPressed
                if (isUp) isUpKeyPressed = true else isDownKeyPressed = true
                if (!wasAlreadyDown) {
                    listener.onPhysicalKeyStateChanged(isUpKeyPressed, isDownKeyPressed)
                }

                cancelPendingHoldLoopOnly()
                activeKeyCode = keyCode
                holdStartedDispatched = false
                holdStepCounter = 0

                performStep(isUp = isUp, isHoldRepeat = false)
                nextRepeatDeadlineMs = android.os.SystemClock.elapsedRealtime() + INITIAL_HOLD_DELAY_MS
                handler.postDelayed(repeatRunnable, INITIAL_HOLD_DELAY_MS)
                return true
            }

            KeyEvent.ACTION_UP -> {
                if (isUp) isUpKeyPressed = false else isDownKeyPressed = false
                listener.onPhysicalKeyStateChanged(isUpKeyPressed, isDownKeyPressed)

                if (activeKeyCode == keyCode || event.isCanceled) {
                    cancelPendingHoldLoopOnly()
                    listener.onVolumeKeyReleased(isUp)
                    // If the opposite volume button is still physically held, keep it active
                    val otherCode = when {
                        isUpKeyPressed -> KeyEvent.KEYCODE_VOLUME_UP
                        isDownKeyPressed -> KeyEvent.KEYCODE_VOLUME_DOWN
                        else -> KeyEvent.KEYCODE_UNKNOWN
                    }
                    if (otherCode != KeyEvent.KEYCODE_UNKNOWN) {
                        activeKeyCode = otherCode
                        holdStartedDispatched = true
                        nextRepeatDeadlineMs = android.os.SystemClock.elapsedRealtime() + REPEAT_INTERVAL_MS
                        handler.postDelayed(repeatRunnable, REPEAT_INTERVAL_MS)
                    }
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
        val hadAny = isUpKeyPressed || isDownKeyPressed
        isUpKeyPressed = false
        isDownKeyPressed = false
        cancelPendingHoldLoopOnly()
        if (hadAny) {
            listener.onPhysicalKeyStateChanged(false, false)
        }
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            listener.onVolumeKeyReleased(code == KeyEvent.KEYCODE_VOLUME_UP)
        }
    }

    fun destroy() {
        isUpKeyPressed = false
        isDownKeyPressed = false
        cancelPendingHoldLoopOnly()
    }

    fun playHomeTick() {
        playTickHaptic(isBoundary = false, useTouchUsage = true)
    }

    private fun cancelPendingHoldLoopOnly() {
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
                lastStepHapticAt = now
                playTickHaptic(isBoundary = hitEnd)
            } else {
                // Continuous sweep: match real iOS 8-tick cadence (~88–90ms, every 2 steps).
                // On arrival at 0% / 100%, stay subtle and go completely silent while held past end.
                holdStepCounter++
                if (hitEnd || (holdStepCounter % 2 == 0 && now - lastStepHapticAt >= HAPTIC_HOLD_MIN_INTERVAL_MS)) {
                    lastStepHapticAt = now
                    playTickHaptic(isBoundary = hitEnd)
                }
            }
        }
        // When already at 0% or 100% (next == current): complete silence, matching real iOS.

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

    private fun playTickHaptic(
        isBoundary: Boolean,
        useTouchUsage: Boolean = false
    ) {
        val vib = vibrator
        val attrs = if (useTouchUsage) touchVibrationAttrs else hardwareVibrationAttrs

        if (vib != null && vib.hasVibrator()) {
            // Tier 0: Xiaomi/HyperOS RichTap DynamicEffect transient peak (active-braked FIFO ROM —
            // exact same crisp tactile unit used by `dev.idroid.panel`, NOT flat direct_play!)
            val richTapOk = when {
                isBoundary -> RichTapHapticPlayer.playTransient(vibratorManager, vib, attrs, intensity = 95, frequency = 68)
                useTouchUsage -> RichTapHapticPlayer.playTransient(vibratorManager, vib, attrs, intensity = 78, frequency = 74)
                else -> RichTapHapticPlayer.playTransient(vibratorManager, vib, attrs, intensity = 64, frequency = 78)
            }
            if (richTapOk) return

            // Tier 1: Hardware primitives (used on Pixel / devices exposing primitive compositions)
            val primitiveId = if (isBoundary) {
                VibrationEffect.Composition.PRIMITIVE_CLICK
            } else {
                VibrationEffect.Composition.PRIMITIVE_TICK
            }
            val hasPrimitive = if (isBoundary) supportsPrimitiveClick else supportsPrimitiveTick
            if (hasPrimitive) {
                val scale = if (isBoundary) 0.85f else 0.58f
                val ok = runCatching {
                    val effect = VibrationEffect.startComposition()
                        .addPrimitive(primitiveId, scale)
                        .compose()
                    vib.vibrate(effect, attrs)
                }.isSuccess
                if (ok) return
            }

            // Tier 2: Amplitude-controlled resonant micro-impulse calibrated directly via
            // 400Hz bmi26x accelerometer against live `dev.idroid.panel` DynamicEffect ticks:
            // - Sweep ticks (mid-hold): < 0.065 m/s² hp180 whisper  -> oneshot(2ms, 32) (~0.09 m/s²)
            // - Arrival at 0% / 100%:   0.135–0.142 m/s² (20ms)    -> oneshot(5ms, 75) (~0.125 m/s²)
            // - Past 0% / 100%:         complete silence (never called)
            if (vib.hasAmplitudeControl()) {
                val ok = runCatching {
                    val effect = when {
                        isBoundary -> {
                            VibrationEffect.createOneShot(5L, 75)
                        }
                        useTouchUsage -> {
                            VibrationEffect.createOneShot(4L, 65)
                        }
                        else -> {
                            VibrationEffect.createOneShot(2L, 32)
                        }
                    }
                    vib.vibrate(effect, attrs)
                }.isSuccess
                if (ok) return
            }

            // Tier 3: Predefined system effect fallback (for non-amplitude motors)
            val predefinedOk = runCatching {
                val effect = if (isBoundary) {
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
