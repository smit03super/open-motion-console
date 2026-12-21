package dev.openmotion.console

import android.content.Context
import android.os.Process
import android.os.SystemClock
import androidx.core.content.pm.PackageInfoCompat
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.gpu.GpuDelegateFactory
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

enum class Processor { AUTO, CPU, GPU }

enum class PoseModel(val asset: String, val inW: Int, val inH: Int, val label: String) {
    LIGHTNING("movenet_lightning.tflite", 192, 192, "MoveNet Lightning"),
    THUNDER("movenet_thunder.tflite", 256, 256, "MoveNet Thunder"),
}

/** [generation] changes on every rebuild request, so an identical config still gets a fresh tracker. */
data class TrackerConfig(
    val model: PoseModel,
    val processor: Processor,
    val smoothing: Boolean,
    val generation: Int,
)

/**
 * MoveNet single-pose through TensorFlow Lite, called synchronously on the camera analysis thread.
 *
 * Each player has a [Subject] with its own body crop, re-centered every frame, and a fixed slot
 * (see [SubjectTracking] for how two people are kept apart). Two players cost two inferences of the
 * small model. A second engine on its own thread runs one of them at the same time when a benchmark
 * on this device shows that beats running both back to back.
 *
 * The primary engine is built lazily on the first [process] call so a GPU delegate lives on the
 * thread that uses it. Not thread-safe, except for [players].
 */
class MoveNetTracker(private val context: Context, val config: TrackerConfig) : Closeable {

