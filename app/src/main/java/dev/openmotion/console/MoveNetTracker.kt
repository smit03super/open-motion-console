package dev.openmotion.console

import android.content.Context
import android.os.Process
import android.os.SystemClock
import androidx.core.content.pm.PackageInfoCompat
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Delegate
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

/**
 * [asset] is the float16 model, used on the GPU. [cpuAsset] is the int8 build of the same network:
 * on phone CPUs it runs roughly twice as fast for a small accuracy cost, which is what the second
 * player's engine needs. If the int8 file is missing or will not load, the CPU uses [asset] too.
 */
enum class PoseModel(val asset: String, val cpuAsset: String, val inW: Int, val inH: Int, val label: String) {
    LIGHTNING("movenet_lightning.tflite", "movenet_lightning_int8.tflite", 192, 192, "MoveNet Lightning"),
}

/** [generation] changes when the engines must be built and measured afresh, whatever else stays the same. */
data class TrackerConfig(
    val model: PoseModel,
    val processor: Processor,
    val smoothing: Boolean,
    /** False keeps the CPU on the float16 model. */
    val allowInt8: Boolean,
    val twoPlayerMode: TwoPlayerMode,
    val generation: Int,
)

/**
 * MoveNet single-pose through TensorFlow Lite, called synchronously on the camera analysis thread.
 *
 * Each player has a [Subject] with its own body crop, re-centered every frame, and a fixed slot
 * (see [SubjectTracking] for how two people are kept apart). Two players cost two inferences of the
 * small model. A second engine on its own CPU threads runs one of them at the same time where the
 * device can keep up, which also halves the load on the GPU that has to draw the screen. If two
 * passes per frame are still too much, players take turns frame by frame instead (see [Pace]).
 * [TwoPlayerMode] can fix any of these arrangements instead.
 *
 * The primary engine is built lazily on the first [process] call so a GPU delegate lives on the
 * thread that uses it. Not thread-safe, except for [players].
 */
class MoveNetTracker(private val context: Context, config: TrackerConfig) : Closeable {

    /** What it runs with now; see [reconfigure]. */
    var config = config
        private set

    private val model = config.model
    private val pixels = PixelFrame()
    private val subjects = Array(MAX_PLAYERS) { Subject(it) }
    private val smoother = PlayerSmoother(MAX_PLAYERS)
    private val modelBuffers = HashMap<String, ByteBuffer>()
    /** Cleared when the int8 model proves unusable on this device, so the CPU falls back to float16. */
    @Volatile private var int8Usable = config.allowInt8
    /** Cleared where the CPU runs the more accurate float16 model just as fast. */
    @Volatile private var int8Wins = true
    /** Whose keypoints this frame updated, and what to repeat for the other one. */
    private val fresh = BooleanArray(MAX_PLAYERS)
    private val lastPoses = arrayOfNulls<PlayerPose>(MAX_PLAYERS)
    private val pace = Pace()
    private var turn = 0
    private var primary: Engine? = null
    private var primaryOnGpu = false
    /** The primary engine alone, e.g. "GPU"; [primaryLabel] adds whether it was chosen automatically. */
    private var primaryKind = "-"
    private val primaryLabel get() = primaryKind + if (config.processor == Processor.AUTO) " (auto)" else ""
    private var dual: DualEngine? = null
    private var closed = false

    /** How many people to track (1 or 2). May be set from any thread; applies from the next frame. */
    @Volatile var players = 1
        set(value) { field = value.coerceIn(1, MAX_PLAYERS) }

    /** Human-readable processor, e.g. "CPU x3 (auto)" or "GPU + CPU x2"; valid after the first [process]. */
    @Volatile var processorLabel = "-"
        private set

    /**
     * Applies new settings without reloading the main model, which takes seconds on a GPU. False if they need
     * a different engine: close this tracker and make a new one then.
     */
    fun reconfigure(next: TrackerConfig): Boolean {
        if (closed || primary == null) return false
        if (next.model != config.model || next.allowInt8 != config.allowInt8 || next.generation != config.generation) return false
        val gpu = when (next.processor) {
            Processor.CPU -> false
            Processor.GPU -> true
            Processor.AUTO -> TrackerTuning.load(context, tuningKey(next))?.gpuWins ?: return false
        }
        if (gpu != primaryOnGpu) return false
        config = next
        dual?.close()
        dual = null
        pace.reset()
        return true
    }

