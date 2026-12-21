package dev.openmotion.console

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Process
import android.os.SystemClock
import android.view.SurfaceHolder
import android.view.SurfaceView

/** Full-screen renderer on its own thread, paced by vsync via lockHardwareCanvas. */
class ConsoleView(context: Context) : SurfaceView(context), SurfaceHolder.Callback {

    class MenuState(val title: String, val items: List<String>, val selected: Int)

    @Volatile var pose: PoseFrame? = null
    @Volatile var cameraFrame: Bitmap? = null
    @Volatile var showCamera = true
    /** True when [cameraFrame] is not yet mirrored (front camera): drawn flipped. */
    @Volatile var cameraMirrored = false
    @Volatile var showHud = true
    @Volatile var hudLines: List<String> = emptyList()
    @Volatile var statusMessage: String? = null
    @Volatile var menu: MenuState? = null
    @Volatile private var menuRects: List<RectF> = emptyList()
    private var menuW = 0f
    private var menuH = 0f
    /** Time from landmarks being ready to the first frame that draws them (render thread writes). */
    @Volatile var poseToDrawMs = 0L
        private set
    private var lastDrawnPose: PoseFrame? = null
    private var hudCache: List<String>? = null
    private var hudWidest = 0f
    private var hudTextSize = 0f

    private val renderFps = RateCounter()
    @Volatile private var running = false
    private var renderThread: Thread? = null

