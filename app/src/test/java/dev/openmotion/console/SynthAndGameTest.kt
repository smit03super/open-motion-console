package dev.openmotion.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SynthAndGameTest {
    @Test
    fun songLoopIsEightBarsAndAudible() {
        val bpm = 120
        val start = System.nanoTime()
        val pcm = Synth.song(bpm, 42)
        val ms = (System.nanoTime() - start) / 1e6
        assertEquals((8 * 4 * 60f / bpm * Audio.RATE).toInt(), pcm.size)
        val peak = pcm.maxOf { kotlin.math.abs(it.toInt()) }
        assertTrue("peak $peak", peak in 3000..32767)
        assertTrue("synthesis took $ms ms", ms < 5000)
    }

    @Test
    fun everyEffectRenders() {
        for (s in Audio.Sfx.values()) assertTrue(s.name, Synth.effect(s).isNotEmpty())
    }

    @Test
    fun comboMultiplierSteps() {
        assertEquals(1, MotionGame.multiplier(1))
        assertEquals(1, MotionGame.multiplier(8))
        assertEquals(2, MotionGame.multiplier(9))
        assertEquals(4, MotionGame.multiplier(100))
    }

    @Test
    fun segmentDistance() {
        assertEquals(1f, MotionGame.distToSegment(0f, 1f, -1f, 0f, 1f, 0f), 1e-6f)
        assertEquals(1f, MotionGame.distToSegment(2f, 0f, -1f, 0f, 1f, 0f), 1e-6f)
    }
}
