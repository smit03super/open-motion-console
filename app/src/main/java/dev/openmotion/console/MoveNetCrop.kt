package dev.openmotion.console

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** Square-in-pixels crop of the camera image, in normalized image coordinates. May extend outside the image. */
data class CropRegion(val yMin: Float, val xMin: Float, val height: Float, val width: Float)

/** MoveNet's 17 keypoints, as laid out in its output tensor ([y, x, score] per keypoint). */
object MoveNetKeypoints {
    const val COUNT = 17
    const val LEFT_SHOULDER = 5
    const val RIGHT_SHOULDER = 6
    const val LEFT_HIP = 11
    const val RIGHT_HIP = 12

    /** MoveNet keypoint index -> index in the 33-point [PoseTopology] layout the game and renderer use. */
    val TO_POSE33 = intArrayOf(0, 2, 5, 7, 8, 11, 12, 13, 14, 15, 16, 23, 24, 25, 26, 27, 28)

    private val HIDDEN = Joint(0f, 0f, 0f)

    /**
     * 17 points ([k] holds y, x, score from [base]; image-normalized) -> the 33-point layout.
     * Unmapped joints are hidden (visibility 0). With [mirror], x becomes 1 - x.
     */
    fun toJoints(k: FloatArray, base: Int, mirror: Boolean): List<Joint> {
        val joints = ArrayList<Joint>(PoseTopology.COUNT)
        repeat(PoseTopology.COUNT) { joints.add(HIDDEN) }
        for (i in 0 until COUNT) {
            val y = k[base + i * 3]
            val x = k[base + i * 3 + 1]
            joints[TO_POSE33[i]] = Joint(if (mirror) 1f - x else x, y, k[base + i * 3 + 2])
        }
        return joints
    }
}

/** The crop-tracking scheme from the MoveNet reference: re-center on the body each frame. */
object MoveNetCrop {
    private const val MIN_SCORE = 0.2f
    private const val TORSO_MARGIN = 1.9f
    private const val BODY_MARGIN = 1.2f

    /** Whole image, padded to a square. */
    fun full(w: Int, h: Int): CropRegion =
        if (w >= h) CropRegion((h / 2f - w / 2f) / h, 0f, w.toFloat() / h, 1f)
        else CropRegion(0f, (w / 2f - h / 2f) / w, 1f, h.toFloat() / w)

    /**
     * Next frame's crop from this frame's keypoints. [kp] holds 17 x (y, x, score), with y and x
     * normalized to the full image. Falls back to [full] when the torso is not visible.
     */
    fun next(kp: FloatArray, w: Int, h: Int): CropRegion {
        fun y(i: Int) = kp[i * 3] * h
        fun x(i: Int) = kp[i * 3 + 1] * w
        fun s(i: Int) = kp[i * 3 + 2]

        val torsoVisible = s(MoveNetKeypoints.LEFT_HIP) >= MIN_SCORE && s(MoveNetKeypoints.RIGHT_HIP) >= MIN_SCORE &&
            (s(MoveNetKeypoints.LEFT_SHOULDER) >= MIN_SCORE || s(MoveNetKeypoints.RIGHT_SHOULDER) >= MIN_SCORE)
        if (!torsoVisible) return full(w, h)

        val cy = (y(MoveNetKeypoints.LEFT_HIP) + y(MoveNetKeypoints.RIGHT_HIP)) / 2f
        val cx = (x(MoveNetKeypoints.LEFT_HIP) + x(MoveNetKeypoints.RIGHT_HIP)) / 2f

        var torsoY = 0f
        var torsoX = 0f
        for (j in intArrayOf(
            MoveNetKeypoints.LEFT_SHOULDER, MoveNetKeypoints.RIGHT_SHOULDER,
            MoveNetKeypoints.LEFT_HIP, MoveNetKeypoints.RIGHT_HIP,
        )) {
            torsoY = max(torsoY, abs(cy - y(j)))
            torsoX = max(torsoX, abs(cx - x(j)))
        }
        var bodyY = 0f
        var bodyX = 0f
        for (j in 0 until MoveNetKeypoints.COUNT) {
            if (s(j) < MIN_SCORE) continue
            bodyY = max(bodyY, abs(cy - y(j)))
            bodyX = max(bodyX, abs(cx - x(j)))
        }

        var half = maxOf(torsoX * TORSO_MARGIN, torsoY * TORSO_MARGIN, bodyY * BODY_MARGIN, bodyX * BODY_MARGIN)
        half = min(half, maxOf(cx, w - cx, cy, h - cy))
        if (half > max(w, h) / 2f || half < MIN_HALF_PX) return full(w, h)
        val len = half * 2f
        return CropRegion((cy - half) / h, (cx - half) / w, len / h, len / w)
    }

    private const val MIN_HALF_PX = 24f
}

/** Bilinear crop-and-resize from an RGBA frame into packed RGB bytes. Pure, so it can be unit tested. */
object FrameSampler {
    /**
     * [src] is RGBA with [stride] bytes per row. Samples outside the image are black.
     * [dst] receives outW * outH * 3 bytes.
     */
    fun sample(src: ByteArray, stride: Int, w: Int, h: Int, crop: CropRegion, outW: Int, outH: Int, dst: ByteArray) {
        val x0 = IntArray(outW)
        val x1 = IntArray(outW)
        val wx = IntArray(outW)
        val colOk = BooleanArray(outW)
        for (ox in 0 until outW) {
            val px = (crop.xMin + (ox + 0.5f) / outW * crop.width) * w - 0.5f
            colOk[ox] = px > -1f && px < w.toFloat()
            val f = floor(px)
            wx[ox] = ((px - f) * 256f).toInt()
            x0[ox] = f.toInt().coerceIn(0, w - 1)
            x1[ox] = (f.toInt() + 1).coerceIn(0, w - 1)
        }
        var o = 0
        for (oy in 0 until outH) {
            val py = (crop.yMin + (oy + 0.5f) / outH * crop.height) * h - 0.5f
            if (py <= -1f || py >= h.toFloat()) {
                java.util.Arrays.fill(dst, o, o + outW * 3, 0)
                o += outW * 3
                continue
            }
            val f = floor(py)
            val wy = ((py - f) * 256f).toInt()
            val r0 = f.toInt().coerceIn(0, h - 1) * stride
            val r1 = (f.toInt() + 1).coerceIn(0, h - 1) * stride
            for (ox in 0 until outW) {
                if (!colOk[ox]) {
                    dst[o++] = 0; dst[o++] = 0; dst[o++] = 0
                    continue
                }
                val a = r0 + x0[ox] * 4
                val b = r0 + x1[ox] * 4
                val c = r1 + x0[ox] * 4
                val d = r1 + x1[ox] * 4
                val fx = wx[ox]
                for (ch in 0 until 3) {
                    val top = (src[a + ch].toInt() and 255) * (256 - fx) + (src[b + ch].toInt() and 255) * fx
                    val bot = (src[c + ch].toInt() and 255) * (256 - fx) + (src[d + ch].toInt() and 255) * fx
                    dst[o++] = ((top.toLong() * (256 - wy) + bot.toLong() * wy) shr 16).toByte()
                }
            }
        }
    }
}
