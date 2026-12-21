package dev.openmotion.console

import android.content.Context
import android.os.SystemClock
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

data class TrackerConfig(val model: PoseModel, val processor: Processor, val smoothing: Boolean, val maxPlayers: Int)

/**
 * MoveNet through TensorFlow Lite, run synchronously on the camera analysis thread.
 * Single-pose models track by re-cropping around the body every frame (small input, high detail);
 * the multipose model runs on the whole frame. The interpreter is built lazily on the first
 * [process] call so a GPU delegate lives on the thread that uses it. Not thread-safe.
 */
class MoveNetTracker(private val context: Context, val config: TrackerConfig) : Closeable {

    private var interpreter: Interpreter? = null
    private var gpuDelegate: GpuDelegate? = null
    private var closed = false

    /** Human-readable processor, e.g. "CPU x4" or "GPU"; valid after the first [process]. */
    @Volatile var processorLabel = "-"
        private set

    private val model = config.model
    private val input = ByteBuffer.allocateDirect(model.inW * model.inH * 3).order(ByteOrder.nativeOrder())
    private val rgb = ByteArray(model.inW * model.inH * 3)
    private val outFloats = FloatArray(if (model.multi) MULTI_PERSONS * MULTI_STRIDE else MoveNetKeypoints.COUNT * 3)
    private val output = ByteBuffer.allocateDirect(outFloats.size * 4).order(ByteOrder.nativeOrder())
    private var scratch = ByteArray(0)
    private val smoother = PlayerSmoother()
    private val kp = FloatArray(MoveNetKeypoints.COUNT * 3)
    private var crop: CropRegion? = null

    /** Runs one frame and returns the tracked players. Throws if the model cannot be loaded or run. */
    fun process(frame: RgbaFrame, captureNanos: Long, mirror: Boolean): PoseFrame {
        check(!closed) { "tracker closed" }
        val interp = interpreter ?: createInterpreter().also { interpreter = it }
        val start = SystemClock.elapsedRealtimeNanos()

        val size = frame.rowStride * (frame.height - 1) + frame.width * 4
        if (scratch.size < size) scratch = ByteArray(size)
        frame.buffer.rewind()
        frame.buffer.get(scratch, 0, minOf(size, frame.buffer.remaining()))

        val raw = ArrayList<List<Joint>>(config.maxPlayers)
        var prepNanos = 0L
        var inferNanos = 0L

        if (model.multi) {
            val t0 = SystemClock.elapsedRealtimeNanos()
            FrameSampler.sample(scratch, frame.rowStride, frame.width, frame.height, FULL, model.inW, model.inH, rgb)
            val t1 = SystemClock.elapsedRealtimeNanos()
            invoke(interp)
            val t2 = SystemClock.elapsedRealtimeNanos()
            prepNanos = t1 - t0
            inferNanos = t2 - t1
            readMulti(raw, mirror)
        } else {
            // First sighting runs twice: once to find the body, once on a tight crop around it.
            var pass = 0
            while (pass < 2) {
                val region = crop ?: MoveNetCrop.full(frame.width, frame.height)
                val t0 = SystemClock.elapsedRealtimeNanos()
                FrameSampler.sample(scratch, frame.rowStride, frame.width, frame.height, region, model.inW, model.inH, rgb)
                val t1 = SystemClock.elapsedRealtimeNanos()
                invoke(interp)
                val t2 = SystemClock.elapsedRealtimeNanos()
                prepNanos += t1 - t0
                inferNanos += t2 - t1
                for (i in 0 until MoveNetKeypoints.COUNT) {
                    kp[i * 3] = region.yMin + region.height * outFloats[i * 3]
                    kp[i * 3 + 1] = region.xMin + region.width * outFloats[i * 3 + 1]
                    kp[i * 3 + 2] = outFloats[i * 3 + 2]
                }
                val searching = crop == null
                crop = MoveNetCrop.next(kp, frame.width, frame.height).takeIf { it != MoveNetCrop.full(frame.width, frame.height) }
                // Refine only when a body was just found; with nobody in view this stays one pass.
                if (!(searching && crop != null)) break
                pass++
            }
            if (present(kp, 0)) raw.add(MoveNetKeypoints.toJoints(kp, 0, mirror)) else crop = null
        }

        val now = SystemClock.elapsedRealtimeNanos()
        val players = smoother.update(raw, now, config.smoothing)
        return PoseFrame(
            players = players,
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
        output.rewind()
        output.asFloatBuffer().get(outFloats)
    }

    private fun readMulti(out: MutableList<List<Joint>>, mirror: Boolean) {
        val people = (0 until MULTI_PERSONS)
            .filter { outFloats[it * MULTI_STRIDE + 55] >= MULTI_MIN_SCORE }
            .sortedByDescending { outFloats[it * MULTI_STRIDE + 55] }
            .take(config.maxPlayers)
        for (p in people) {
            System.arraycopy(outFloats, p * MULTI_STRIDE, kp, 0, MoveNetKeypoints.COUNT * 3)
            if (present(kp, 0)) out.add(MoveNetKeypoints.toJoints(kp, 0, mirror))
        }
    }

    /** Enough confident keypoints to call it a person. */
    private fun present(k: FloatArray, base: Int): Boolean {
        var n = 0
        for (i in 0 until MoveNetKeypoints.COUNT) if (k[base + i * 3 + 2] >= PRESENT_SCORE) n++
        return n >= PRESENT_COUNT
    }

    // ---- Interpreter setup ----

    private fun createInterpreter(): Interpreter {
        val bytes = context.assets.open(model.asset).use { it.readBytes() }
        val buffer = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes)
        buffer.rewind()

        val wantGpu = !model.multi && config.processor != Processor.CPU
        val cached = autoChoice[model]
        if (!wantGpu || (config.processor == Processor.AUTO && cached == false)) {
            processorLabel = "CPU x$THREADS" + if (wantGpu) " (auto)" else ""
            return build(buffer, gpu = false)
        }
        if (config.processor == Processor.GPU || cached == true) {
            val gpu = runCatching { build(buffer, gpu = true) }
                .onFailure { AppLog.w("GPU delegate unavailable, using CPU", it) }
                .getOrNull()
            if (gpu != null) {
                processorLabel = if (config.processor == Processor.GPU) "GPU" else "GPU (auto)"
                return gpu
            }
            processorLabel = "CPU x$THREADS"
            return build(buffer, gpu = false)
        }

        // Auto, first time for this model: time both and keep the faster.
        val cpu = build(buffer, gpu = false)
        val gpu = runCatching { build(buffer, gpu = true) }
            .onFailure { AppLog.w("GPU delegate unavailable, using CPU", it) }
            .getOrNull()
        if (gpu == null) {
            autoChoice[model] = false
            processorLabel = "CPU x$THREADS (auto)"
            return cpu
        }
        val cpuMs = benchmark(cpu)
        val gpuMs = runCatching { benchmark(gpu) }.getOrDefault(Double.MAX_VALUE)
        AppLog.i("Auto processor for ${model.label}: CPU %.1f ms, GPU %.1f ms".format(cpuMs, gpuMs))
        val useGpu = gpuMs < cpuMs * 0.9
        autoChoice[model] = useGpu
        return if (useGpu) {
            cpu.close()
            processorLabel = "GPU (auto)"
            gpu
        } else {
            closeGpu(gpu)
            processorLabel = "CPU x$THREADS (auto)"
            cpu
        }
    }