    private val model = config.model
    private val pixels = PixelFrame()
    private val subjects = Array(MAX_PLAYERS) { Subject(it) }
    private val smoother = PlayerSmoother(MAX_PLAYERS)
    private val modelBuffer: ByteBuffer by lazy {
        val bytes = context.assets.open(model.asset).use { it.readBytes() }
        ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes)
    }
    private var primary: Engine? = null
    private var primaryLabel = "-"
    private var dual: DualEngine? = null
    private var closed = false

    /** How many people to track (1 or 2). May be set from any thread; applies from the next frame. */
    @Volatile var players = 1
        set(value) { field = value.coerceIn(1, MAX_PLAYERS) }

    /** Human-readable processor, e.g. "CPU x3 (auto)" or "GPU + CPU x2"; valid after the first [process]. */
    @Volatile var processorLabel = "-"
        private set

    /** Runs one frame and returns the tracked players. Throws if the model cannot be loaded or run. */
    fun process(frame: RgbaFrame, captureNanos: Long, mirror: Boolean): PoseFrame {
        check(!closed) { "tracker closed" }
        val engine = primary ?: createPrimary().also { primary = it }
        if (pixels.load(frame)) subjects.forEach { it.lose() }

        val started = SystemClock.elapsedRealtimeNanos()
        val count = players
        if (count == 1) trackOne(engine) else trackTwo(engine)
        for (i in count until MAX_PLAYERS) subjects[i].lose()

        val now = SystemClock.elapsedRealtimeNanos()
        val out = ArrayList<PlayerPose>(count)
        for (i in 0 until count) {
            val s = subjects[i]
            if (!s.found) continue
            val joints = MoveNetKeypoints.toJoints(s.kp, 0, mirror)
            out.add(if (config.smoothing) smoother.update(i, joints, captureNanos, now) else PlayerPose(i, joints))
        }
        return PoseFrame(
            players = out,
            imageWidth = frame.width,
            imageHeight = frame.height,
            inferenceMs = (now - started) / 1_000_000,
            latencyMs = (now - captureNanos) / 1_000_000,
            timestampNanos = now,
            captureNanos = captureNanos,
        )
    }

    /** First sighting runs twice: once to find the body, once on a tight crop. Nobody in view stays one pass. */
    private fun trackOne(engine: Engine) {
        processorLabel = primaryLabel
        val s = subjects[0]
        val searching = s.crop == null
        engine.run(pixels, s.crop ?: pixels.full, s.kp)
        s.accept(pixels.width, pixels.height)
        if (searching && s.crop != null) {
            engine.run(pixels, s.crop ?: pixels.full, s.kp)
            s.accept(pixels.width, pixels.height)
        }
    }

    private fun trackTwo(engine: Engine) {
        val a = subjects[0]
        val b = subjects[1]
        val regionA = a.crop ?: SubjectTracking.searchRegion(a, b, pixels.width, pixels.height)
        val regionB = b.crop ?: SubjectTracking.searchRegion(b, a, pixels.width, pixels.height)
        val pair = dual ?: DualEngine(engine).also { dual = it }
        pair.run(regionA, a.kp, regionB, b.kp)
        processorLabel = pair.label
        a.accept(pixels.width, pixels.height)
        b.accept(pixels.width, pixels.height)
        SubjectTracking.resolveDuplicate(a, b)
    }

    // ---- Two at once ----

    /** Runs two inferences per frame: in parallel on a second engine if that measured faster, else in turn. */
    private inner class DualEngine(private val first: Engine) : Closeable {
        private val worker: ExecutorService = Executors.newSingleThreadExecutor { r ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
                r.run()
            }, "pose-second")
        }
        private var pending: Future<Engine>? = null
        private var second: Engine? = null
        private val key = "${model.name}_dual_$primaryLabel"
        var label = "$primaryLabel x2 in turn"
            private set

        init {
            // Until the second engine is ready, both players share the first one.
            if (TrackerTuning.loadFlag(context, key) != false) {
                pending = worker.submit<Engine> { build(gpu = false, threads = SECOND_THREADS) }
            }
        }

        fun run(regionA: CropRegion, kpA: FloatArray, regionB: CropRegion, kpB: FloatArray) {
            pending?.takeIf { it.isDone }?.let { adopt(it) }
            val other = second
            if (other == null) {
                first.run(pixels, regionA, kpA)
                first.run(pixels, regionB, kpB)
            } else {
                parallel(other, { first.run(pixels, regionA, kpA) }, { other.run(pixels, regionB, kpB) })
            }
        }

        /** Second engine finished loading: keep it only if running both at once is really faster here. */
        private fun adopt(ready: Future<Engine>) {
            pending = null
            val engine = runCatching { ready.get() }
                .onFailure { AppLog.w("Second pose engine unavailable; players share one", it) }
                .getOrNull() ?: return
            val wins = TrackerTuning.loadFlag(context, key) ?: run {
                val inTurn = median { first.invokeBlank(); first.invokeBlank() }
                val together = median { parallel(engine, { first.invokeBlank() }, { engine.invokeBlank() }) }
                AppLog.i("Two players: in turn %.1f ms, together %.1f ms".format(inTurn, together))
                (together < inTurn).also { TrackerTuning.saveFlag(context, key, it) }
            }
            if (wins) {
                second = engine
                label = "$primaryLabel + CPU x$SECOND_THREADS"
            } else {
                worker.execute { engine.close() }
            }
        }

        private fun parallel(other: Engine, mine: () -> Unit, theirs: () -> Unit) {
            val job = worker.submit(theirs)
            try {
                mine()
            } finally {
                // Always wait: the worker reads the shared pixels.
                try {
                    job.get()
                } catch (e: ExecutionException) {
                    AppLog.e("Second pose engine failed; players share one from now on", e.cause ?: e)
                    second = null
                    label = "$primaryLabel x2 in turn"
                    worker.execute { other.close() }
                }
            }
        }

        override fun close() {
            val loading = pending
            val engine = second
            worker.execute {
                engine?.close()
                if (loading != null) runCatching { loading.get().close() }
            }
            worker.shutdown()
        }
    }

    // ---- Engine setup and tuning ----

    private fun createPrimary(): Engine {
        val tuning = TrackerTuning.load(context, model) ?: tune().also { TrackerTuning.save(context, model, it) }
        val auto = if (config.processor == Processor.AUTO) " (auto)" else ""
        val wantGpu = when (config.processor) {
            Processor.CPU -> false
            Processor.GPU -> true
            Processor.AUTO -> tuning.gpuWins
        }
        if (wantGpu) {
            val gpu = runCatching { build(gpu = true, threads = 1) }
                .onFailure { AppLog.w("GPU delegate unavailable, using CPU", it) }
                .getOrNull()
            if (gpu != null) {
                primaryLabel = "GPU$auto"
                return gpu
            }
        }
        primaryLabel = "CPU x${tuning.cpuThreads}$auto"
        return build(gpu = false, threads = tuning.cpuThreads)
    }

    /** Times CPU at each thread count and the GPU once, on a blank frame. Runs once per model and app version. */
    private fun tune(): TrackerTuning {
        var bestThreads = THREAD_CHOICES.last()
        var bestCpu = Double.MAX_VALUE
        val report = StringBuilder("Tuning ${model.label}:")
        for (t in THREAD_CHOICES) {
            val ms = build(gpu = false, threads = t).use { e -> median { e.invokeBlank() } }
            report.append(" CPU x$t %.1f ms".format(ms))
            if (ms < bestCpu) {
                bestCpu = ms
                bestThreads = t
            }
        }
        val gpuMs = runCatching { build(gpu = true, threads = 1).use { e -> median { e.invokeBlank() } } }
            .onFailure { AppLog.w("GPU benchmark failed", it) }
            .getOrDefault(Double.MAX_VALUE)
        if (gpuMs < Double.MAX_VALUE) report.append(", GPU %.1f ms".format(gpuMs)) else report.append(", GPU unavailable")
        val gpuWins = gpuMs < bestCpu * GPU_MARGIN
        AppLog.i(report.append(" -> ").append(if (gpuWins) "GPU" else "CPU x$bestThreads").toString())
        return TrackerTuning(bestThreads, gpuWins)
    }

    private fun build(gpu: Boolean, threads: Int): Engine {
        val options = Interpreter.Options()
        val delegate = if (gpu) GpuDelegate(gpuOptions()) else null
        if (delegate != null) options.addDelegate(delegate) else options.setNumThreads(threads)
        val interpreter = try {
            Interpreter(modelBuffer.duplicate().order(ByteOrder.nativeOrder()).apply { rewind() }, options)
                .also { it.allocateTensors() }
        } catch (t: Throwable) {
            delegate?.close()
            throw t
        }
        return Engine(interpreter, delegate, model)
    }

    /** Tuned for the same model run every frame; compiled GPU programs are kept on disk for fast starts. */
    private fun gpuOptions(): GpuDelegateFactory.Options = GpuDelegateFactory.Options().apply {
        setPrecisionLossAllowed(true)
        setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED)
        setSerializationParams(context.codeCacheDir.absolutePath, "${model.name}_${TrackerTuning.appVersion(context)}")
    }

    /** Median milliseconds of [run] after a warm-up. */
    private inline fun median(run: () -> Unit): Double {
        repeat(BENCH_WARMUP) { run() }
        val times = DoubleArray(BENCH_RUNS) {
            val t0 = SystemClock.elapsedRealtimeNanos()
            run()
            (SystemClock.elapsedRealtimeNanos() - t0) / 1e6
        }
        times.sort()
        return times[BENCH_RUNS / 2]
    }

    override fun close() {
        closed = true
        dual?.close()
        dual = null
        primary?.close()
        primary = null
    }

    companion object {
        const val MAX_PLAYERS = 2
        private val THREAD_CHOICES = intArrayOf(2, 3, 4)
        /** Leaves two of the fast cores for the first engine's driver, the camera and drawing. */
        private const val SECOND_THREADS = 2
        /** GPU must beat the best CPU setting by 10% to be chosen (it also adds readback jitter). */
        private const val GPU_MARGIN = 0.9
        private const val BENCH_WARMUP = 3
        private const val BENCH_RUNS = 9
    }
}

