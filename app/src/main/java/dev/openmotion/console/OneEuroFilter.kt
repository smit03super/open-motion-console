package dev.openmotion.console

import kotlin.math.PI
import kotlin.math.abs

/**
 * One Euro filter (Casiez et al., CHI 2012): smooths jitter when still,
 * follows quickly when moving fast. Units are normalized image coordinates.
 */
class OneEuroFilter(
    private val minCutoff: Double = 1.2,
    private val beta: Double = 2.0,
    private val derivativeCutoff: Double = 1.0,
) {
    private var initialized = false
    private var xPrev = 0.0
    private var dxPrev = 0.0
    private var tPrevNanos = 0L

    /** Smoothed derivative from the last [filter] call, in units per second. */
    val velocity: Double get() = dxPrev

    fun filter(x: Double, tNanos: Long): Double {
        if (!initialized) {
            initialized = true
            xPrev = x
            dxPrev = 0.0
            tPrevNanos = tNanos
            return x
        }
        val dt = (tNanos - tPrevNanos).coerceAtLeast(1L) / 1e9
        val dx = (x - xPrev) / dt
        val dxHat = lerp(dxPrev, dx, alpha(derivativeCutoff, dt))
        val cutoff = minCutoff + beta * abs(dxHat)
        val xHat = lerp(xPrev, x, alpha(cutoff, dt))
        xPrev = xHat
        dxPrev = dxHat
        tPrevNanos = tNanos
        return xHat
    }

    private fun alpha(cutoff: Double, dt: Double): Double {
        val tau = 1.0 / (2.0 * PI * cutoff)
        return 1.0 / (1.0 + tau / dt)
    }

    private fun lerp(prev: Double, current: Double, a: Double) = a * current + (1.0 - a) * prev
}