    private fun build(buffer: ByteBuffer, gpu: Boolean): Interpreter {
        buffer.rewind()
        val options = Interpreter.Options()
        var delegate: GpuDelegate? = null
        if (gpu) {
            delegate = GpuDelegate(GpuDelegate.Options().setPrecisionLossAllowed(true))
            options.addDelegate(delegate)
        } else {
            options.setNumThreads(THREADS)
        }
        return try {
            Interpreter(buffer, options).also {
                if (model.multi) it.resizeInput(0, intArrayOf(1, model.inH, model.inW, 3))
                it.allocateTensors()
                if (delegate != null) gpuDelegate = delegate
            }
        } catch (t: Throwable) {
            delegate?.close()
            throw t
        }
    }

    private fun closeGpu(interp: Interpreter) {
        interp.close()
        gpuDelegate?.close()
        gpuDelegate = null
    }

    /** Median milliseconds per inference on a blank frame. */
    private fun benchmark(interp: Interpreter): Double {
        java.util.Arrays.fill(rgb, 64)
        val times = DoubleArray(BENCH_RUNS)
        repeat(BENCH_WARMUP) { runOnce(interp) }
        for (i in 0 until BENCH_RUNS) {
            val t0 = SystemClock.elapsedRealtimeNanos()
            runOnce(interp)
            times[i] = (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        }
        times.sort()
        return times[BENCH_RUNS / 2]
    }

    private fun runOnce(interp: Interpreter) {
        input.rewind()
        input.put(rgb)
        input.rewind()
        output.rewind()
        interp.run(input, output)
    }

    override fun close() {
        closed = true
        runCatching { interpreter?.close() }
        runCatching { gpuDelegate?.close() }
        interpreter = null
        gpuDelegate = null
    }

    companion object {
        private const val THREADS = 4
        private const val MULTI_PERSONS = 6
        private const val MULTI_STRIDE = 56
        private const val MULTI_MIN_SCORE = 0.25f
        private const val PRESENT_SCORE = 0.3f
        private const val PRESENT_COUNT = 5
        private const val BENCH_WARMUP = 3
        private const val BENCH_RUNS = 9
        private val FULL = CropRegion(0f, 0f, 1f, 1f)

        /** Auto-selection result per model for the life of the process. */
        private val autoChoice = HashMap<PoseModel, Boolean>()
    }
}