/** An on-heap copy of the current camera frame, shared read-only by the engines. */
private class PixelFrame {
    var data = ByteArray(0)
        private set
    var stride = 0
        private set
    var width = 0
        private set
    var height = 0
        private set
    /** The whole image padded to a square. */
    var full = CropRegion(0f, 0f, 1f, 1f)
        private set

    /** Copies [frame]; true if the image size changed. */
    fun load(frame: RgbaFrame): Boolean {
        val size = frame.rowStride * (frame.height - 1) + frame.width * 4
        if (data.size < size) data = ByteArray(size)
        frame.buffer.rewind()
        frame.buffer.get(data, 0, minOf(size, frame.buffer.remaining()))
        stride = frame.rowStride
        if (frame.width == width && frame.height == height) return false
        width = frame.width
        height = frame.height
        full = MoveNetCrop.full(width, height)
        return true
    }
}

/** An interpreter with its own buffers and the GPU delegate it owns, if any. One thread at a time. */
private class Engine(
    private val interpreter: Interpreter,
    private val delegate: GpuDelegate?,
    private val model: PoseModel,
) : Closeable {
    private val rgb = ByteArray(model.inW * model.inH * 3)
    private val input = ByteBuffer.allocateDirect(rgb.size).order(ByteOrder.nativeOrder())
    private val raw = FloatArray(MoveNetKeypoints.COUNT * 3)
    private val output = ByteBuffer.allocateDirect(raw.size * 4).order(ByteOrder.nativeOrder())
    private val outputView = output.asFloatBuffer()
    private val sampler = FrameSampler()

    /** Finds one body in [region]; [kp] receives 17 x (y, x, score), normalized to the full image. */
    fun run(frame: PixelFrame, region: CropRegion, kp: FloatArray) {
        sampler.sample(frame.data, frame.stride, frame.width, frame.height, region, model.inW, model.inH, rgb)
        invoke()
        for (i in 0 until MoveNetKeypoints.COUNT) {
            kp[i * 3] = region.yMin + region.height * raw[i * 3]
            kp[i * 3 + 1] = region.xMin + region.width * raw[i * 3 + 1]
            kp[i * 3 + 2] = raw[i * 3 + 2]
        }
    }

    fun invokeBlank() {
        rgb.fill(64)
        invoke()
    }

    private fun invoke() {
        input.rewind()
        input.put(rgb)
        input.rewind()
        output.rewind()
        interpreter.run(input, output)
        outputView.rewind()
        outputView.get(raw)
    }

    override fun close() {
        runCatching { interpreter.close() }
        runCatching { delegate?.close() }
    }
}