    private val cameraPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dimPaint = Paint().apply { color = Color.argb(110, 0, 0, 0) }
    private val bonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val jointPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val panelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 10, 10, 30) }
    private val highlightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(255, 250, 204, 21) }
    private val dest = RectF()
    private val screen = RectF()
    private var cameraMap = SliceGame.CameraMap(0f, 0f, 1f, 1f)
    val game = SliceGame()
    private val gameRenderer = GameRenderer(PLAYER_COLORS)

    init {
        holder.addCallback(this)
    }

    fun renderFps(): Float = renderFps.rate()

    /** Index of the menu item at (x, y), or -1. */
    fun menuHit(x: Float, y: Float): Int = menuRects.indexOfFirst { it.contains(x, y) }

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
            } finally {
                holder.unlockCanvasAndPost(canvas)
            }
            renderFps.tick()
        }
    }

    private fun draw(c: Canvas, w: Float, h: Float) {
        c.drawColor(Color.BLACK)
        val frame = pose
        if (frame != null && frame !== lastDrawnPose) {
            lastDrawnPose = frame
            poseToDrawMs = (SystemClock.elapsedRealtimeNanos() - frame.timestampNanos) / 1_000_000
        }
        val bitmap = cameraFrame
        val imgW = (frame?.imageWidth ?: bitmap?.width ?: 640).toFloat()
        val imgH = (frame?.imageHeight ?: bitmap?.height ?: 480).toFloat()

        // Cover the whole screen with the camera image (center crop) so DeX/TV shows no side bars.
        // Pose coordinates and the game use the same mapping, so what you see is what you hit.
        val scale = maxOf(w / imgW, h / imgH)
        val dw = imgW * scale
        val dh = imgH * scale
        dest.set((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f)

        if (showCamera && bitmap != null) {
            c.save()
            if (cameraMirrored) c.scale(-1f, 1f, w / 2f, 0f)
            c.drawBitmap(bitmap, null, dest, cameraPaint)
            c.restore()
            c.drawRect(0f, 0f, w, h, dimPaint)
        }

        val unit = h / 100f
        frame?.players?.forEach { drawPlayer(c, it, unit) }

        synchronized(game) {
            cameraMap.set(dest.left / h, dest.top / h, dest.width() / h, dest.height() / h)
            game.update(SystemClock.elapsedRealtimeNanos(), frame, w / h, cameraMap)
            screen.set(0f, 0f, w, h)
            gameRenderer.draw(c, game, screen)
        }

        textPaint.textSize = unit * 3.2f
        if (showHud) drawHud(c, unit)

        val status = statusMessage
            ?: if (frame != null && frame.players.isEmpty()) "Step back until your whole body is on screen" else null
        if (status != null) drawCentered(c, status, w / 2f, h * 0.9f, unit)

        val m = menu
        if (m != null) drawMenu(c, m, w, h, unit) else if (menuRects.isNotEmpty()) menuRects = emptyList()
    }

    private fun drawPlayer(c: Canvas, p: PlayerPose, unit: Float) {
        val color = PLAYER_COLORS[p.slot % PLAYER_COLORS.size]
        bonePaint.color = color
        bonePaint.strokeWidth = unit * 1.1f
        jointPaint.color = color
        val j = p.joints
        for (conn in PoseTopology.CONNECTIONS) {
            val a = j[conn[0]]
            val b = j[conn[1]]
            if (a.visibility < MIN_VISIBILITY || b.visibility < MIN_VISIBILITY) continue
            c.drawLine(mapX(a.x), mapY(a.y), mapX(b.x), mapY(b.y), bonePaint)
        }
        for ((i, joint) in j.withIndex()) {
            if (joint.visibility < MIN_VISIBILITY) continue
            val r = if (i == PoseTopology.LEFT_WRIST || i == PoseTopology.RIGHT_WRIST) unit * 2.4f else unit * 0.9f
            c.drawCircle(mapX(joint.x), mapY(joint.y), r, jointPaint)
        }
    }

    private fun drawHud(c: Canvas, unit: Float) {
        val lines = hudLines
        if (lines.isEmpty()) return
        // Lines are rebuilt by the activity a few times a second; measure only when they change.
        if (lines !== hudCache || textPaint.textSize != hudTextSize) {
            hudCache = lines
            hudTextSize = textPaint.textSize
            hudWidest = lines.maxOf { textPaint.measureText(it) }
        }
        val lineH = textPaint.textSize * 1.35f
        c.drawRoundRect(unit, unit, unit * 3 + hudWidest, unit * 2 + lineH * lines.size, unit, unit, panelPaint)
        lines.forEachIndexed { i, line ->
            c.drawText(line, unit * 2, unit + lineH * (i + 1), textPaint)
        }
    }

    private fun drawCentered(c: Canvas, text: String, cx: Float, cy: Float, unit: Float) {
        val tw = textPaint.measureText(text)
        c.drawRoundRect(cx - tw / 2 - unit * 2, cy - textPaint.textSize - unit, cx + tw / 2 + unit * 2, cy + unit * 1.5f, unit, unit, panelPaint)
        c.drawText(text, cx - tw / 2, cy, textPaint)
    }

    private fun drawMenu(c: Canvas, m: MenuState, w: Float, h: Float, unit: Float) {
        textPaint.textSize = unit * 4.2f
        val rowH = unit * 7f
        val panelW = w * 0.42f
        val panelH = rowH * (m.items.size + 1) + unit * 2
        val left = (w - panelW) / 2f
        val top = (h - panelH) / 2f
        c.drawRoundRect(left, top, left + panelW, top + panelH, unit * 2, unit * 2, panelPaint)
        c.drawText(m.title, left + unit * 3, top + rowH * 0.7f, textPaint)

        // Row rectangles only change with the item count or screen size.
        if (menuRects.size != m.items.size || menuW != w || menuH != h) {
            menuRects = List(m.items.size) { i ->
                val rowTop = top + rowH * (i + 1)
                RectF(left + unit, rowTop, left + panelW - unit, rowTop + rowH - unit)
            }
            menuW = w
            menuH = h
        }
        val rects = menuRects
        m.items.forEachIndexed { i, item ->
            val rect = rects[i]
            if (i == m.selected) {
                c.drawRoundRect(rect, unit, unit, highlightPaint)
                textPaint.color = Color.BLACK
            }
            c.drawText(item, rect.left + unit * 2, rect.centerY() + textPaint.textSize * 0.35f, textPaint)
            textPaint.color = Color.WHITE
        }
        textPaint.textSize = unit * 3.2f
    }

    private fun mapX(x: Float) = dest.left + x * dest.width()
    private fun mapY(y: Float) = dest.top + y * dest.height()

    companion object {
        private const val MIN_VISIBILITY = 0.3f
        val PLAYER_COLORS = intArrayOf(
            Color.rgb(250, 204, 21),  // yellow
            Color.rgb(56, 189, 248),  // sky
            Color.rgb(244, 114, 182), // pink
            Color.rgb(74, 222, 128),  // green
        )
    }
}
