package dev.openmotion.console

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.pow

class HardwareTuningTest {
    /** A sensor with its own automatic exposure, running [control] at 30 fps. [light] is scene brightness. */
    private class FakeCamera(var light: Double, val obeys: Boolean = true, maxIso: Int = 3200, val mains50: Boolean = false) {
        val control = MotionExposure(SensorLimits(100_000L, 200_000_000L, 50, maxIso))
        val commands = ArrayList<MotionExposure.Command>()
        var exposure = 33_000_000L
        var iso = 400.0
        var luma = 0f
        private var now = 1L

        private fun level(e: Long, i: Double) = (255 * (light * e / 1e6 * i / 40_000).pow(1 / 2.2)).coerceIn(0.0, 255.0).toFloat()

        fun run(seconds: Int) = repeat(seconds * 30) {
            now += 33_333_333L
            val m = commands.lastOrNull() as? MotionExposure.Command.Manual
            if (m != null && obeys) {
                exposure = m.exposureNanos
                iso = m.iso.toDouble()
            } else {
                // Longest exposure first, then gain, aiming for mid grey.
                val need = (110 / 255.0).pow(2.2) * 40_000 / light
                exposure = (need / 50 * 1e6).toLong().coerceIn(100_000L, 33_000_000L)
                iso = (need / (exposure / 1e6)).coerceIn(50.0, 6400.0)
            }
            luma = level(exposure, iso)
            control.onResult(exposure, iso.toFloat(), settled = m == null, mains50 = mains50)
            control.onFrame(luma, now)?.let { commands += it }
        }
    }

    @Test
    fun livingRoomGetsAShortExposureAtTheSameBrightness() {
        val cam = FakeCamera(light = 0.5)
        cam.run(1)
        val before = cam.luma
        cam.run(5)
        assertEquals(8_333_333L, cam.exposure)
        assertEquals(before, cam.luma, before * 0.15f)
        assertEquals("steady light needs no further changes", 1, cam.commands.size)
    }

    @Test
    fun avoidsBandsUnderFiftyHertzLamps() {
        val cam = FakeCamera(light = 0.5, mains50 = true)
        cam.run(5)
        assertEquals(10_000_000L, cam.exposure)
    }

    @Test
    fun cameraIsOverruledOnlyWhereMainsIsAlwaysSixtyHertz() {
        assertFalse(Mains.is50Hz(cameraSays50 = true, country = "CA"))
        assertTrue(Mains.is50Hz(cameraSays50 = true, country = "GB"))
        // Japan has both.
        assertTrue(Mains.is50Hz(cameraSays50 = true, country = "JP"))
        assertTrue(Mains.is50Hz(cameraSays50 = true, country = null))
        assertFalse(Mains.is50Hz(cameraSays50 = false, country = "GB"))
    }

    @Test
    fun dimmerRoomsUseALongerExposureAndDarkOnesStayAutomatic() {
        val dim = FakeCamera(light = 0.5, maxIso = 800)
        dim.run(5)
        assertEquals(16_666_666L, dim.exposure)
        val dark = FakeCamera(light = 0.05, maxIso = 800)
        dark.run(5)
        assertTrue(dark.commands.isEmpty())
    }

    @Test
    fun brightLightIsLeftAlone() {
        val cam = FakeCamera(light = 20.0)
        cam.run(5)
        assertTrue(cam.commands.isEmpty())
    }

    @Test
    fun followsLightingChangesAndRecoversFromBigOnes() {
        val cam = FakeCamera(light = 0.5)
        cam.run(4)
        val wanted = cam.luma
        cam.light = 0.3
        cam.run(6)
        assertEquals(8_333_333L, cam.exposure)
        assertEquals(wanted, cam.luma, wanted * 0.2f)
        cam.light = 0.02
        cam.run(9)
        assertTrue(cam.commands.last() is MotionExposure.Command.Auto)
        cam.light = 0.5
        cam.run(15)
        assertEquals(8_333_333L, cam.exposure)
    }

    @Test
    fun givesUpOnACameraThatIgnoresTheRequest() {
        val cam = FakeCamera(light = 0.5, obeys = false)
        cam.run(90)
        assertEquals(6, cam.commands.size)
        assertTrue(cam.commands.last() is MotionExposure.Command.Auto)
    }

    @Test
    fun brightnessIsReadFromPaddedRows() {
        val stride = 64 * 4 + 32
        val buffer = ByteBuffer.allocateDirect(stride * 36)
        for (y in 0 until 36) for (x in 0 until 64) buffer.put(y * stride + x * 4 + 1, 200.toByte())
        assertEquals(200f, RgbaFrame(buffer, 64, 36, stride).meanGreen(), 0.01f)
    }

    @Test
    fun drawingShrinksOnlyWhenFramesKeepBeingMissed() {
        val scale = RenderScale()
        repeat(20) { assertFalse(scale.report(59f, 60f)) }
        // A 30 Hz TV is not a slow phone.
        repeat(20) { assertFalse(scale.report(30f, 30f)) }
        repeat(3) { assertFalse(scale.report(40f, 60f)) }
        assertFalse(scale.report(60f, 60f))
        repeat(3) { assertFalse(scale.report(40f, 60f)) }
        assertTrue(scale.report(40f, 60f))
        assertEquals(720, scale.maxHeight)
        assertFalse(scale.report(40f, 60f))
    }

    @Test
    fun fixedTwoPlayerModesIgnoreTheMeasurements() {
        for (measured in listOf(true, false, null)) {
            assertTrue(TwoPlayerMode.SPLIT.wantsSecondEngine(measured))
            assertFalse(TwoPlayerMode.SHARED.wantsSecondEngine(measured))
            assertFalse(TwoPlayerMode.ALTERNATE.wantsSecondEngine(measured))
        }
        assertTrue(TwoPlayerMode.AUTO.wantsSecondEngine(null))
        assertFalse(TwoPlayerMode.AUTO.wantsSecondEngine(false))
        for (heavy in listOf(true, false)) {
            assertEquals(heavy, TwoPlayerMode.AUTO.takeTurns(heavy))
            assertTrue(TwoPlayerMode.ALTERNATE.takeTurns(heavy))
            assertFalse(TwoPlayerMode.SHARED.takeTurns(heavy))
            assertFalse(TwoPlayerMode.SPLIT.takeTurns(heavy))
        }
        assertEquals(Processor.AUTO, TwoPlayerMode.AUTO.processor(Processor.AUTO))
        assertEquals(Processor.GPU, TwoPlayerMode.SHARED.processor(Processor.AUTO))
        assertEquals(Processor.CPU, TwoPlayerMode.SHARED.processor(Processor.CPU))
    }

    @Test
    fun gpuSetupLinesAreFoundInTheSystemLog() {
        val log = sequenceOf(
            "Created TensorFlow Lite delegate for GPU.", "Can not open OpenCL library on this device - x", "Falling back to OpenGL",
            "Initialized OpenGL-based API.", "Replacing 97 out of 297 node(s) with delegate (TfLiteGpuDelegateV2) node, yielding 3 partitions.",
            "Initialized OpenCL-based API.",
        )
        val found = TfliteLog.pick(log)
        assertEquals(4, found.size)
        assertTrue("the latest wins", "Initialized OpenCL-based API." in found)
    }
}