    /**
     * Runs one frame and returns the tracked players. Throws if the model cannot be loaded or run.
     * [visible] is the part of the frame the screen shows (the camera's viewport crop); landmarks are
     * returned normalized to it, so they line up with the preview.
     */
    fun process(frame: RgbaFrame, captureNanos: Long, mirror: Boolean, visible: CropRegion = FULL_VIEW): PoseFrame {
        check(!closed) { "tracker closed" }
        val engine = primary ?: createPrimary().also { primary = it }
        if (pixels.load(frame)) subjects.forEach { it.lose() }

        val started = SystemClock.elapsedRealtimeNanos()
        val count = players
        fresh.fill(true)
        if (count == 1) trackOne(engine) else trackTwo(engine)
        for (i in count until MAX_PLAYERS) subjects[i].lose()

        val now = SystemClock.elapsedRealtimeNanos()
        val out = ArrayList<PlayerPose>(count)
        for (i in 0 until count) {
            val s = subjects[i]
            if (!s.found) continue
            val old = lastPoses[i]
            if (!fresh[i] && old != null) {
                out.add(PlayerPose(i, old.joints, fresh = false))
                continue
            }
            val joints = MoveNetKeypoints.toJoints(s.kp, 0, mirror, visible)
            val p = if (config.smoothing) smoother.update(i, joints, captureNanos, now) else PlayerPose(i, joints)
            lastPoses[i] = p
            out.add(p)
        }
        return PoseFrame(
            players = out,
            imageWidth = (frame.width * visible.width).toInt().coerceAtLeast(1),
            imageHeight = (frame.height * visible.height).toInt().coerceAtLeast(1),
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
        // Each pass sees a grey patch where the other player's torso was, so it cannot latch onto them.
        // Worked out before either pass starts: the passes may run at the same time and rewrite kp.
        val hideFromA = SubjectTracking.torsoMask(b, a)
        val hideFromB = SubjectTracking.torsoMask(a, b)
        val pair = dual ?: DualEngine(engine).also { dual = it }
        if (pair.poll()) pace.reset()
        val started = SystemClock.elapsedRealtimeNanos()
        val sharing = config.twoPlayerMode.takeTurns(tooHeavy = pace.takeTurns)
        if (sharing) {
            turn = 1 - turn
            val s = subjects[turn]
            engine.run(pixels, if (turn == 0) regionA else regionB, s.kp, if (turn == 0) hideFromA else hideFromB)
            s.accept(pixels.width, pixels.height)
            fresh[1 - turn] = false
            processorLabel = "$primaryLabel, taking turns"
        } else {
            pair.run(regionA, a.kp, hideFromA, regionB, b.kp, hideFromB)
            a.accept(pixels.width, pixels.height)
            b.accept(pixels.width, pixels.height)
            processorLabel = pair.label
        }
        // Fixed modes ignore the verdict, so they must not log one either.
        if (config.twoPlayerMode == TwoPlayerMode.AUTO) pace.report((SystemClock.elapsedRealtimeNanos() - started) / 1e6, pair.parallel)
        SubjectTracking.resolveDuplicate(a, b)
        // An arm both passes claim, or one out of a person's reach, belongs to the other player.
        SubjectTracking.resolveLimbs(a, b, pixels.width, pixels.height)
        // Traded places: both slots changed, whoever's turn it was.
        if (SubjectTracking.seatNewcomer(a, b)) fresh.fill(true)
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
        private var pending: Future<Candidates>? = null
        private var second: Engine? = null
        /** A second engine crashed: do not try another. */
        private var broken = false
        private val key = "${model.name}_pair_$primaryKind"
        var label = "$primaryLabel x2 in turn"
            private set
        val parallel: Boolean get() = second != null

        init {
            // Until the second engine is ready, both players share the first one.
            val threads = TrackerTuning.loadThreads(context, key)
            if (config.twoPlayerMode.wantsSecondEngine(threads?.let { it > 0 })) {
                pending = worker.submit<Candidates> {
                    // Not measured yet, or measured as too slow but wanted anyway: try each.
                    val choices = if (threads != null && threads > 0) intArrayOf(threads) else SECOND_THREADS
                    Candidates(choices, choices.map { build(gpu = false, threads = it) })
                }
            }
        }

        /** Takes over the second engine once it has loaded; true on the frame that settles whether to use it. */
        fun poll(): Boolean {
            val ready = pending?.takeIf { it.isDone } ?: return false
            adopt(ready)
            return true
        }

        fun run(
            regionA: CropRegion, kpA: FloatArray, maskA: CropRegion?,
            regionB: CropRegion, kpB: FloatArray, maskB: CropRegion?,
        ) {
            val other = second
            if (other == null) {
                first.run(pixels, regionA, kpA, maskA)
                first.run(pixels, regionB, kpB, maskB)
            } else {
                parallel(other, { first.run(pixels, regionA, kpA, maskA) }, { other.run(pixels, regionB, kpB, maskB) })
            }
        }

        /** Second engine finished loading: keep the fastest unless sharing the first one is clearly faster still. */
        private fun adopt(ready: Future<Candidates>) {
            pending = null
            val loaded = runCatching { ready.get() }
                .onFailure { AppLog.w("Second pose engine unavailable; players share one", it) }
                .getOrNull() ?: return
            var best = 0
            var wins = true
            if (loaded.engines.size > 1) {
                val inTurn = median { first.invokeBlank(); first.invokeBlank() }
                val together = loaded.engines.map { e -> median { parallel(e, { first.invokeBlank() }, { e.invokeBlank() }) } }
                if (broken) {
                    loaded.engines.forEach { spare -> worker.execute { spare.close() } }
                    return
                }
                best = together.indices.minBy { together[it] }
                wins = together[best] < inTurn * PARALLEL_ALLOWANCE
                AppLog.i(
                    "Two players: in turn %.1f ms, together ".format(inTurn) +
                        together.indices.joinToString { "%.1f ms with ${loaded.engines[it].kind} x${loaded.threads[it]}".format(together[it]) },
                )
                TrackerTuning.saveThreads(context, key, if (wins) loaded.threads[best] else 0)
            }
            if (wins || config.twoPlayerMode == TwoPlayerMode.SPLIT) {
                second = loaded.engines[best]
                label = "$primaryLabel + ${loaded.engines[best].kind} x${loaded.threads[best]}"
            }
            loaded.engines.filter { it !== second }.forEach { spare -> worker.execute { spare.close() } }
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
                    broken = true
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
                if (loading != null) runCatching { loading.get().engines.forEach { it.close() } }
            }
            worker.shutdown()
        }
    }

