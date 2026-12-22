package dev.openmotion.console.games

import dev.openmotion.console.CameraMap
import dev.openmotion.console.Joint
import dev.openmotion.console.PoseTopology
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

/**
 * How far a player leans or ducks from the way they normally stand, in their own shoulder widths, so
 * it works at any distance from the camera. Shoulders only: the joints tracked best, always in frame.
 * The normal stance is learned while [Mode.SETTLE] and then follows slowly, for players who wander.
 */
internal class Stance {
    enum class Mode {
        /** Not playing yet: wherever they stand is normal. */
        SETTLE,
        /** Small offsets are drift and are absorbed; big ones are moves and mostly kept. */
        FOLLOW,
        /** Offsets are held on purpose (steering). */
        HOLD,
    }

    var homeX = 0f
        private set
    var homeY = 0f
        private set
    var homeW = 0.14f
        private set
    /** Shoulder widths to the right of (positive) or left of normal. */
    var lean = 0f
        private set
    /** Shoulder widths below normal. */
    var drop = 0f
        private set
    var seenNanos = 0L
        private set
    private var known = false

    fun reset() {
        known = false
        lean = 0f
        drop = 0f
        seenNanos = 0L
    }

    fun update(j: List<Joint>, map: CameraMap, nowNanos: Long, mode: Mode) {
        val l = j[PoseTopology.LEFT_SHOULDER]
        val r = j[PoseTopology.RIGHT_SHOULDER]
        if (l.visibility < SEEN || r.visibility < SEEN) return
        val x = (map.x(l.x) + map.x(r.x)) / 2f
        val y = (map.y(l.y) + map.y(r.y)) / 2f
        val w = max(abs(map.x(l.x) - map.x(r.x)), MIN_WIDTH)
        val dt = if (seenNanos == 0L) 0f else ((nowNanos - seenNanos) / 1e9f).coerceIn(0f, 0.2f)
        seenNanos = nowNanos
        if (!known) {
            known = true
            homeX = x
            homeY = y
            homeW = w
        }
        val near = abs(x - homeX) < DRIFT * homeW && abs(y - homeY) < DRIFT * homeW
        val seconds = when (mode) {
            Mode.SETTLE -> 0.3f
            Mode.FOLLOW -> if (near) 2f else 8f
            Mode.HOLD -> 25f
        }
        val k = 1f - exp(-dt / seconds)
        homeX += (x - homeX) * k
        homeY += (y - homeY) * k
        // Turning or ducking narrows the shoulders for a moment: learn the width only while standing normally.
        if (near) homeW += (w - homeW) * k
        lean = (x - homeX) / homeW
        drop = (y - homeY) / homeW
    }

    private companion object {
        const val SEEN = 0.3f
        const val MIN_WIDTH = 0.05f
        const val DRIFT = 0.25f
    }
}
