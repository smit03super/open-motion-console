package dev.openmotion.console

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface

/**
 * Shared paints, colors and drawing helpers for every screen and game. One instance, used only on
 * the render thread. Sizes are in "units": 1 unit = 1% of the screen height.
 */
class Art {
    var unit = 10f
        private set

    val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }
    val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    val rect = RectF()
    val path = Path()

    fun setScreenHeight(h: Float) {
        unit = h / 100f
    }

    fun u(v: Float) = v * unit

    fun panel(c: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int = PANEL, radius: Float = u(2f)) {
        fill.color = color
        c.drawRoundRect(l, t, r, b, radius, radius, fill)
    }

    fun outline(c: Canvas, l: Float, t: Float, r: Float, b: Float, color: Int, width: Float, radius: Float = u(2f)) {
        stroke.color = color
        stroke.strokeWidth = width
        c.drawRoundRect(l, t, r, b, radius, radius, stroke)
    }

    /** Draws [s] centered on [cx] with its baseline at [y]. */
    fun center(c: Canvas, s: String, cx: Float, y: Float, size: Float, color: Int = Color.WHITE, bold: Boolean = true) {
        val p = if (bold) text else thin
        p.textAlign = Paint.Align.CENTER
        p.textSize = size
        p.color = color
        c.drawText(s, cx, y, p)
        p.textAlign = Paint.Align.LEFT
    }

    fun left(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int = Color.WHITE, bold: Boolean = true) {
        val p = if (bold) text else thin
        p.textAlign = Paint.Align.LEFT
        p.textSize = size
        p.color = color
        c.drawText(s, x, y, p)
    }

    fun right(c: Canvas, s: String, x: Float, y: Float, size: Float, color: Int = Color.WHITE, bold: Boolean = true) {
        val p = if (bold) text else thin
        p.textAlign = Paint.Align.RIGHT
        p.textSize = size
        p.color = color
        c.drawText(s, x, y, p)
        p.textAlign = Paint.Align.LEFT
    }

    fun measure(s: String, size: Float, bold: Boolean = true): Float {
        val p = if (bold) text else thin
        p.textSize = size
        return p.measureText(s)
    }

    /** Filled triangle arrow pointing along (dx, dy), centered at (x, y). */
    fun arrow(c: Canvas, x: Float, y: Float, dx: Float, dy: Float, size: Float, color: Int) {
        val nx = -dy
        val ny = dx
        path.reset()
        path.moveTo(x + dx * size, y + dy * size)
        path.lineTo(x - dx * size * 0.6f + nx * size * 0.8f, y - dy * size * 0.6f + ny * size * 0.8f)
        path.lineTo(x - dx * size * 0.6f - nx * size * 0.8f, y - dy * size * 0.6f - ny * size * 0.8f)
        path.close()
        fill.color = color
        c.drawPath(path, fill)
    }

    /** Ring that fills clockwise with [progress] 0..1. */
    fun progressRing(c: Canvas, x: Float, y: Float, r: Float, progress: Float, color: Int, width: Float) {
        rect.set(x - r, y - r, x + r, y + r)
        stroke.color = withAlpha(Color.WHITE, 70)
        stroke.strokeWidth = width
        c.drawCircle(x, y, r, stroke)
        stroke.color = color
        c.drawArc(rect, -90f, 360f * progress.coerceIn(0f, 1f), false, stroke)
    }

    companion object {
        val PANEL = Color.argb(215, 12, 14, 32)
        val PANEL_LIGHT = Color.argb(235, 30, 34, 70)
        val ACCENT = Color.rgb(250, 204, 21)
        val MUTED = Color.rgb(160, 168, 200)
        val GOOD = Color.rgb(74, 222, 128)
        val BAD = Color.rgb(248, 113, 113)
        /** Left hand (player's left, shown on the left: the image is mirrored). */
        val LEFT_HAND = Color.rgb(244, 114, 182)
        val RIGHT_HAND = Color.rgb(56, 189, 248)

        val PLAYER_COLORS = intArrayOf(
            Color.rgb(250, 204, 21),
            Color.rgb(56, 189, 248),
            Color.rgb(244, 114, 182),
            Color.rgb(74, 222, 128),
        )

        fun playerColor(slot: Int) = PLAYER_COLORS[Math.floorMod(slot, PLAYER_COLORS.size)]

        fun withAlpha(color: Int, alpha: Int) =
            Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

        fun lerpColor(a: Int, b: Int, t: Float): Int {
            val k = t.coerceIn(0f, 1f)
            return Color.argb(
                (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * k).toInt(),
                (Color.red(a) + (Color.red(b) - Color.red(a)) * k).toInt(),
                (Color.green(a) + (Color.green(b) - Color.green(a)) * k).toInt(),
                (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * k).toInt(),
            )
        }
    }
}