    /** Second engines to choose from, one per thread count. */
    private class Candidates(val threads: IntArray, val engines: List<Engine>)

    // ---- Engine setup and tuning ----

    private fun createPrimary(): Engine {
        // With the CPU chosen the GPU is never touched, not even to time it.
        val cpuOnly = config.processor == Processor.CPU
        val key = tuningKey(config)
        val tuning = TrackerTuning.load(context, key) ?: tune(cpuOnly).also { TrackerTuning.save(context, key, it) }
        int8Wins = tuning.int8Wins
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
                TfliteLog.reportGpu()
                primaryKind = "GPU"
                primaryOnGpu = true
                return gpu
            }
        }
        val cpu = build(gpu = false, threads = tuning.cpuThreads)
        primaryKind = "${cpu.kind} x${tuning.cpuThreads}"
        primaryOnGpu = false
        return cpu
    }

    private fun tuningKey(c: TrackerConfig) =
        c.model.name + (if (c.processor == Processor.CPU) "_cpu" else "") + (if (c.allowInt8) "" else "_f16")

    /** Times CPU at each thread count and the GPU once, on a blank frame. Runs once per model and app version. */
    private fun tune(cpuOnly: Boolean): TrackerTuning {
        var bestThreads = THREAD_CHOICES.last()
        var bestCpu = Double.MAX_VALUE
        val report = StringBuilder("Tuning ${model.label}:")
        for (t in THREAD_CHOICES) {
            val ms = build(gpu = false, threads = t).use { e -> median { e.invokeBlank() } }
            report.append(" CPU${if (int8Usable) " int8" else ""} x$t %.1f ms".format(ms))
            if (ms < bestCpu) {
                bestCpu = ms
                bestThreads = t
            }
        }
        if (int8Usable) {
            val floatMs = buildFrom(model.asset, gpu = false, threads = bestThreads, kind = "CPU").use { e -> median { e.invokeBlank() } }
            report.append(", float16 x$bestThreads %.1f ms".format(floatMs))
            if (floatMs < bestCpu * FLOAT_ALLOWANCE) {
                int8Wins = false
                bestCpu = floatMs
            }
        }
        val gpuMs = if (cpuOnly) Double.MAX_VALUE else runCatching { build(gpu = true, threads = 1).use { e -> median { e.invokeBlank() } } }
            .onFailure { AppLog.w("GPU benchmark failed", it) }
            .getOrDefault(Double.MAX_VALUE)
        report.append(if (gpuMs < Double.MAX_VALUE) ", GPU %.1f ms".format(gpuMs) else if (cpuOnly) ", GPU not wanted" else ", GPU unavailable")
        val gpuWins = gpuMs < bestCpu * GPU_MARGIN
        AppLog.i(report.append(" -> ").append(if (gpuWins) "GPU" else "CPU x$bestThreads").append(if (int8Wins) "" else ", float16 on the CPU").toString())
        return TrackerTuning(bestThreads, gpuWins, int8Wins)
    }

    /**
     * GPU engines run the float16 model. CPU engines run the int8 one when it loads and gives sane
     * output on a blank frame; otherwise (missing file, unsupported ops) float16 for good. Also float16 where
     * [tune] found that no slower.
     */
    private fun build(gpu: Boolean, threads: Int): Engine {
        if (!gpu && int8Usable && int8Wins) {
            var engine: Engine? = null
            try {
                engine = buildFrom(model.cpuAsset, gpu = false, threads = threads, kind = "CPU int8")
                check(engine.selfTest()) { "int8 model gave invalid output" }
                return engine
            } catch (t: Throwable) {
                engine?.close()
                AppLog.w("int8 ${model.label} unavailable; CPU uses float16", t)
                int8Usable = false
            }
        }
        return buildFrom(model.asset, gpu, threads, if (gpu) "GPU" else "CPU")
    }

    private fun buildFrom(asset: String, gpu: Boolean, threads: Int, kind: String): Engine {
        val buffer = synchronized(modelBuffers) {
            modelBuffers.getOrPut(asset) {
                val bytes = context.assets.open(asset).use { it.readBytes() }
                ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes)
            }
        }
        val options = Interpreter.Options()
        AppLog.i("Loading $asset on $kind" + if (gpu) "" else " x$threads")
        // The plain fallback mode (no int8) also leaves out our own native code.
        val delegate: Delegate? = if (gpu) GpuDelegate(gpuOptions()) else if (config.allowInt8) CpuDelegate.create(threads) else null
        if (delegate != null) options.addDelegate(delegate) else options.setNumThreads(threads)
        if (delegate is CpuDelegate) options.setUseXNNPACK(false).setNumThreads(1)
        val interpreter = try {
            Interpreter(buffer.duplicate().order(ByteOrder.nativeOrder()).apply { rewind() }, options)
                .also { it.allocateTensors() }
        } catch (t: Throwable) {
            (delegate as? Closeable)?.close()
            throw t
        }
        return try {
            Engine(interpreter, delegate, model, kind)
        } catch (t: Throwable) {
            interpreter.close()
            (delegate as? Closeable)?.close()
            throw t
        }
    }

    /**
     * Tuned for the same model run every frame. Compiled programs are not kept on disk: a phone's driver may
     * crash the app when loading them back, and that would repeat at every launch.
     */
    private fun gpuOptions(): GpuDelegateFactory.Options = GpuDelegateFactory.Options().apply {
        setPrecisionLossAllowed(true)
        setInferencePreference(GpuDelegateFactory.Options.INFERENCE_PREFERENCE_SUSTAINED_SPEED)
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
        /** The whole analysis frame is on screen. */
        val FULL_VIEW = CropRegion(0f, 0f, 1f, 1f)
        private val THREAD_CHOICES = intArrayOf(2, 3, 4)
        /** Leaves fast cores for the first engine's driver, the camera and drawing. */
        private val SECOND_THREADS = intArrayOf(2, 3)
        /** Running side by side may take this much longer and still win: it frees the GPU for drawing. */
        private const val PARALLEL_ALLOWANCE = 1.3
        /** The float16 model may take this much longer on the CPU: it is more accurate. */
        private const val FLOAT_ALLOWANCE = 1.1
        /** GPU must beat the best CPU setting by 10% to be chosen (it also adds readback jitter). */
        private const val GPU_MARGIN = 0.9
        private const val BENCH_WARMUP = 3
        private const val BENCH_RUNS = 9
    }
}

