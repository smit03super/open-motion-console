package dev.openmotion.console

import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Process
import android.os.SystemClock
import android.util.Range
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.atan

/**
 * Picks the widest-angle camera for the requested side (ultrawide when the OS exposes it),
 * and delivers upright, mirrored-for-front RGBA bitmaps at ~640x480.
 */
class CameraController(
    private val activity: ComponentActivity,
    /** [mirror] is true for the front camera: the bitmap is NOT flipped, landmarks/display must be. */
    private val onFrame: (bitmap: Bitmap, captureNanos: Long, mirror: Boolean) -> Unit,
    /** Checked before any pixel work; return true to drop the frame (consumer is still busy). */
    private val skipFrame: () -> Boolean,
) {
    data class CameraDesc(val id: String, val facing: CameraFacing, val horizontalFovDeg: Float) {
        override fun toString(): String = String.format(
            Locale.US, "%s camera %s, %.0f° FOV",
            if (facing == CameraFacing.FRONT) "Front" else "Back", id, horizontalFovDeg,
        )
    }

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            r.run()
        }, "camera-analysis")
    }
    private val buffers = arrayOfNulls<Bitmap>(BUFFER_COUNT)
    private var nextBuffer = 0
    @Volatile private var mirror = false
    @Volatile var active: CameraDesc? = null
        private set

    fun start(requested: CameraFacing, onError: (Throwable) -> Unit) {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                bind(future.get(), requested)
            } catch (t: Throwable) {
                AppLog.e("Camera start failed", t)
                onError(t)
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bind(provider: ProcessCameraProvider, requested: CameraFacing) {
        provider.unbindAll()

        val all = provider.availableCameraInfos.map { describe(it) }
        all.forEach { AppLog.i("Found $it") }
        val chosen = all.filter { it.facing == requested }.maxByOrNull { it.horizontalFovDeg }
            ?: all.maxByOrNull { it.horizontalFovDeg }
            ?: throw IllegalStateException("No cameras available")

        val selector = CameraSelector.Builder()
            .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == chosen.id } }
            .build()

        val analysisBuilder = ImageAnalysis.Builder()
        fpsRangeFor(provider, chosen.id)?.let { range ->
            Camera2Interop.Extender(analysisBuilder)
                .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            AppLog.i("Requesting camera fps range $range")
        }
        val analysis = analysisBuilder
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(640, 480),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER,
                        )
                    )
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()

        mirror = chosen.facing == CameraFacing.FRONT
        analysis.setAnalyzer(executor) { proxy -> handle(proxy) }
        provider.bindToLifecycle(activity, selector, analysis)
        active = chosen
        AppLog.i("Using $chosen")
    }

    /** Highest fixed-or-steady range with a floor of 30 fps: shorter exposures, fresher frames. */
    @OptIn(ExperimentalCamera2Interop::class)
    private fun fpsRangeFor(provider: ProcessCameraProvider, id: String): Range<Int>? {
        val info = provider.availableCameraInfos.firstOrNull { Camera2CameraInfo.from(it).cameraId == id } ?: return null
        val ranges = Camera2CameraInfo.from(info)
            .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return null
        return ranges.filter { it.lower >= 30 }.maxWithOrNull(compareBy<Range<Int>>({ it.upper }, { it.lower }))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun describe(info: CameraInfo): CameraDesc {
        val c2 = Camera2CameraInfo.from(info)
        val lensFacing = c2.getCameraCharacteristic(CameraCharacteristics.LENS_FACING)
        val facing = if (lensFacing == CameraCharacteristics.LENS_FACING_FRONT) CameraFacing.FRONT else CameraFacing.BACK
        val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull()
        val sensor = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val fov = if (focal != null && focal > 0f && sensor != null) {
            Math.toDegrees(2.0 * atan(sensor.width / (2.0 * focal))).toFloat()
        } else {
            0f
        }
        return CameraDesc(c2.cameraId, facing, fov)
    }

    private fun handle(proxy: ImageProxy) {
        val captureNanos = SystemClock.elapsedRealtimeNanos()
        try {
            if (skipFrame()) return
            onFrame(toUpright(proxy), captureNanos, mirror)
        } catch (t: Throwable) {
            AppLog.e("Frame conversion failed", t)
        } finally {
            proxy.close()
        }
    }

    /** Copies into a reused buffer when possible; only rotated frames allocate. */
    private fun toUpright(proxy: ImageProxy): Bitmap {
        val rotation = proxy.imageInfo.rotationDegrees
        val plane = proxy.planes[0]
        if (rotation == 0 && plane.pixelStride == 4 && plane.rowStride == proxy.width * 4) {
            val slot = nextBuffer
            nextBuffer = (nextBuffer + 1) % BUFFER_COUNT
            var bmp = buffers[slot]
            if (bmp == null || bmp.width != proxy.width || bmp.height != proxy.height) {
                bmp = Bitmap.createBitmap(proxy.width, proxy.height, Bitmap.Config.ARGB_8888)
                buffers[slot] = bmp
            }
            plane.buffer.rewind()
            bmp.copyPixelsFromBuffer(plane.buffer)
            return bmp
        }
        val src = proxy.toBitmap()
        if (rotation == 0) return src
        val m = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, false)
    }

    fun release() {
        runCatching { ProcessCameraProvider.getInstance(activity).get().unbindAll() }
        executor.shutdown()
    }

    private companion object {
        /** In flight with the tracker, shown by the renderer, and the one being written. */
        const val BUFFER_COUNT = 3
    }
}
