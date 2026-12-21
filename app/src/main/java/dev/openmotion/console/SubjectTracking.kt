package dev.openmotion.console

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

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
    /** Frames since this person was last seen. */
    private var absent = LONG_ABSENCE
    /** Just found for the first time, or after being away for a while. */
    var arrived = false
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
        arrived = absent >= LONG_ABSENCE
        absent = 0
        found = true
        crop = MoveNetCrop.next(kp, w, h).takeIf { it != MoveNetCrop.full(w, h) }
    }

    fun lose() {
        found = false
        crop = null
        age = 0
        arrived = false
        if (absent < LONG_ABSENCE) absent++
    }

    /** Trades people with [other]; the slots stay. */
    fun swap(other: Subject) {
        for (i in kp.indices) kp[i] = other.kp[i].also { other.kp[i] = kp[i] }
        crop = other.crop.also { other.crop = crop }
        found = other.found.also { other.found = found }
        age = other.age.also { other.age = age }
        lastX = other.lastX.also { other.lastX = lastX }
        lastY = other.lastY.also { other.lastY = lastY }
    }

    private companion object {
        const val LS = MoveNetKeypoints.LEFT_SHOULDER
        const val RS = MoveNetKeypoints.RIGHT_SHOULDER
        const val PRESENT_SCORE = 0.3f
        const val PRESENT_COUNT = 5
        /** About a second of tracking. */
        const val LONG_ABSENCE = 30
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

    /**
     * When someone joins, slots follow the lobby's promise: player 1 on the left of the screen. After
     * that people may cross freely and keep their slots. True if they traded places.
     */
    fun seatNewcomer(a: Subject, b: Subject): Boolean {
        if (!a.found || !b.found || !(a.arrived || b.arrived) || a.centerX >= b.centerX) return false
        a.swap(b)
        return true
    }

    /**
     * The area of [other]'s torso to grey out when looking for [me], in image-normalized units, or
     * null when there is nothing to hide or the two torsos overlap (hiding it would hide [me] too).
     * The torso is what MoveNet locks onto, so hiding it keeps each pass on its own person.
     */
    fun torsoMask(other: Subject, me: Subject): CropRegion? {
        if (!other.found) return null
        val box = torsoBox(other.kp) ?: return null
        if (me.found) {
            val mine = torsoBox(me.kp)
            if (mine != null && overlaps(box, mine)) return null
        }
        return box
    }

    /** Shoulders and hips with a margin: yMin, xMin, height, width. Hips are guessed if not seen. */
    private fun torsoBox(kp: FloatArray): CropRegion? {
        val ls = MoveNetKeypoints.LEFT_SHOULDER
        val rs = MoveNetKeypoints.RIGHT_SHOULDER
        if (kp[ls * 3 + 2] < TRUST || kp[rs * 3 + 2] < TRUST) return null
        var x0 = min(kp[ls * 3 + 1], kp[rs * 3 + 1])
        var x1 = max(kp[ls * 3 + 1], kp[rs * 3 + 1])
        val y0 = min(kp[ls * 3], kp[rs * 3])
        var y1 = max(kp[ls * 3], kp[rs * 3])
        var hips = 0
        for (j in intArrayOf(MoveNetKeypoints.LEFT_HIP, MoveNetKeypoints.RIGHT_HIP)) {
            if (kp[j * 3 + 2] < TRUST) continue
            hips++
            x0 = min(x0, kp[j * 3 + 1])
            x1 = max(x1, kp[j * 3 + 1])
            y1 = max(y1, kp[j * 3])
        }
        val width = x1 - x0
        if (width < MIN_SIZE / 2f) return null
        if (hips == 0) y1 = y0 + width * GUESSED_TORSO
        val padX = width * MASK_PAD_X
        val padY = (y1 - y0) * MASK_PAD_Y
        return CropRegion(y0 - padY, x0 - padX, y1 - y0 + 2 * padY, width + 2 * padX)
    }

    private fun overlaps(a: CropRegion, b: CropRegion) =
        a.xMin < b.xMin + b.width && b.xMin < a.xMin + a.width && a.yMin < b.yMin + b.height && b.yMin < a.yMin + a.height

    /**
     * Gives every elbow and wrist to the person it can belong to. A single-person model asked about
     * one player sometimes reports the other player's hand when its own is hidden or blurred:
     * - an elbow or wrist farther from its shoulder than an arm can reach is dropped;
     * - when both players claim the same spot, it stays with the one whose shoulder is nearer
     *   (relative to body size) and is dropped from the other.
     * Dropped means score 0, so the game keeps the hand's last good position instead.
     * [w] and [h] are the image size, for measuring in pixels.
     */
    fun resolveLimbs(a: Subject, b: Subject, w: Int, h: Int) {
        if (!a.found || !b.found) return
        val scaleA = bodyScale(a.kp, w, h)
        val scaleB = bodyScale(b.kp, w, h)
        if (scaleA <= 0f || scaleB <= 0f) return
        dropOutOfReach(a.kp, scaleA, w, h)
        dropOutOfReach(b.kp, scaleB, w, h)
        val same = min(scaleA, scaleB) * SAME_SPOT
        for (j in ARM_JOINTS) {
            if (a.kp[j * 3 + 2] < TRUST) continue
            for (k in ARM_JOINTS) {
                if (b.kp[k * 3 + 2] < TRUST || dist(a.kp, j, b.kp, k, w, h) > same) continue
                val fromA = dist(a.kp, j, a.kp, shoulderOf(j), w, h) / scaleA
                val fromB = dist(b.kp, k, b.kp, shoulderOf(k), w, h) / scaleB
                if (fromA <= fromB) b.kp[k * 3 + 2] = 0f else a.kp[j * 3 + 2] = 0f
                if (a.kp[j * 3 + 2] < TRUST) break
            }
        }
    }

    private fun dropOutOfReach(kp: FloatArray, scale: Float, w: Int, h: Int) {
        for (side in 0..1) {
            val shoulder = MoveNetKeypoints.LEFT_SHOULDER + side
            val elbow = LEFT_ELBOW + side
            val wrist = LEFT_WRIST + side
            if (kp[shoulder * 3 + 2] < TRUST) continue
            if (kp[elbow * 3 + 2] >= TRUST && dist(kp, shoulder, kp, elbow, w, h) > scale * ELBOW_REACH) {
                kp[elbow * 3 + 2] = 0f
                kp[wrist * 3 + 2] = 0f
            }
            if (kp[wrist * 3 + 2] >= TRUST && dist(kp, shoulder, kp, wrist, w, h) > scale * WRIST_REACH) {
                kp[wrist * 3 + 2] = 0f
            }
        }
    }

    /** Body size in pixels: shoulder width, or a share of torso height when turned sideways. */
    private fun bodyScale(kp: FloatArray, w: Int, h: Int): Float {
        val ls = MoveNetKeypoints.LEFT_SHOULDER
        val rs = MoveNetKeypoints.RIGHT_SHOULDER
        if (kp[ls * 3 + 2] < TRUST || kp[rs * 3 + 2] < TRUST) return 0f
        val shoulders = dist(kp, ls, kp, rs, w, h)
        val lh = MoveNetKeypoints.LEFT_HIP
        val rh = MoveNetKeypoints.RIGHT_HIP
        val torso = if (kp[lh * 3 + 2] >= TRUST && kp[rh * 3 + 2] >= TRUST) {
            val dy = ((kp[lh * 3] + kp[rh * 3]) - (kp[ls * 3] + kp[rs * 3])) / 2f * h
            val dx = ((kp[lh * 3 + 1] + kp[rh * 3 + 1]) - (kp[ls * 3 + 1] + kp[rs * 3 + 1])) / 2f * w
            sqrt(dx * dx + dy * dy)
        } else {
            0f
        }
        return max(shoulders, torso * TORSO_SHARE)
    }

    private fun shoulderOf(joint: Int) = MoveNetKeypoints.LEFT_SHOULDER + (joint - LEFT_ELBOW) % 2

    private fun dist(p: FloatArray, i: Int, q: FloatArray, j: Int, w: Int, h: Int): Float {
        val dy = (p[i * 3] - q[j * 3]) * h
        val dx = (p[i * 3 + 1] - q[j * 3 + 1]) * w
        return sqrt(dx * dx + dy * dy)
    }

    private const val LEFT_ELBOW = 7
    private const val LEFT_WRIST = 9
    /** Left elbow, right elbow, left wrist, right wrist (MoveNet order). */
    private val ARM_JOINTS = intArrayOf(7, 8, 9, 10)
    private const val TRUST = 0.3f
    /** Shoulder to elbow and to wrist, in body-scale units, with room for camera angle and error. */
    private const val ELBOW_REACH = 1.5f
    private const val WRIST_REACH = 2.6f
    /** Two points this close (in body-scale units) are the same hand. */
    private const val SAME_SPOT = 0.3f
    private const val TORSO_SHARE = 0.6f
    private const val GUESSED_TORSO = 1.4f
    private const val MASK_PAD_X = 0.15f
    private const val MASK_PAD_Y = 0.08f

    private const val MIN_SIZE = 0.05f
    private const val SAME_X = 0.5f
    /** Taller than wide: y is normalized by the smaller image dimension. */
    private const val SAME_Y = 1f
}
