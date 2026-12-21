package dev.openmotion.console

/**
 * Pose models return people in arbitrary order. This keeps a stable slot per player (nearest torso
 * center to the previous frame) and applies One Euro smoothing per joint. Hands are also pushed
 * forward along their velocity by [HAND_LEAD_S] to cancel part of the camera-to-screen latency.
 */
class PlayerSmoother {
    private class Track(val slot: Int, var cx: Float, var cy: Float, var lastSeenNanos: Long) {
        var matched = false
        val fx = Array(PoseTopology.COUNT) { newFilter(it) }
        val fy = Array(PoseTopology.COUNT) { newFilter(it) }
    }

    private val tracks = mutableListOf<Track>()

    fun update(raw: List<List<Joint>>, nowNanos: Long, smooth: Boolean): List<PlayerPose> {
        tracks.removeAll { nowNanos - it.lastSeenNanos > TRACK_TIMEOUT_NANOS }
        for (t in tracks) t.matched = false
        val out = ArrayList<PlayerPose>(raw.size)

        for (joints in raw) {
            if (joints.size < PoseTopology.COUNT) continue
            val cx = torsoCenterX(joints)
            val cy = torsoCenterY(joints)

            var nearest: Track? = null
            var best = MATCH_DIST2
            for (t in tracks) {
                if (t.matched) continue
                val d = dist2(t.cx, t.cy, cx, cy)
                if (d < best) {
                    best = d
                    nearest = t
                }
            }
            val track = nearest ?: Track(nextFreeSlot(), cx, cy, nowNanos).also { tracks.add(it) }
            track.matched = true
            track.cx = cx
            track.cy = cy
            track.lastSeenNanos = nowNanos

            val result = if (smooth) {
                joints.mapIndexed { i, j ->
                    if (j.visibility <= 0f) {
                        j
                    } else {
                        val x = track.fx[i].filter(j.x.toDouble(), nowNanos).toFloat()
                        val y = track.fy[i].filter(j.y.toDouble(), nowNanos).toFloat()
                        val vx = track.fx[i].velocity.toFloat()
                        val vy = track.fy[i].velocity.toFloat()
                        if (isHand(i)) {
                            Joint(
                                x + (vx * HAND_LEAD_S).coerceIn(-MAX_LEAD, MAX_LEAD),
                                y + (vy * HAND_LEAD_S).coerceIn(-MAX_LEAD, MAX_LEAD),
                                j.visibility, vx, vy,
                            )
                        } else {
                            Joint(x, y, j.visibility, vx, vy)
                        }
                    }
                }
            } else {
                joints
            }
            out.add(PlayerPose(track.slot, result))
        }
        if (out.size > 1) out.sortBy { it.slot }
        return out
    }

    private fun nextFreeSlot(): Int {
        var slot = 0
        while (tracks.any { it.slot == slot }) slot++
        return slot
    }

    private fun torsoCenterX(j: List<Joint>) =
        (j[PoseTopology.LEFT_SHOULDER].x + j[PoseTopology.RIGHT_SHOULDER].x +
            j[PoseTopology.LEFT_HIP].x + j[PoseTopology.RIGHT_HIP].x) / 4f

    private fun torsoCenterY(j: List<Joint>) =
        (j[PoseTopology.LEFT_SHOULDER].y + j[PoseTopology.RIGHT_SHOULDER].y +
            j[PoseTopology.LEFT_HIP].y + j[PoseTopology.RIGHT_HIP].y) / 4f

    private fun dist2(ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = ax - bx
        val dy = ay - by
        return dx * dx + dy * dy
    }

    companion object {
        /** Prediction for hands: roughly the camera-to-pose latency measured on the S8 (26 ms) plus filter lag. */
        private const val HAND_LEAD_S = 0.035f
        /** Never push a hand more than this (normalized units) from where it was seen. */
        private const val MAX_LEAD = 0.06f

        private fun isHand(joint: Int) = joint in 15..22

        /** Hands drive the games: follow fast swings with almost no lag; body joints stay calmer. */
        private fun newFilter(joint: Int) = if (isHand(joint)) {
            OneEuroFilter(minCutoff = 2.5, beta = 12.0)
        } else {
            OneEuroFilter(minCutoff = 1.2, beta = 3.0)
        }

        private const val TRACK_TIMEOUT_NANOS = 1_000_000_000L
        private const val MATCH_DIST2 = 0.25f * 0.25f
    }
}
