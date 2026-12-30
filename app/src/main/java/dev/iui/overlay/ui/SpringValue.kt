package dev.iui.overlay.ui

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Lightweight, allocation-free damped harmonic oscillator for 120Hz UI animations.
 * Uses semi-implicit Euler integration with clamped dt to stay rock-solid across
 * refresh rates and frame drops.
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
        val displacement = value - target
        val damping = 2f * dampingRatio * sqrt(stiffness)
        val accel = -stiffness * displacement - damping * velocity

        velocity += accel * dt
        value += velocity * dt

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
