package dev.openmotion.console

import android.content.Context
import android.os.SystemClock
import androidx.core.content.pm.PackageInfoCompat
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class Processor { AUTO, CPU, GPU }

enum class PoseModel(val asset: String, val inW: Int, val inH: Int, val multi: Boolean, val label: String) {
    LIGHTNING("movenet_lightning.tflite", 192, 192, false, "MoveNet Lightning"),
    THUNDER("movenet_thunder.tflite", 256, 256, false, "MoveNet Thunder"),
    MULTI("movenet_multipose.tflite", 256, 192, true, "MoveNet MultiPose"),
}

/** [generation] changes on every rebuild request, so an identical config still gets a fresh tracker. */
data class TrackerConfig(
    val model: PoseModel,
    val processor: Processor,
    val smoothing: Boolean,
    val maxPlayers: Int,
    val generation: Int,
)

/**
 * MoveNet through TensorFlow Lite, run synchronously on the camera analysis thread.
 * Single-pose models track by re-cropping around the body every frame (small input, high detail);
 * the multipose model runs on the whole frame. The interpreter is built lazily on the first
 * [process] call so a GPU delegate lives on the thread that uses it. Steady-state frames allocate
 * only the result objects. Not thread-safe.
 */
class MoveNetTracker(private val context: Context, val config: TrackerConfig) : Closeable {

    /** An interpreter plus the GPU delegate it owns, if any. */
    private class Engine(val interpreter: Interpreter, private val delegate: GpuDelegate?) : Closeable {
        override fun close() {
            runCatching { interpreter.close() }
            runCatching { delegate?.close() }
        }
    }

    private var engine: Engine? = null
    private var closed = false

    /** Human-readable processor, e.g. "CPU x3 (auto)" or "GPU"; valid after the first [process]. */
    @Volatile var processorLabel = "-"
        private set

    private val model = config.model
    private val input = ByteBuffer.allocateDirect(model.inW * model.inH * 3).order(ByteOrder.nativeOrder())
    private val rgb = ByteArray(model.inW * model.inH * 3)
    private val outFloats = FloatArray(if (model.multi) MULTI_PERSONS * MULTI_STRIDE else MoveNetKeypoints.COUNT * 3)
    private val output = ByteBuffer.allocateDirect(outFloats.size * 4).order(ByteOrder.nativeOrder())
    private val outputView = output.asFloatBuffer()
    private val sampler = FrameSampler()
    private var scratch = ByteArray(0)
    private val smoother = PlayerSmoother()
    private val kp = FloatArray(MoveNetKeypoints.COUNT * 3)
    private val order = IntArray(MULTI_PERSONS)
    /** Current body crop; null while searching (then the padded full frame is used). */
    private var crop: CropRegion? = null
    private var fullCrop = CropRegion(0f, 0f, 1f, 1f)
    private var fullW = 0
    private var fullH = 0

