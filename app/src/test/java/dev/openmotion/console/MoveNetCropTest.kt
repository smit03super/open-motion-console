package dev.openmotion.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MoveNetCropTest {
    @Test
    fun fullCropIsSquareInPixels() {
        val c = MoveNetCrop.full(640, 480)
        assertEquals(c.width * 640, c.height * 480, 0.01f)
        assertEquals(0f, c.xMin, 0f)
        assertEquals(-(640 - 480) / 2f / 480f, c.yMin, 1e-4f)
    }

    private fun standingPerson(cx: Float, cy: Float, size: Float): FloatArray {
        // 17 keypoints in normalized image coords; torso around (cx, cy), arms and legs spread by size.
        val kp = FloatArray(51)
        fun set(i: Int, y: Float, x: Float) { kp[i * 3] = y; kp[i * 3 + 1] = x; kp[i * 3 + 2] = 0.9f }
        for (i in 0 until 17) set(i, cy, cx)
        set(5, cy - size * 0.15f, cx - size * 0.1f); set(6, cy - size * 0.15f, cx + size * 0.1f)
        set(11, cy, cx - size * 0.07f); set(12, cy, cx + size * 0.07f)
        set(9, cy - size * 0.2f, cx - size * 0.4f); set(10, cy - size * 0.2f, cx + size * 0.4f)
        set(15, cy + size * 0.4f, cx - size * 0.1f); set(16, cy + size * 0.4f, cx + size * 0.1f)
        return kp
    }

    @Test
    fun nextCropCentersOnTorso() {
        val kp = standingPerson(0.5f, 0.5f, 0.5f)
        val c = MoveNetCrop.next(kp, 640, 480)
        val centerX = (c.xMin + c.width / 2f)
        val centerY = (c.yMin + c.height / 2f)
        assertEquals(0.5f, centerX, 0.01f)
        assertEquals(0.5f, centerY, 0.01f)
        assertEquals(c.width * 640, c.height * 480, 0.01f)
        assertTrue(c.height < 1.5f)
    }

    @Test
    fun lostTorsoFallsBackToFullFrame() {
        val kp = standingPerson(0.5f, 0.5f, 0.5f)
        kp[11 * 3 + 2] = 0.05f
        assertEquals(MoveNetCrop.full(640, 480), MoveNetCrop.next(kp, 640, 480))
    }

    @Test
    fun samplerMapsCenterAndBlanksPadding() {
        val w = 640
        val h = 480
        val src = ByteArray(w * h * 4)
        for (y in 0 until h) for (x in 0 until w) {
            val o = (y * w + x) * 4
            src[o] = (x * 255 / (w - 1)).toByte()   // red ramps left to right
            src[o + 1] = (y * 255 / (h - 1)).toByte() // green ramps top to bottom
            src[o + 2] = 7
            src[o + 3] = -1
        }
        val out = ByteArray(192 * 192 * 3)
        FrameSampler().sample(src, w * 4, w, h, MoveNetCrop.full(w, h), 192, 192, out)
        // Top row is padding (4:3 image in a square), center is the image center.
        assertEquals(0, out[0].toInt())
        val center = (96 * 192 + 96) * 3
        assertEquals(127.5, (out[center].toInt() and 255).toDouble(), 3.0)
        assertEquals(127.5, (out[center + 1].toInt() and 255).toDouble(), 3.0)
        assertEquals(7, out[center + 2].toInt())
    }

    @Test
    fun mirrorFlipsXAndLeavesYAndScore() {
        val kp = FloatArray(51)
        kp[9 * 3] = 0.4f; kp[9 * 3 + 1] = 0.2f; kp[9 * 3 + 2] = 0.8f // left wrist, left of image
        val raw = MoveNetKeypoints.toJoints(kp, 0, mirror = false)[PoseTopology.LEFT_WRIST]
        val mirrored = MoveNetKeypoints.toJoints(kp, 0, mirror = true)[PoseTopology.LEFT_WRIST]
        assertEquals(0.2f, raw.x, 1e-6f)
        assertEquals(0.8f, mirrored.x, 1e-6f)
        assertEquals(raw.y, mirrored.y, 0f)
        assertEquals(0.8f, mirrored.visibility, 1e-6f)
        assertEquals(0f, MoveNetKeypoints.toJoints(kp, 0, true)[PoseTopology.COUNT - 1].visibility, 0f)
    }

    @Test
    fun reusedSamplerMatchesFreshSamplerAcrossCrops() {
        val w = 64
        val h = 48
        val src = ByteArray(w * h * 4) { (it * 31 % 251).toByte() }
        val crops = listOf(MoveNetCrop.full(w, h), CropRegion(0.1f, 0.2f, 0.5f, 0.375f), CropRegion(-0.2f, 0.5f, 0.8f, 0.6f))
        val reused = FrameSampler()
        for (crop in crops) {
            val a = ByteArray(32 * 32 * 3)
            val b = ByteArray(32 * 32 * 3)
            reused.sample(src, w * 4, w, h, crop, 32, 32, a)
            FrameSampler().sample(src, w * 4, w, h, crop, 32, 32, b)
            org.junit.Assert.assertArrayEquals(b, a)
        }
    }
}
