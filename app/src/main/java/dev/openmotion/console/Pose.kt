package dev.openmotion.console

/**
 * Normalized (0..1) landmark in the mirrored, upright camera frame. [vx] and [vy] are the smoothed
 * velocity in normalized units per second (0 when unsmoothed), used to extrapolate between frames.
 */
data class Joint(val x: Float, val y: Float, val visibility: Float, val vx: Float = 0f, val vy: Float = 0f)

/**
 * [slot] is a stable player index (0 or 1) assigned by [MoveNetTracker]. [fresh] is false when this
 * is the player's previous pose repeated because the frame was spent on the other player.
 */
class PlayerPose(val slot: Int, val joints: List<Joint>, val fresh: Boolean = true)

class PoseFrame(
    val players: List<PlayerPose>,
    val imageWidth: Int,
    val imageHeight: Int,
    /** Time spent cropping and running the model, for all players together. */
    val inferenceMs: Long,
    /** Time from the camera frame arriving to landmarks being ready. */
    val latencyMs: Long,
    /** SystemClock.elapsedRealtimeNanos() when the landmarks became ready; hands are predicted to this moment. */
    val timestampNanos: Long,
    /** SystemClock.elapsedRealtimeNanos() when the camera took the picture. */
    val captureNanos: Long = timestampNanos,
)

/** MediaPipe Pose Landmarker 33-point topology. */
object PoseTopology {
    const val COUNT = 33
    const val LEFT_SHOULDER = 11
    const val RIGHT_SHOULDER = 12
    const val LEFT_WRIST = 15
    const val RIGHT_WRIST = 16
    /** Middle of the hand, estimated from elbow and wrist: what a player aims with, not the wrist. */
    const val LEFT_HAND = 19
    const val RIGHT_HAND = 20
    const val LEFT_HIP = 23
    const val RIGHT_HIP = 24

    val CONNECTIONS: Array<IntArray> = arrayOf(
        // Face
        intArrayOf(0, 1), intArrayOf(1, 2), intArrayOf(2, 3), intArrayOf(3, 7),
        intArrayOf(0, 4), intArrayOf(4, 5), intArrayOf(5, 6), intArrayOf(6, 8),
        intArrayOf(9, 10),
        // Torso and arms
        intArrayOf(11, 12), intArrayOf(11, 13), intArrayOf(13, 15), intArrayOf(15, 17),
        intArrayOf(15, 19), intArrayOf(15, 21), intArrayOf(17, 19), intArrayOf(12, 14),
        intArrayOf(14, 16), intArrayOf(16, 18), intArrayOf(16, 20), intArrayOf(16, 22),
        intArrayOf(18, 20), intArrayOf(11, 23), intArrayOf(12, 24), intArrayOf(23, 24),
        // Legs
        intArrayOf(23, 25), intArrayOf(24, 26), intArrayOf(25, 27), intArrayOf(26, 28),
        intArrayOf(27, 29), intArrayOf(28, 30), intArrayOf(29, 31), intArrayOf(30, 32),
        intArrayOf(27, 31), intArrayOf(28, 32),
    )
}

/** Maps normalized pose coordinates (0..1) into world units (screen height = 1): world = off + pose * scale. */
class CameraMap(var offX: Float = 0f, var offY: Float = 0f, var scaleX: Float = 1f, var scaleY: Float = 1f) {
    fun set(offX: Float, offY: Float, scaleX: Float, scaleY: Float) {
        this.offX = offX
        this.offY = offY
        this.scaleX = scaleX
        this.scaleY = scaleY
    }

    fun x(nx: Float) = offX + nx * scaleX
    fun y(ny: Float) = offY + ny * scaleY
}
