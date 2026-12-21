package dev.openmotion.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayerTrackingTest {
    private fun Subject.see(cx: Float) {
        for (i in 0 until MoveNetKeypoints.COUNT) set(i, 0.5f, cx)
        set(MoveNetKeypoints.LEFT_SHOULDER, 0.4f, cx + 0.04f)
        set(MoveNetKeypoints.RIGHT_SHOULDER, 0.4f, cx - 0.04f)
        accept(640, 360)
    }

    private fun Subject.set(i: Int, y: Float, x: Float) {
        kp[i * 3] = y
        kp[i * 3 + 1] = x
        kp[i * 3 + 2] = 0.9f
    }

    private fun joints(x: Float) = List(PoseTopology.COUNT) { Joint(x, 0.5f, 0.9f) }

    /** The bug that made a second player appear in one-player games. */
    @Test
    fun jumpingAcrossTheRoomKeepsTheSlotAndMovesAtOnce() {
        val smoother = PlayerSmoother(1)
        for (i in 0..10) smoother.update(0, joints(0.2f), 1_000_000_000L + i * 33_000_000L, 1_000_000_000L + i * 33_000_000L)
        val t = 1_000_000_000L + 11 * 33_000_000L
        val pose = smoother.update(0, joints(0.8f), t, t)
        assertEquals(0, pose.slot)
        assertEquals(0.8f, pose.joints[PoseTopology.LEFT_SHOULDER].x, 1e-4f)
    }

    @Test
    fun movingHandIsPredictedForwardAndRestingHandIsNot() {
        val smoother = PlayerSmoother(1)
        var pose: PlayerPose? = null
        for (i in 0..15) {
            val t = 1_000_000_000L + i * 33_000_000L
            pose = smoother.update(0, joints(0.2f + i * 0.02f), t, t + 40_000_000L)
        }
        assertTrue(pose!!.joints[PoseTopology.LEFT_WRIST].x > 0.5f)
        for (i in 16..40) {
            val t = 1_000_000_000L + i * 33_000_000L
            pose = smoother.update(0, joints(0.5f), t, t + 40_000_000L)
        }
        assertEquals(0.5f, pose!!.joints[PoseTopology.LEFT_WRIST].x, 0.003f)
    }

    @Test
    fun playersSearchOppositeSidesOfTheMirror() {
        val a = Subject(0)
        val b = Subject(1)
        // Player 1 stands left on screen, which is the right of the camera image.
        assertEquals(1f, SubjectTracking.searchRegion(a, b, 640, 360).let { it.xMin + it.width }, 1e-5f)
        assertEquals(0f, SubjectTracking.searchRegion(b, a, 640, 360).xMin, 0f)
        a.see(0.2f)
        assertEquals(1f, SubjectTracking.searchRegion(b, a, 640, 360).let { it.xMin + it.width }, 1e-5f)
    }

    @Test
    fun onePersonNeverBecomesTwoPlayers() {
        val a = Subject(0)
        val b = Subject(1)
        repeat(5) { a.see(0.5f) }
        b.see(0.51f)
        SubjectTracking.resolveDuplicate(a, b)
        assertTrue(a.found)
        assertFalse(b.found)
    }

    @Test
    fun trackerThatJumpsOntoSomeoneElseLosesToWhoeverHadThem() {
        val a = Subject(0)
        val b = Subject(1)
        repeat(50) { b.see(0.2f) }
        repeat(5) { a.see(0.7f) }
        b.see(0.7f)
        SubjectTracking.resolveDuplicate(a, b)
        assertTrue(a.found)
        assertFalse(b.found)
    }

    @Test
    fun twoPeopleSideBySideStayTwoPlayers() {
        val a = Subject(0)
        val b = Subject(1)
        a.see(0.6f)
        b.see(0.5f)
        SubjectTracking.resolveDuplicate(a, b)
        assertTrue(a.found && b.found)
    }
}