    /** Runs one frame and returns the tracked players. Throws if the model cannot be loaded or run. */
    fun process(frame: RgbaFrame, captureNanos: Long, mirror: Boolean): PoseFrame {
        check(!closed) { "tracker closed" }
        val interp = (engine ?: createEngine().also { engine = it }).interpreter

        val size = frame.rowStride * (frame.height - 1) + frame.width * 4
        if (scratch.size < size) scratch = ByteArray(size)
        frame.buffer.rewind()
        frame.buffer.get(scratch, 0, minOf(size, frame.buffer.remaining()))
        if (frame.width != fullW || frame.height != fullH) {
            fullW = frame.width
            fullH = frame.height
            fullCrop = MoveNetCrop.full(fullW, fullH)
            crop = null
        }

        val raw = ArrayList<List<Joint>>(config.maxPlayers)
        var prepNanos = 0L
        var inferNanos = 0L

        if (model.multi) {
            val t0 = SystemClock.elapsedRealtimeNanos()
            sampler.sample(scratch, frame.rowStride, frame.width, frame.height, WHOLE_FRAME, model.inW, model.inH, rgb)
            val t1 = SystemClock.elapsedRealtimeNanos()
            invoke(interp)
            prepNanos = t1 - t0
            inferNanos = SystemClock.elapsedRealtimeNanos() - t1
            readMulti(raw, mirror)
        } else {
            // First sighting runs twice: once to find the body, once on a tight crop around it.
            // With nobody in view it stays one pass.
            for (pass in 0 until 2) {
                val searching = crop == null
                val region = crop ?: fullCrop
                val t0 = SystemClock.elapsedRealtimeNanos()
                sampler.sample(scratch, frame.rowStride, frame.width, frame.height, region, model.inW, model.inH, rgb)
                val t1 = SystemClock.elapsedRealtimeNanos()
                invoke(interp)
                prepNanos += t1 - t0
                inferNanos += SystemClock.elapsedRealtimeNanos() - t1
                for (i in 0 until MoveNetKeypoints.COUNT) {
                    kp[i * 3] = region.yMin + region.height * outFloats[i * 3]
                    kp[i * 3 + 1] = region.xMin + region.width * outFloats[i * 3 + 1]
                    kp[i * 3 + 2] = outFloats[i * 3 + 2]
                }
                crop = MoveNetCrop.next(kp, frame.width, frame.height).takeIf { it != fullCrop }
                if (!searching || crop == null) break
            }
            if (present(kp)) raw.add(MoveNetKeypoints.toJoints(kp, 0, mirror)) else crop = null
        }

        val now = SystemClock.elapsedRealtimeNanos()
        return PoseFrame(
            players = smoother.update(raw, now, config.smoothing),
            imageWidth = frame.width,
            imageHeight = frame.height,
            inferenceMs = inferNanos / 1_000_000,
            latencyMs = (now - captureNanos) / 1_000_000,
            timestampNanos = now,
            prepMs = prepNanos / 1_000_000,
        )
    }

    private fun invoke(interp: Interpreter) {
        input.rewind()
        input.put(rgb)
        input.rewind()
        output.rewind()
        interp.run(input, output)
        outputView.rewind()
        outputView.get(outFloats)
    }

    /** Highest-scoring people first, up to the player limit; no collection allocations. */
    private fun readMulti(out: MutableList<List<Joint>>, mirror: Boolean) {
        var n = 0
        for (p in 0 until MULTI_PERSONS) {
            val score = outFloats[p * MULTI_STRIDE + MULTI_SCORE]
            if (score < MULTI_MIN_SCORE) continue
            var i = n++
            while (i > 0 && outFloats[order[i - 1] * MULTI_STRIDE + MULTI_SCORE] < score) {
                order[i] = order[i - 1]
                i--
            }
            order[i] = p
        }
        for (k in 0 until minOf(n, config.maxPlayers)) {
            System.arraycopy(outFloats, order[k] * MULTI_STRIDE, kp, 0, MoveNetKeypoints.COUNT * 3)
            if (present(kp)) out.add(MoveNetKeypoints.toJoints(kp, 0, mirror))
        }
    }

    /** Enough confident keypoints to call it a person. */
    private fun present(k: FloatArray): Boolean {
        var n = 0
        for (i in 0 until MoveNetKeypoints.COUNT) if (k[i * 3 + 2] >= PRESENT_SCORE) n++
        return n >= PRESENT_COUNT
    }

    // ---- Engine setup and tuning ----

    private fun createEngine(): Engine {
        val bytes = context.assets.open(model.asset).use { it.readBytes() }
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes)
        val tuning = TrackerTuning.load(context, model) ?: tune(buffer).also { TrackerTuning.save(context, model, it) }
        val auto = if (config.processor == Processor.AUTO) " (auto)" else ""

