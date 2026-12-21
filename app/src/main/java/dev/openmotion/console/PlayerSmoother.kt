package dev.openmotion.console

/**
 * One Euro smoothing per joint for a fixed set of player slots. The tracker decides who is in which
 * slot, so a slot can never be invented here. Hands are pushed forward along their velocity to
 * cancel the camera-to-pose latency of the frame they came from.
 */
class PlayerSmoother(slots: Int) {
    private class Track {
        var lastNanos = 0L
        var cx = 0f
        var cy = 0f
        var fx = newFilters()
        var fy = newFilters()

        fun reset() {
            fx = newFilters()
            fy = newFilters()
        }
    }

    private val tracks = Array(slots) { Track() }

    /**
     * Smooths [joints] seen at [captureNanos] for player [slot]; hands are predicted to
     * [targetNanos]. A long gap or a jump across the room restarts the filters instead of dragging
     * the old position along.
     */
    fun update(slot: Int, joints: List<Joint>, captureNanos: Long, targetNanos: Long): PlayerPose {
        val track = tracks[slot]
        val cx = torso(joints) { it.x }
        val cy = torso(joints) { it.y }
        val dx = cx - track.cx
        val dy = cy - track.cy
        if (captureNanos - track.lastNanos > GAP_NANOS || dx * dx + dy * dy > JUMP_DIST2) track.reset()
        track.lastNanos = captureNanos
        track.cx = cx
        track.cy = cy

        val lead = ((targetNanos - captureNanos) / 1e9f).coerceIn(0f, MAX_LEAD_S)
        val out = ArrayList<Joint>(joints.size)
        for (i in joints.indices) {
            val j = joints[i]
            // A guess the model does not believe in would throw the filters off.
            if (j.visibility < MIN_TRUST) {
                out.add(j)
                continue
            }
            var x = track.fx[i].filter(j.x.toDouble(), captureNanos).toFloat()
            var y = track.fy[i].filter(j.y.toDouble(), captureNanos).toFloat()
            val vx = track.fx[i].velocity.toFloat()
            val vy = track.fy[i].velocity.toFloat()
            if (isHand(i)) {
                x += (vx * lead).coerceIn(-MAX_LEAD, MAX_LEAD)
                y += (vy * lead).coerceIn(-MAX_LEAD, MAX_LEAD)
            }
            out.add(Joint(x, y, j.visibility, vx, vy))
        }
        return PlayerPose(slot, out)
    }

    private inline fun torso(j: List<Joint>, axis: (Joint) -> Float) =
        (axis(j[PoseTopology.LEFT_SHOULDER]) + axis(j[PoseTopology.RIGHT_SHOULDER]) +
            axis(j[PoseTopology.LEFT_HIP]) + axis(j[PoseTopology.RIGHT_HIP])) / 4f

    companion object {
        /**
         * Longest latency prediction may cancel. Kept short: the camera picture on screen is itself
         * delayed, so pushing hands further ahead makes them run in front of the player's real hands
         * and overshoot when a swing stops.
         */
        const val MAX_LEAD_S = 0.03f
        /** Never push a hand more than this (normalized units) from where it was seen. */
        private const val MAX_LEAD = 0.08f
        private const val MIN_TRUST = 0.15f
        private const val GAP_NANOS = 400_000_000L
        private const val JUMP_DIST2 = 0.25f * 0.25f

        private fun isHand(joint: Int) = joint in 15..22

        /**
         * Hands drive the games: follow fast swings with almost no lag. Their velocity uses a high
         * cutoff so prediction reacts to starts and stops instead of overshooting them.
         */
        private fun newFilters() = Array(PoseTopology.COUNT) {
            if (isHand(it)) OneEuroFilter(minCutoff = 2.5, beta = 12.0, derivativeCutoff = 6.0)
            else OneEuroFilter(minCutoff = 1.2, beta = 3.0)
        }
    }
}
