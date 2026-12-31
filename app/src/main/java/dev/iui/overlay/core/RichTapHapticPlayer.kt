package dev.iui.overlay.core

import android.os.CombinedVibration
import android.os.VibrationAttributes
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import java.lang.reflect.Constructor
import java.lang.reflect.Method

/**
 * Optional Xiaomi/HyperOS RichTap (`android.os.DynamicEffect` + `HapticPlayer`)
 * bridge for razor-sharp hardware FIFO **transient** linear-motor peaks with
 * active reverse-phase braking (the exact `reason: DynamicEffect` path used by
 * `dev.idroid.panel` on `fuxi`).
 *
 * Completely zero-crash & zero-dependency: uses safe reflection and silently
 * falls back to standard Android `VibrationEffect` on non-RichTap devices.
 */
object RichTapHapticPlayer {

    private const val TAG = "iUI_HAPTIC"

    private var initialized = false
    private var available = false
    private var dynamicEffectClass: Class<*>? = null
    private var createMethod: Method? = null
    private var hapticPlayerClass: Class<*>? = null
    private var playerCtor: Constructor<*>? = null
    private var startMethod: Method? = null
    private var startWithLoopMethod: Method? = null
    private var vibrateDynamicMethod: Method? = null

    fun isAvailable(): Boolean {
        ensureInit()
        return available
    }

    /**
     * Plays a single crisp RichTap HE 1.0 `transient` impulse.
     *
     * @param intensity Strength in `[1, 100]`.
     * @param frequency Crispness / sharpness in `[0, 100]` (higher = sharper Taptic peak).
     * @return `true` if successfully dispatched to Xiaomi's DynamicEffect HAL.
     */
    fun playTransient(
        vibratorManager: VibratorManager?,
        vibrator: Vibrator?,
        attrs: VibrationAttributes?,
        intensity: Int,
        frequency: Int
    ): Boolean {
        ensureInit()
        if (!available) return false

        val i = intensity.coerceIn(1, 100)
        val f = frequency.coerceIn(0, 100)
        val json = """
            {"Metadata":{"Version":1},"Pattern":[{"Event":{"Type":"transient","RelativeTime":0,"Parameters":{"Intensity":$i,"Frequency":$f}}}]}
        """.trimIndent()

        return try {
            val effect = createMethod?.invoke(null, json) ?: return false

            // Path A (preferred): DynamicEffect extends CombinedVibration on HyperOS!
            // Routing via VibratorManager preserves explicit USAGE_HARDWARE_FEEDBACK
            // (so it plays even when user has TOUCH haptics turned OFF — matching dev.idroid.panel!).
            if (vibratorManager != null && effect is CombinedVibration && attrs != null) {
                vibratorManager.vibrate(effect, attrs)
                return true
            }

            // Path B: Vibrator.vibrate(DynamicEffect, VibrationAttributes) if exposed
            if (vibrator != null && vibrateDynamicMethod != null && attrs != null) {
                vibrateDynamicMethod?.invoke(vibrator, effect, attrs)
                return true
            }

            // Path C: HapticPlayer(effect).start(1)
            val player = playerCtor?.newInstance(effect) ?: return false
            when {
                startWithLoopMethod != null -> startWithLoopMethod?.invoke(player, 1)
                startMethod != null -> startMethod?.invoke(player)
                else -> return false
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "DynamicEffect playTransient failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    @Synchronized
    private fun ensureInit() {
        if (initialized) return
        initialized = true
        try {
            val deClass = Class.forName("android.os.DynamicEffect")
            val create = deClass.getMethod("create", String::class.java)
            dynamicEffectClass = deClass
            createMethod = create

            // Check optional Vibrator.vibrate(DynamicEffect, VibrationAttributes)
            vibrateDynamicMethod = runCatching {
                Vibrator::class.java.getMethod("vibrate", deClass, VibrationAttributes::class.java)
            }.getOrNull()

            // Check HapticPlayer (standard HyperOS RichTap player)
            val hpClass = runCatching { Class.forName("android.os.HapticPlayer") }.getOrNull()
            if (hpClass != null) {
                val hpAvailable = runCatching {
                    hpClass.getMethod("isAvailable").invoke(null) as? Boolean
                }.getOrNull() ?: true
                if (hpAvailable) {
                    hapticPlayerClass = hpClass
                    playerCtor = hpClass.getConstructor(deClass)
                    startWithLoopMethod = runCatching {
                        hpClass.getMethod("start", Int::class.javaPrimitiveType)
                    }.getOrNull()
                    startMethod = runCatching {
                        hpClass.getMethod("start")
                    }.getOrNull()
                }
            }

            available = CombinedVibration::class.java.isAssignableFrom(deClass) ||
                vibrateDynamicMethod != null ||
                (playerCtor != null && (startWithLoopMethod != null || startMethod != null))

            Log.i(
                TAG,
                "RichTap init: available=$available isCombined=${CombinedVibration::class.java.isAssignableFrom(deClass)} " +
                    "hasVibMethod=${vibrateDynamicMethod != null} hasPlayer=${playerCtor != null}"
            )
        } catch (t: Throwable) {
            available = false
            Log.i(TAG, "RichTap unavailable: ${t.javaClass.simpleName}: ${t.message}")
        }
    }
}
