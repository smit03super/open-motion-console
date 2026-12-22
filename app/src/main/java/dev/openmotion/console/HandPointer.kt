package dev.openmotion.console

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max

/**
 * Turns each player's raised hand into a menu pointer. A box in front of the upper body covers the
 * whole screen, so every button is within easy reach wherever the player stands. The higher hand
 * points; hanging hands and hands on hips do nothing. Positions are shares of the screen (0..1).
 */
class HandPointer {
    private class State {
        var x = 0f
        var y = 0f
        var side = 0
        var seenNanos = 0L
        var movedNanos = 0L
        var active = false
    }

    private val states = Array(MoveNetTracker.MAX_PLAYERS) { State() }

    fun active(slot: Int) = states[slot].active
    fun x(slot: Int) = states[slot].x
    fun y(slot: Int) = states[slot].y

    /** Call once per drawn frame. */
    fun update(pose: PoseFrame?, map: CameraMap, now: Long) {
        for (slot in states.indices) {
            val s = states[slot]
            val target = pose?.players?.firstOrNull { it.slot == slot }?.let { point(it.joints, map, s) }
            if (target == null) {
                // A short tracking gap does not drop the pointer.
                if (now - s.seenNanos > KEEP_NANOS) s.active = false
                s.movedNanos = now
                continue
            }
            val k = if (s.active) 1f - exp(-((now - s.movedNanos) / 1e9f) / SMOOTH_S) else 1f
            s.x += (target.first - s.x) * k
            s.y += (target.second - s.y) * k
            s.active = true
            s.seenNanos = now
            s.movedNanos = now
        }
    }

    private fun point(j: List<Joint>, map: CameraMap, s: State): Pair<Float, Float>? {
        val ls = j[PoseTopology.LEFT_SHOULDER]
        val rs = j[PoseTopology.RIGHT_SHOULDER]
        if (ls.visibility < SEEN || rs.visibility < SEEN) return null
        val cx = map.x((ls.x + rs.x) / 2f)
        val cy = map.y((ls.y + rs.y) / 2f)
        var size = abs(map.x(ls.x) - map.x(rs.x))
        val lh = j[PoseTopology.LEFT_HIP]
        val rh = j[PoseTopology.RIGHT_HIP]
        // Shoulders look narrow when the player turns; the torso's height does not.
        if (lh.visibility >= SEEN && rh.visibility >= SEEN) size = max(size, (map.y((lh.y + rh.y) / 2f) - cy) * TORSO_TO_SHOULDERS)
        size = max(size, MIN_SIZE)

        val left = j[PoseTopology.LEFT_HAND]
        val right = j[PoseTopology.RIGHT_HAND]
        fun usable(h: Joint) = h.visibility >= SEEN && map.y(h.y) < cy + size * REST
        val l = usable(left)
        val r = usable(right)
        if (!l && !r) return null
        // The other hand takes over only when clearly higher.
        val margin = if (!s.active) 0f else if (s.side == 0) SWITCH * size else -SWITCH * size
        s.side = when {
            !r -> 0
            !l -> 1
            else -> if (map.y(left.y) - margin <= map.y(right.y)) 0 else 1
        }
        val hand = if (s.side == 0) left else right
        return (0.5f + (map.x(hand.x) - cx) / (2f * SIDE * size)).coerceIn(0f, 1f) to
            ((map.y(hand.y) - cy + UP * size) / ((UP + DOWN) * size)).coerceIn(0f, 1f)
    }

    companion object {
        // The box, in shoulder widths from the middle of the shoulders.
        internal const val SIDE = 1.5f
        internal const val UP = 1.2f
        internal const val DOWN = 0.9f
        /** Hands lower than this are resting. */
        private const val REST = 1.05f
        private const val SWITCH = 0.35f
        private const val TORSO_TO_SHOULDERS = 0.65f
        private const val MIN_SIZE = 0.05f
        private const val SEEN = 0.3f
        /** The box magnifies movement a few times, so jitter needs damping. */
        private const val SMOOTH_S = 0.1f
        private const val KEEP_NANOS = 250_000_000L
    }
}
