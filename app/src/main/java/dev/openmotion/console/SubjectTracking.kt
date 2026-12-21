package dev.openmotion.console

import kotlin.math.abs
import kotlin.math.max

/** One tracked person: a fixed player slot, the latest keypoints and the crop to look in next. */
class Subject(val slot: Int) {
    /** 17 x (y, x, score), normalized to the (unmirrored) camera image. */
    val kp = FloatArray(MoveNetKeypoints.COUNT * 3)
    /** Where to look next frame; null while searching. */
    var crop: CropRegion? = null
        private set
    var found = false
        private set
    /** Consecutive frames this person has been tracked. */
    var age = 0
        private set
    private var lastX = 0f
    private var lastY = 0f
    val centerX: Float get() = (kp[LS * 3 + 1] + kp[RS * 3 + 1]) / 2f
    val centerY: Float get() = (kp[LS * 3] + kp[RS * 3]) / 2f
    val shoulderWidth: Float get() = abs(kp[LS * 3 + 1] - kp[RS * 3 + 1])

    /** Judges the keypoints just written to [kp] and picks the next crop. */
    fun accept(w: Int, h: Int) {
        var confident = 0
        for (i in 0 until MoveNetKeypoints.COUNT) if (kp[i * 3 + 2] >= PRESENT_SCORE) confident++
        if (confident < PRESENT_COUNT) {
            lose()
            return
        }
        // A body cannot teleport: a sudden jump means the model locked onto someone else.
        val dx = centerX - lastX
        val dy = centerY - lastY
        lastX = centerX
        lastY = centerY
        age = if (found && dx * dx + dy * dy < TELEPORT2) age + 1 else 1
        found = true
        crop = MoveNetCrop.next(kp, w, h).takeIf { it != MoveNetCrop.full(w, h) }
    }

    fun lose() {
        found = false
        crop = null
        age = 0
    }

    private companion object {
        const val LS = MoveNetKeypoints.LEFT_SHOULDER
        const val RS = MoveNetKeypoints.RIGHT_SHOULDER
        const val PRESENT_SCORE = 0.3f
        const val PRESENT_COUNT = 5
        const val TELEPORT2 = 0.12f * 0.12f
    }
}

/**
 * Keeps two single-person trackers on two different people. Player 1 starts on the left of the
 * screen and player 2 on the right; the screen is a mirror, so in camera pixels player 1 is on the
 * right half. Once found, each keeps following their own body crop wherever they walk.
 */
object SubjectTracking {
    /** Full-height square to look for [me] in: away from the other player, else on my own side. */
    fun searchRegion(me: Subject, other: Subject, w: Int, h: Int): CropRegion {
        val lowSide = if (other.found) other.centerX > 0.5f else me.slot == 1
        if (w <= h) return MoveNetCrop.full(w, h)
        val width = h.toFloat() / w
        return CropRegion(0f, if (lowSide) 0f else 1f - width, 1f, width)
    }

    /** Both trackers on one person: the longer-running one keeps them, or whoever's side they stand on. */
    fun resolveDuplicate(a: Subject, b: Subject) {
        if (!a.found || !b.found) return
        val size = max(max(a.shoulderWidth, b.shoulderWidth), MIN_SIZE)
        if (abs(a.centerX - b.centerX) > size * SAME_X || abs(a.centerY - b.centerY) > size * SAME_Y) return
        val dropB = when {
            a.age != b.age -> a.age > b.age
            else -> (a.centerX > 0.5f) == (a.slot == 0)
        }
        if (dropB) b.lose() else a.lose()
    }

    private const val MIN_SIZE = 0.05f
    private const val SAME_X = 0.5f
    /** Taller than wide: y is normalized by the smaller image dimension. */
    private const val SAME_Y = 1f
}
