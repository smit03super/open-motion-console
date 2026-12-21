package dev.openmotion.console

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.os.Process
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView

/**
 * Transparent overlay above the camera preview, drawn on its own thread at display rate.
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

    private val renderFps = RateCounter()
    @Volatile private var running = false
    private var renderThread: Thread? = null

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

    override fun surfaceCreated(holder: SurfaceHolder) {
        running = true
        renderThread = Thread({ renderLoop() }, "render").also { it.start() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        running = false
        renderThread?.join(500)
        renderThread = null
    }

    private fun renderLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY)
        while (running) {
            val canvas: Canvas? = try {
                holder.lockHardwareCanvas()
            } catch (t: Throwable) {
                null
            }
            if (canvas == null) {
                Thread.sleep(16)
                continue
            }
            try {
                draw(canvas, canvas.width.toFloat(), canvas.height.toFloat())
            } catch (t: Throwable) {
                AppLog.e("Render failed", t)
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
            renderFps.tick()
        }
    }

    private fun draw(c: Canvas, w: Float, h: Float) {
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

        // Soft darkening keeps game art readable over a busy room.
        art.fill.color = Color.argb(70, 0, 0, 0)
        c.drawRect(0f, 0f, w, h, art.fill)

        if (showSkeleton) frame?.players?.forEach { drawPlayer(c, it, h) }

        shell?.frame(c, art, w, h, frame, map)

        if (showHud) drawHud(c, h)
        val status = statusMessage
            ?: if (frame != null && frame.players.isEmpty()) "Step into view: whole body on screen" else null
        if (status != null) {
            val size = art.u(3.2f)
            val tw = art.measure(status, size)
            art.panel(c, w / 2f - tw / 2f - art.u(2f), h * 0.86f - size - art.u(1f), w / 2f + tw / 2f + art.u(2f), h * 0.86f + art.u(1.5f))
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
