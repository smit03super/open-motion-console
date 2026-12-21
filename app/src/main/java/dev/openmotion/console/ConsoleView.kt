package dev.openmotion.console

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Choreographer
import android.view.SurfaceHolder
import android.view.SurfaceView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Transparent overlay above the camera preview, drawn on its own thread once per display refresh.
 * Pacing to vsync (instead of drawing as fast as the buffer queue accepts) keeps finished frames
 * from queueing up, so the newest pose reaches the screen one to two refreshes sooner.
 * The camera image itself is composited by the GPU underneath (PreviewView), so this view only
 * draws the skeleton, the UI shell and the games.
 */
class ConsoleView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    @Volatile var pose: PoseFrame? = null
    @Volatile var showHud = true
    @Volatile var showSkeleton = true
    /** Analysis frame size, for mapping landmarks the same way the preview is cropped. */
    @Volatile var imageWidth = 640
    @Volatile var imageHeight = 360
    @Volatile var hudLines: List<String> = emptyList()
    @Volatile var statusMessage: String? = null
    @Volatile var shell: Shell? = null

    /** Time from landmarks being ready to the first frame that draws them. */
    @Volatile var poseToDrawMs = 0L
        private set

    /** A round is on screen: tracking then runs at the camera's full rate. */
    @Volatile var playing = false
        private set
    /** Height the overlay is drawn at; the display scales it to the view. */
    @Volatile var drawHeight = 0
        private set
    private val scale = RenderScale()
    private var playingSince = 0L

    private val renderFps = RateCounter()
    @Volatile private var running = false
    private val renderThread = HandlerThread("render", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val renderHandler = Handler(renderThread.looper)
    private val onVsync = Choreographer.FrameCallback { frameTimeNanos -> renderFrame(frameTimeNanos) }

    private val art = Art()
    private val map = CameraMap()
    private val bonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val jointPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lastDrawnPose: PoseFrame? = null
    private var hudCache: List<String>? = null
    private var hudWidest = 0f
    private var hudSize = 0f

    init {
        // Above the window so it covers the camera preview, with a transparent background.
        setZOrderOnTop(true)
        holder.setFormat(PixelFormat.TRANSLUCENT)
        holder.addCallback(this)
    }

    fun renderFps(): Float = renderFps.rate()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        applyScale()
    }

    /** Main thread: sizes the drawing surface to at most [RenderScale.maxHeight] lines. */
    private fun applyScale() {
        val max = scale.maxHeight
        if (width == 0 || height <= max) holder.setSizeFromLayout()
        else holder.setFixedSize((width.toLong() * max / height).toInt(), max)
    }

    /** View pixels to the pixels the shell draws in. */
    fun toDrawing(viewPixels: Float): Float = if (height == 0 || drawHeight == 0) viewPixels else viewPixels * drawHeight / height

    /** Render thread, once per second of play: lowers the drawing size if frames keep being missed. */
    private fun checkSpeed(now: Long) {
        if (!playing) {
            playingSince = 0L
        } else if (playingSince == 0L) {
            playingSince = now
        } else if (now - playingSince >= 1_000_000_000L) {
            playingSince = now
            val fps = renderFps.rate()
            if (scale.report(fps, display?.refreshRate ?: 60f)) {
                AppLog.i("Drawing at %.0f fps is too slow; overlay now ${scale.maxHeight} lines".format(fps))
                post { applyScale() }
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        running = true
        renderHandler.post { Choreographer.getInstance().postFrameCallback(onVsync) }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    /** Returns only once the render thread has stopped touching the surface. */
    override fun surfaceDestroyed(holder: SurfaceHolder) {
        running = false
        val stopped = CountDownLatch(1)
        renderHandler.post {
            Choreographer.getInstance().removeFrameCallback(onVsync)
            stopped.countDown()
        }
        stopped.await(500, TimeUnit.MILLISECONDS)
    }

    /** Ends the render thread; the view cannot be used afterwards. */
    fun release() {
        running = false
        renderThread.quitSafely()
    }

    private fun renderFrame(frameTimeNanos: Long) {
        if (!running) return
        Choreographer.getInstance().postFrameCallback(onVsync)
        val canvas = runCatching { holder.lockHardwareCanvas() }.getOrNull() ?: return
        // Vsync time on the clock poses use, so motion advances evenly from frame to frame.
        val now = SystemClock.elapsedRealtimeNanos() - (System.nanoTime() - frameTimeNanos).coerceAtLeast(0L)
        drawHeight = canvas.height
        try {
            draw(canvas, canvas.width.toFloat(), canvas.height.toFloat(), now)
        } catch (t: Throwable) {
            AppLog.e("Render failed", t)
        } finally {
            runCatching { holder.unlockCanvasAndPost(canvas) }
        }
        renderFps.tick()
        checkSpeed(now)
    }

    private fun draw(c: Canvas, w: Float, h: Float, now: Long) {
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        art.setScreenHeight(h)
        val frame = pose
        if (frame != null && frame !== lastDrawnPose) {
            lastDrawnPose = frame
            poseToDrawMs = (SystemClock.elapsedRealtimeNanos() - frame.timestampNanos) / 1_000_000
        }

        // Same center crop as PreviewView's FILL_CENTER: landmarks land on the person in the preview.
        val imgW = (frame?.imageWidth ?: imageWidth).toFloat()
        val imgH = (frame?.imageHeight ?: imageHeight).toFloat()
        val scale = maxOf(w / imgW, h / imgH)
        val dw = imgW * scale
        val dh = imgH * scale
        map.set((w - dw) / 2f / h, (h - dh) / 2f / h, dw / h, dh / h)

        val shell = shell
        val inGame = shell?.inGame ?: false
        playing = inGame
        if (inGame) {
            // Soft darkening keeps game art readable over a busy room.
            art.fill.color = Color.argb(70, 0, 0, 0)
            c.drawRect(0f, 0f, w, h, art.fill)
            if (showSkeleton) frame?.players?.forEach { drawPlayer(c, it, h) }
        }
        shell?.frame(c, art, w, h, now, frame, map)
        if (showHud && shell?.showsStats != false) drawHud(c, h)

        statusMessage?.let { status ->
            val size = art.u(3.2f)
            val half = art.measure(status, size) / 2f + art.u(3f)
            art.panel(c, w / 2f - half, h * 0.86f - size - art.u(1f), w / 2f + half, h * 0.86f + art.u(1.5f))
            art.center(c, status, w / 2f, h * 0.86f, size)
        }
    }

    private fun drawPlayer(c: Canvas, p: PlayerPose, h: Float) {
        val color = Art.withAlpha(Art.playerColor(p.slot), 150)
        bonePaint.color = color
        bonePaint.strokeWidth = art.u(0.7f)
        jointPaint.color = color
        val j = p.joints
        for (conn in PoseTopology.CONNECTIONS) {
            val a = j[conn[0]]
            val b = j[conn[1]]
            if (a.visibility < MIN_VISIBILITY || b.visibility < MIN_VISIBILITY) continue
            c.drawLine(map.x(a.x) * h, map.y(a.y) * h, map.x(b.x) * h, map.y(b.y) * h, bonePaint)
        }
        val head = j[0]
        if (head.visibility >= MIN_VISIBILITY) c.drawCircle(map.x(head.x) * h, map.y(head.y) * h, art.u(1.2f), jointPaint)
    }

    /** Compact stats in the bottom-left corner; measured only when the lines change. */
    private fun drawHud(c: Canvas, h: Float) {
        val lines = hudLines
        if (lines.isEmpty()) return
        val size = art.u(2.2f)
        if (lines !== hudCache || size != hudSize) {
            hudCache = lines
            hudSize = size
            hudWidest = lines.maxOf { art.measure(it, size, bold = false) }
        }
        val lineH = size * 1.3f
        val top = h - art.u(1f) - lineH * lines.size - art.u(1f)
        art.panel(c, art.u(1f), top, art.u(3f) + hudWidest, h - art.u(1f), Color.argb(170, 0, 0, 0), art.u(1f))
        lines.forEachIndexed { i, line ->
            art.left(c, line, art.u(2f), top + art.u(0.5f) + lineH * (i + 1) - size * 0.25f, size, Color.WHITE, bold = false)
        }
    }

    companion object {
        private const val MIN_VISIBILITY = 0.3f
    }
}