/** Fastest settings measured on this device for one model; persisted per app version. */
data class TrackerTuning(val cpuThreads: Int, val gpuWins: Boolean) {
    companion object {
        private const val PREFS = "tracker_tuning"

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun appVersion(context: Context): Long =
            runCatching { PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0)) }
                .getOrDefault(0L)

        private fun key(context: Context, name: String) = "${name}_v${appVersion(context)}"

        fun load(context: Context, model: PoseModel): TrackerTuning? {
            val parts = prefs(context).getString(key(context, model.name), null)?.split(',') ?: return null
            val threads = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val gpu = parts.getOrNull(1)?.toBooleanStrictOrNull() ?: return null
            return TrackerTuning(threads.coerceIn(1, 8), gpu)
        }

        fun save(context: Context, model: PoseModel, tuning: TrackerTuning) {
            prefs(context).edit().putString(key(context, model.name), "${tuning.cpuThreads},${tuning.gpuWins}").apply()
        }

        /** A stored yes/no measurement, or null if it was never taken on this version. */
        fun loadFlag(context: Context, name: String): Boolean? =
            prefs(context).getString(key(context, name), null)?.toBooleanStrictOrNull()

        fun saveFlag(context: Context, name: String, value: Boolean) {
            prefs(context).edit().putString(key(context, name), value.toString()).apply()
        }

        /** Forgets all measurements (e.g. from the menu), so the next start re-tunes. */
        fun clear(context: Context) {
            prefs(context).edit().clear().apply()
        }
    }
}
