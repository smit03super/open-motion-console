package dev.openmotion.console

import android.graphics.Bitmap
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureRequest
import android.os.Process
import android.os.SystemClock
import android.util.Range
import android.util.Size
import java.nio.ByteBuffer
import java.nio.ByteOrder
import androidx.activity.ComponentActivity
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.atan

/**
 * Picks the widest-angle camera for the requested side and binds two streams:
 * - Preview (720p, 16:9) straight to the screen through the GPU compositor: no CPU copies. 720p rather
 *   than 1080p leaves more GPU and memory bandwidth for pose tracking, which shares that GPU.
 * - Analysis (640x360 RGBA, 16:9, latest frame only) for pose tracking on a dedicated thread.
 * Both are bound with the preview's [ViewPort], so the camera crops them to exactly the area the
 * screen shows; each analysis frame says which part that is ([CameraFrame.visible]) and landmarks are
 * mapped to it. Without a viewport (no preview shown, or binding refused) both are 16:9 and the
 * overlay falls back to a center crop matching PreviewView's FILL_CENTER.
 */
class CameraController(
    private val activity: ComponentActivity,
    /** Runs on the analysis thread; the frame's pixels are only valid until it returns. */
    private val onFrame: (CameraFrame) -> Unit,
) {
    /**
     * One analysis frame. [mirror] is always true: the player faces the screen like a mirror, for the
     * front AND the back camera. Pixels are NOT flipped, so landmark x must be.
     */
    class CameraFrame(
        val rgba: RgbaFrame,
        val captureNanos: Long,
        val mirror: Boolean,
        /** The part of [rgba] the screen shows, image-normalized. */
        val visible: CropRegion = MoveNetTracker.FULL_VIEW,
    )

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
    @Volatile var active: CameraDesc? = null
        private set
    /** Frame-rate range the session asked for, for the HUD and logs. */
    @Volatile var fpsRange: Range<Int>? = null
        private set

    /**
     * Binds the camera. [preview] receives the display stream (null to show no camera image).
     * [onBound] runs on the main thread after binding, e.g. to mirror the preview view.
     */
    fun start(
        requested: CameraFacing,
        preview: Preview.SurfaceProvider?,
        viewPort: () -> ViewPort?,
        onBound: (CameraDesc) -> Unit,
        onError: (Throwable) -> Unit,
    ) {
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                val provider = future.get()
                val port = if (preview != null) viewPort() else null
                val desc = try {
                    bind(provider, requested, preview, port, highFps = true)
                } catch (t: Throwable) {
                    AppLog.w("Camera bind with high frame rate and viewport failed; retrying plainly", t)
                    bind(provider, requested, preview, null, highFps = false)
                }
                onBound(desc)
            } catch (t: Throwable) {
                AppLog.e("Camera start failed", t)
                onError(t)
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun bind(
        provider: ProcessCameraProvider,
        requested: CameraFacing,
        previewSurface: Preview.SurfaceProvider?,
        viewPort: ViewPort?,
        highFps: Boolean,
    ): CameraDesc {
        provider.unbindAll()

        val infos = provider.availableCameraInfos
        val all = infos.map { describe(it) }
        all.forEach { AppLog.i("Found $it") }
        val chosen = all.filter { it.facing == requested }.maxByOrNull { it.horizontalFovDeg }
            ?: all.maxByOrNull { it.horizontalFovDeg }
            ?: throw IllegalStateException("No cameras available")
        val info = infos.first { Camera2CameraInfo.from(it).cameraId == chosen.id }
        val c2 = Camera2CameraInfo.from(info)

        val selector = CameraSelector.Builder()
            .addCameraFilter { list -> list.filter { Camera2CameraInfo.from(it).cameraId == chosen.id } }
            .build()

        val ranges = c2.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        AppLog.i("Camera ${chosen.id} fps ranges: ${ranges?.joinToString() ?: "unknown"}")
        val range = if (highFps) pickFpsRange(ranges) else null

        val analysisBuilder = ImageAnalysis.Builder()
            .setResolutionSelector(selector16x9(Size(640, 360)))
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
        val previewBuilder = Preview.Builder().setResolutionSelector(selector16x9(Size(1280, 720)))
        if (range != null) {
            Camera2Interop.Extender(analysisBuilder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            Camera2Interop.Extender(previewBuilder).setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
        }
        val analysis = analysisBuilder.build()
        analysis.setAnalyzer(executor) { proxy -> handle(proxy) }

        if (previewSurface != null) {
            val preview = previewBuilder.build().also { it.setSurfaceProvider(previewSurface) }
            if (viewPort != null) {
                // Same crop for both streams: what the tracker sees is exactly what the screen shows.
                val group = UseCaseGroup.Builder().setViewPort(viewPort).addUseCase(preview).addUseCase(analysis).build()
                provider.bindToLifecycle(activity, selector, group)
            } else {
                provider.bindToLifecycle(activity, selector, preview, analysis)
            }
        } else {
            provider.bindToLifecycle(activity, selector, analysis)
        }
        fpsRange = range
        active = chosen
        AppLog.i("Using $chosen, fps range ${range ?: "default"}, viewport ${if (viewPort != null) "shared" else "none"}")
        return chosen
    }

    private fun selector16x9(size: Size) = ResolutionSelector.Builder()
        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
        .setResolutionStrategy(ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
        .build()

    /** Highest steady rate: prefer ranges whose floor is at least 30 (e.g. [60, 60] over [15, 60]). */
    private fun pickFpsRange(ranges: Array<Range<Int>>?): Range<Int>? =
        ranges?.filter { it.lower >= 30 }?.maxWithOrNull(compareBy<Range<Int>>({ it.upper }, { it.lower }))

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

    /**
     * True capture time on the elapsedRealtime clock. Sensors stamp frames with either that clock or
     * System.nanoTime() (which stops in deep sleep) and do not always say which, so the one that
     * gives a plausible age wins. Falls back to the arrival time.
     */
    private fun captureTime(sensorNanos: Long): Long {
        val now = SystemClock.elapsedRealtimeNanos()
        val realtimeAge = now - sensorNanos
        if (realtimeAge in 0..MAX_FRAME_AGE_NANOS) return sensorNanos
        val uptimeAge = System.nanoTime() - sensorNanos
        return if (uptimeAge in 0..MAX_FRAME_AGE_NANOS) now - uptimeAge else now
    }

    private fun handle(proxy: ImageProxy) {
        val captureNanos = captureTime(proxy.imageInfo.timestamp)
        try {
            val rotation = proxy.imageInfo.rotationDegrees
            val plane = proxy.planes[0]
            var visible = MoveNetTracker.FULL_VIEW
            val rgba = if (rotation == 0 && plane.pixelStride == 4) {
                val crop = proxy.cropRect
                if (crop.width() > 0 && crop.height() > 0 && (crop.width() < proxy.width || crop.height() < proxy.height)) {
                    visible = CropRegion(
                        crop.top.toFloat() / proxy.height, crop.left.toFloat() / proxy.width,
                        crop.height().toFloat() / proxy.height, crop.width().toFloat() / proxy.width,
                    )
                }
                RgbaFrame(plane.buffer, proxy.width, proxy.height, plane.rowStride)
            } else {
                // Rare path (rotated sensor): rotate once, then hand over tightly packed pixels.
                val src = proxy.toBitmap()
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                val upright = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, false)
                val packed = ByteBuffer.allocateDirect(upright.byteCount).order(ByteOrder.nativeOrder())
                upright.copyPixelsToBuffer(packed)
                RgbaFrame(packed, upright.width, upright.height, upright.width * 4)
            }
            onFrame(CameraFrame(rgba, captureNanos, mirror = true, visible = visible))
        } catch (t: Throwable) {
            AppLog.e("Frame processing failed", t)
        } finally {
            proxy.close()
        }
    }

    /** Runs [task] on the analysis thread (where trackers must be created and closed). */
    fun post(task: () -> Unit) {
        runCatching { executor.execute(task) }
    }

    fun release() {
        runCatching { ProcessCameraProvider.getInstance(activity).get().unbindAll() }
        executor.shutdown()
    }

    private companion object {
        const val MAX_FRAME_AGE_NANOS = 500_000_000L
    }
}