/**
 * Decides whether two players both get a pass every frame or take turns. Passes back to back on one
 * processor must leave room to draw; side by side they only need to keep roughly to the camera's rate.
 * Re-judged continuously, since phones slow down as they heat up.
 */
class Pace {
    var takeTurns = false
        private set
    private var average = 0.0
    private var samples = 0
    /** Frames to take turns before trying full rate again; doubles whenever full rate proves too much. */
    private var patience = FIRST_PATIENCE

    /** The processors in use changed: old timings say nothing about them. */
    fun reset() {
        takeTurns = false
        samples = 0
        patience = FIRST_PATIENCE
    }

    /** [ms] is what this frame's tracking took: one pass while taking turns, otherwise two. */
    fun report(ms: Double, parallel: Boolean) {
        average = if (samples == 0) ms else average + (ms - average) * SMOOTH
        if (++samples < MIN_SAMPLES) return
        if (!takeTurns && average > (if (parallel) PARALLEL_LIMIT_MS else SHARED_LIMIT_MS)) {
            switch(true)
            patience = minOf(patience * 2, MAX_PATIENCE)
        } else if (takeTurns && samples >= patience &&
            average * RETURN_MARGIN < (if (parallel) PARALLEL_LIMIT_MS else SHARED_LIMIT_MS / 2)
        ) {
            switch(false)
        }
    }

