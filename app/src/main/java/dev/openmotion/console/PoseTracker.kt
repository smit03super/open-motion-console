package dev.openmotion.console

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarkerResult
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wraps MediaPipe Pose Landmarker in live-stream mode.
 * Only one frame is in flight at a time; extra camera frames are dropped instead of queued,
 * which keeps latency low on slow devices.
 */
class PoseTracker(
    context: Context,
    numPoses: Int,
    preferGpu: Boolean,
    private val smoothing: Boolean,
    private val onFrame: (PoseFrame) -> Unit,
) : Closeable {

    private class Pending(val captureNanos: Long, val submitNanos: Long, val width: Int, val height: Int, val mirror: Boolean)

    private val busy = AtomicBoolean(false)
    @Volatile private var busySinceMs = 0L
    @Volatile private var closed = false
    private var lastTimestampMs = 0L
    private val pending = ConcurrentHashMap<Long, Pending>()
    private val smoother = PlayerSmoother()

    private val landmarker: PoseLandmarker
    val delegateName: String

    init {
        var created: PoseLandmarker? = null
        var name = "CPU"
        if (preferGpu) {
            created = try {
                build(context, numPoses, Delegate.GPU)
            } catch (t: Throwable) {
                AppLog.w("GPU delegate unavailable, using CPU", t)
                null
            }
            if (created != null) name = "GPU"
        }
        landmarker = created ?: build(context, numPoses, Delegate.CPU)
        delegateName = name
        AppLog.i("Pose tracker ready: delegate=$name, numPoses=$numPoses, smoothing=$smoothing")
    }

    private fun build(context: Context, numPoses: Int, delegate: Delegate): PoseLandmarker {
        val base = BaseOptions.builder()
            .setModelAssetPath(MODEL_ASSET)
            .setDelegate(delegate)
            .build()
        val options = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumPoses(numPoses)
            .setMinPoseDetectionConfidence(0.5f)
            // Lower presence/tracking thresholds keep the fast landmark tracker locked during quick
            // swipes instead of falling back to the slower full-frame detector.
            .setMinPosePresenceConfidence(0.4f)
            .setMinTrackingConfidence(0.4f)
            .setResultListener { result: PoseLandmarkerResult, _: MPImage -> onResult(result) }
            .setErrorListener { e: RuntimeException -> onError(e) }
            .build()
        return PoseLandmarker.createFromOptions(context, options)
    }

    /** True while a frame is being processed; callers should skip frame preparation then. */
    fun isBusy(): Boolean = busy.get() && SystemClock.uptimeMillis() - busySinceMs <= STALL_TIMEOUT_MS

    /**
     * Called from the camera thread. Returns false if the frame was dropped.
     * [mirror] flips landmark x so the (unmirrored) bitmap can be shown mirrored without a copy.
     */
    fun submit(bitmap: Bitmap, captureNanos: Long, mirror: Boolean): Boolean {
        if (closed) return false
        val nowMs = SystemClock.uptimeMillis()
        if (!busy.compareAndSet(false, true)) {
            if (nowMs - busySinceMs > STALL_TIMEOUT_MS) {
                AppLog.w("Inference stalled for over ${STALL_TIMEOUT_MS}ms; resetting")
                busy.set(false)
            }
            return false
        }
        busySinceMs = nowMs

        // MediaPipe requires strictly increasing timestamps.
        val ts = if (nowMs <= lastTimestampMs) lastTimestampMs + 1 else nowMs
        lastTimestampMs = ts
        if (pending.size > 8) pending.keys.filter { it < ts - 2_000 }.forEach { pending.remove(it) }
        pending[ts] = Pending(captureNanos, SystemClock.elapsedRealtimeNanos(), bitmap.width, bitmap.height, mirror)

        return try {
            landmarker.detectAsync(BitmapImageBuilder(bitmap).build(), ts)
            true
        } catch (t: Throwable) {
            pending.remove(ts)
            busy.set(false)
            if (!closed) AppLog.e("detectAsync failed", t)
            false
        }
    }

    private fun onResult(result: PoseLandmarkerResult) {
        val info = pending.remove(result.timestampMs())
        busy.set(false)
        if (closed || info == null) return

        val now = SystemClock.elapsedRealtimeNanos()
        val raw = result.landmarks().map { landmarks ->
            landmarks.map { lm -> Joint(if (info.mirror) 1f - lm.x() else lm.x(), lm.y(), lm.visibility().orElse(1f)) }
        }
        val players = smoother.update(raw, now, smoothing)
        onFrame(
            PoseFrame(
                players = players,
                imageWidth = info.width,
                imageHeight = info.height,
                inferenceMs = (now - info.submitNanos) / 1_000_000,
                latencyMs = (now - info.captureNanos) / 1_000_000,
                timestampNanos = now,
            )
        )
    }

    private fun onError(e: RuntimeException) {
        busy.set(false)
        AppLog.e("Pose inference error", e)
    }

    override fun close() {
        closed = true
        runCatching { landmarker.close() }
    }

    companion object {
        const val MODEL_ASSET = "pose_landmarker_lite.task"
        private const val STALL_TIMEOUT_MS = 1_000L
    }
}