        val wantGpu = !model.multi && when (config.processor) {
            Processor.CPU -> false
            Processor.GPU -> true
            Processor.AUTO -> tuning.gpuWins
        }
        if (wantGpu) {
            val gpu = runCatching { build(buffer, gpu = true, threads = 1) }
                .onFailure { AppLog.w("GPU delegate unavailable, using CPU", it) }
                .getOrNull()
            if (gpu != null) {
                processorLabel = "GPU$auto"
                return gpu
            }
        }
        processorLabel = "CPU x${tuning.cpuThreads}$auto"
        return build(buffer, gpu = false, threads = tuning.cpuThreads)
    }

    /** Times CPU at each thread count and the GPU once, on a blank frame. Runs once per model and app version. */
    private fun tune(buffer: ByteBuffer): TrackerTuning {
        var bestThreads = THREAD_CHOICES.last()
        var bestCpu = Double.MAX_VALUE
        val report = StringBuilder("Tuning ${model.label}:")
        for (t in THREAD_CHOICES) {
            val ms = build(buffer, gpu = false, threads = t).use { benchmark(it.interpreter) }
            report.append(" CPU x$t %.1f ms".format(ms))
            if (ms < bestCpu) {
                bestCpu = ms
                bestThreads = t
            }
        }
        var gpuWins = false
        if (!model.multi) {
            val gpuMs = runCatching { build(buffer, gpu = true, threads = 1).use { benchmark(it.interpreter) } }
                .onFailure { AppLog.w("GPU benchmark failed", it) }
                .getOrDefault(Double.MAX_VALUE)
            if (gpuMs < Double.MAX_VALUE) report.append(", GPU %.1f ms".format(gpuMs)) else report.append(", GPU unavailable")
            gpuWins = gpuMs < bestCpu * GPU_MARGIN
        }
        AppLog.i(report.append(" -> ").append(if (gpuWins) "GPU" else "CPU x$bestThreads").toString())
        return TrackerTuning(bestThreads, gpuWins)
    }

    private fun build(buffer: ByteBuffer, gpu: Boolean, threads: Int): Engine {
        buffer.rewind()
        val options = Interpreter.Options()
        val delegate = if (gpu) GpuDelegate(GpuDelegate.Options().setPrecisionLossAllowed(true)) else null
        if (delegate != null) options.addDelegate(delegate) else options.setNumThreads(threads)
        val interpreter = try {
            Interpreter(buffer, options).also {
                if (model.multi) it.resizeInput(0, intArrayOf(1, model.inH, model.inW, 3))
                it.allocateTensors()
            }
        } catch (t: Throwable) {
            delegate?.close()
            throw t
        }
        return Engine(interpreter, delegate)
    }

    /** Median milliseconds per inference on a blank frame. */
    private fun benchmark(interp: Interpreter): Double {
        java.util.Arrays.fill(rgb, 64)
        repeat(BENCH_WARMUP) { invoke(interp) }
        val times = DoubleArray(BENCH_RUNS)
        for (i in 0 until BENCH_RUNS) {
            val t0 = SystemClock.elapsedRealtimeNanos()
            invoke(interp)
            times[i] = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        }
        times.sort()
        return times[BENCH_RUNS / 2]
    }

    override fun close() {
        closed = true
        engine?.close()
        engine = null
    }

    companion object {
        private val THREAD_CHOICES = intArrayOf(2, 3, 4)
        /** GPU must beat the best CPU setting by 10% to be chosen (it also adds readback jitter). */
        private const val GPU_MARGIN = 0.9
        private const val MULTI_PERSONS = 6
        private const val MULTI_STRIDE = 56
        private const val MULTI_SCORE = 55
        private const val MULTI_MIN_SCORE = 0.25f
        private const val PRESENT_SCORE = 0.3f
        private const val PRESENT_COUNT = 5
        private const val BENCH_WARMUP = 3
        private const val BENCH_RUNS = 9
        private val WHOLE_FRAME = CropRegion(0f, 0f, 1f, 1f)
    }
}

/** Fastest settings measured on this device for one model; persisted per app version. */
data class TrackerTuning(val cpuThreads: Int, val gpuWins: Boolean) {
    companion object {
        private const val PREFS = "tracker_tuning"

        private fun key(context: Context, model: PoseModel): String {
            val info = runCatching {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }.getOrNull()
            val version = info?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 0L
            return "${model.name}_v$version"
        }

        fun load(context: Context, model: PoseModel): TrackerTuning? {
            val value = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(key(context, model), null)
                ?: return null
            val parts = value.split(',')
            val threads = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val gpu = parts.getOrNull(1)?.toBooleanStrictOrNull() ?: return null
            return TrackerTuning(threads.coerceIn(1, 8), gpu)
        }

        fun save(context: Context, model: PoseModel, tuning: TrackerTuning) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(key(context, model), "${tuning.cpuThreads},${tuning.gpuWins}")
                .apply()
        }

        /** Forgets all measurements (e.g. from the menu), so the next start re-tunes. */
        fun clear(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }
    }
}