    private fun switch(value: Boolean) {
        AppLog.i("Two players: average %.1f ms, %s".format(average, if (value) "taking turns" else "both every frame"))
        takeTurns = value
        samples = 0
    }

    private companion object {
        const val SHARED_LIMIT_MS = 24.0
        const val PARALLEL_LIMIT_MS = 42.0
        /** Must be clearly fast enough before going back, so it does not flip-flop. */
        const val RETURN_MARGIN = 1.25
        const val FIRST_PATIENCE = 150
        const val MAX_PATIENCE = 3600
        const val SMOOTH = 0.05
        const val MIN_SAMPLES = 45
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

/**
 * An interpreter with its own buffers and the GPU delegate it owns, if any. One thread at a time.
 * Accepts the model's input and output in uint8, int8 or float32, so float16 and int8 builds of
 * MoveNet both work. [kind] names it for the HUD, e.g. "CPU int8".
 */
private class Engine(
    private val interpreter: Interpreter,
    private val delegate: Delegate?,
    private val model: PoseModel,
    val kind: String,
) : Closeable {
    private val rgb = ByteArray(model.inW * model.inH * 3)
    private val inType = interpreter.getInputTensor(0).dataType()
    private val outTensor = interpreter.getOutputTensor(0)
    private val outType = outTensor.dataType()
    private val outScale = outTensor.quantizationParams().scale
    private val outZero = outTensor.quantizationParams().zeroPoint
    private val input = ByteBuffer.allocateDirect(rgb.size * bytesPer(inType)).order(ByteOrder.nativeOrder())
    private val raw = FloatArray(MoveNetKeypoints.COUNT * 3)
    private val output = ByteBuffer.allocateDirect(raw.size * bytesPer(outType)).order(ByteOrder.nativeOrder())
    private val outputView = output.asFloatBuffer()
    private val sampler = FrameSampler()

    init {
        require(inType == DataType.UINT8 || inType == DataType.INT8 || inType == DataType.FLOAT32) { "unsupported input $inType" }
        require(outType == DataType.FLOAT32 || outType == DataType.UINT8 || outType == DataType.INT8) { "unsupported output $outType" }
        require(outTensor.numElements() == raw.size) { "unexpected output size ${outTensor.numElements()}" }
    }

    /**
     * Finds one body in [region]; [kp] receives 17 x (y, x, score), normalized to the full image.
     * [mask] (image-normalized) is painted grey first, to hide another person.
     */
    fun run(frame: PixelFrame, region: CropRegion, kp: FloatArray, mask: CropRegion? = null) {
        sampler.sample(frame.data, frame.stride, frame.width, frame.height, region, model.inW, model.inH, rgb)
        if (mask != null) paint(region, mask)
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

    /** One blank frame: every output must be a finite number near the model's 0..1 range (points may lie just outside). */
    fun selfTest(): Boolean {
        invokeBlank()
        return raw.all { it.isFinite() && it in -0.5f..1.5f }
    }

    /** Fills the part of the model input that [mask] covers with mid grey. */
    private fun paint(region: CropRegion, mask: CropRegion) {
        val x0 = (((mask.xMin - region.xMin) / region.width) * model.inW).toInt().coerceIn(0, model.inW)
        val x1 = (((mask.xMin + mask.width - region.xMin) / region.width) * model.inW).toInt().coerceIn(0, model.inW)
        val y0 = (((mask.yMin - region.yMin) / region.height) * model.inH).toInt().coerceIn(0, model.inH)
        val y1 = (((mask.yMin + mask.height - region.yMin) / region.height) * model.inH).toInt().coerceIn(0, model.inH)
        if (x1 <= x0 || y1 <= y0) return
        for (y in y0 until y1) java.util.Arrays.fill(rgb, (y * model.inW + x0) * 3, (y * model.inW + x1) * 3, MASK_GREY)
    }

    private fun invoke() {
        input.rewind()
        when (inType) {
            DataType.UINT8 -> input.put(rgb)
            // int8 inputs are the same pixels shifted by 128.
            DataType.INT8 -> for (b in rgb) input.put((b.toInt() xor 0x80).toByte())
            else -> for (b in rgb) input.putFloat((b.toInt() and 255).toFloat())
        }
        input.rewind()
        output.rewind()
        interpreter.run(input, output)
        output.rewind()
        when (outType) {
            DataType.FLOAT32 -> {
                outputView.rewind()
                outputView.get(raw)
            }
            DataType.UINT8 -> for (i in raw.indices) raw[i] = ((output.get(i).toInt() and 255) - outZero) * outScale
            else -> for (i in raw.indices) raw[i] = (output.get(i).toInt() - outZero) * outScale
        }
    }

    override fun close() {
        runCatching { interpreter.close() }
        runCatching { (delegate as? Closeable)?.close() }
    }

    private companion object {
        const val MASK_GREY: Byte = 127

        fun bytesPer(type: DataType) = if (type == DataType.FLOAT32) 4 else 1
    }
}

/** Fastest settings measured on this device for one model; persisted per app version. */
data class TrackerTuning(val cpuThreads: Int, val gpuWins: Boolean, val int8Wins: Boolean = true) {
    companion object {
        private const val PREFS = "tracker_tuning"

        private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun appVersion(context: Context): Long =
            runCatching { PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0)) }
                .getOrDefault(0L)

        private fun key(context: Context, name: String) = "${name}_v${appVersion(context)}"

        fun load(context: Context, name: String): TrackerTuning? {
            val parts = prefs(context).getString(key(context, name), null)?.split(',') ?: return null
            val threads = parts.getOrNull(0)?.toIntOrNull() ?: return null
            val gpu = parts.getOrNull(1)?.toBooleanStrictOrNull() ?: return null
            val int8 = parts.getOrNull(2)?.toBooleanStrictOrNull() ?: true
            return TrackerTuning(threads.coerceIn(1, 8), gpu, int8)
        }

        fun save(context: Context, name: String, tuning: TrackerTuning) {
            prefs(context).edit().putString(key(context, name), "${tuning.cpuThreads},${tuning.gpuWins},${tuning.int8Wins}").apply()
        }

        /** Threads the second player's engine runs best with, 0 if it does not pay, null if never measured on this version. */
        fun loadThreads(context: Context, name: String): Int? = prefs(context).getString(key(context, name), null)?.toIntOrNull()

        fun saveThreads(context: Context, name: String, threads: Int) {
            prefs(context).edit().putString(key(context, name), threads.toString()).apply()
        }

        /** Forgets all measurements (e.g. from the menu), so the next start re-tunes. */
        fun clear(context: Context) {
            prefs(context).edit().clear().apply()
        }
    }
}
