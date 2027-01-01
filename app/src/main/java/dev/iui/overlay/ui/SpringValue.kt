package dev.iui.overlay.ui

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Lightweight, allocation-free damped harmonic oscillator for 120Hz UI animations.
 * Uses exact closed-form integration for critically damped springs (zero dt-jitter
 * across frame drops & variable refresh rates) and sub-stepped semi-implicit Euler
 * for under-damped springs.
 */
class SpringValue(
    initialValue: Float,
    var stiffness: Float = 380f,
    var dampingRatio: Float = 0.82f,
    private val epsilon: Float = 0.002f
) {
    var value: Float = initialValue
    var target: Float = initialValue
    var velocity: Float = 0f

    fun snapTo(v: Float) {
        value = v
        target = v
        velocity = 0f
    }

    fun impulse(deltaVelocity: Float) {
        velocity += deltaVelocity
    }

    /**
     * Advances the spring by [dtSeconds]. Returns `true` if still moving.
     */
    fun step(dtSeconds: Float): Boolean {
        val dt = dtSeconds.coerceIn(0.001f, 0.032f)
        val w = sqrt(stiffness.coerceAtLeast(1f))

        if (dampingRatio >= 0.999f) {
            // Exact analytical critically damped step: immune to dt spikes / frame drops
            val e = exp((-w * dt).toDouble()).toFloat()
            val dx = value - target
            val c2 = velocity + w * dx
            val term = dx + c2 * dt
            value = target + term * e
            velocity = (c2 - w * term) * e
        } else {
            val damping = 2f * dampingRatio * w
            val steps = (dt / 0.004f).toInt().coerceAtLeast(1)
            val sdt = dt / steps
            for (i in 0 until steps) {
                val displacement = value - target
                val accel = -stiffness * displacement - damping * velocity
                velocity += accel * sdt
                value += velocity * sdt
            }
        }

        return if (abs(value - target) < epsilon && abs(velocity) < epsilon * 8f) {
            value = target
            velocity = 0f
            false
        } else {
            true
        }
    }

    fun isSettled(): Boolean {
        return abs(value - target) < epsilon && abs(velocity) < epsilon * 8f
    }
}
