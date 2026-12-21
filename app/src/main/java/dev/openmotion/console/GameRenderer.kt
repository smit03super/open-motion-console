package dev.openmotion.console

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.max

/** Draws a [SliceGame] into the camera rectangle. Call only while holding the game's monitor. */
class GameRenderer(private val playerColors: IntArray) {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
    }
    private val panel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 10, 10, 30) }
    private val arcBounds = RectF()

    // Text caches: rebuilt only when the value they show changes, not every frame.
    private var timerSecs = -1
    private var timerText = ""
    private val labelKey = LongArray(LABEL_SLOTS) { -1 }
    private val labelText = arrayOfNulls<String>(LABEL_SLOTS)
    private var resultsRound = -1
    private var resultsText: List<String> = emptyList()

    fun draw(c: Canvas, game: SliceGame, dest: RectF) {
        val s = dest.height()
        val unit = s / 100f

        game.targets.forEach { t ->
            val x = dest.left + t.x * s
            val y = dest.top + t.y * s
            c.save()
            c.translate(x, y)
            c.rotate(Math.toDegrees(t.angle.toDouble()).toFloat())
            if (t.kind == SliceGame.Kind.LANTERN) drawLantern(c, t.radius * s, t.variant) else drawThunder(c, t.radius * s)
            c.restore()
        }

        game.halves.forEach { h ->
            val r = h.radius * s
            c.save()
            c.translate(dest.left + h.x * s, dest.top + h.y * s)
            c.rotate(Math.toDegrees(h.angle.toDouble()).toFloat())
            arcBounds.set(-r, -r, r, r)
            fill.color = LANTERN_COLORS[h.variant % LANTERN_COLORS.size]
            fill.alpha = (255 * (1f - h.age / 1.4f)).toInt().coerceIn(0, 255)
            c.drawArc(arcBounds, if (h.side == 0) 0f else 180f, 180f, true, fill)
            fill.alpha = 255
            c.restore()
        }

        game.forEachTrail { slot, points -> drawTrail(c, points, slot, dest, s, unit, game.nowNanos) }

        text.textAlign = Paint.Align.LEFT
        game.popups.forEach { p ->
            val a = (1f - p.age / SliceGame.POPUP_LIFE).coerceIn(0f, 1f)
            text.textSize = unit * 4.2f
            text.color = withAlpha(playerColors[p.slot % playerColors.size], (255 * a).toInt())
            val w = text.measureText(p.text)
            c.drawText(p.text, dest.left + p.x * s - w / 2f, dest.top + (p.y - p.age * 0.12f) * s, text)
        }
        text.color = Color.WHITE

        if (game.flash > 0f) {
            fill.color = Color.argb((game.flash * 110).toInt(), 239, 68, 68)
            c.drawRect(dest, fill)
        }

        when (game.phase) {
            SliceGame.Phase.PLAYING -> drawScoreboard(c, game, dest, unit)
            SliceGame.Phase.READY -> drawOverlay(c, dest, unit, "LANTERN SLASH", READY_LINES)
            SliceGame.Phase.OVER -> {
                if (resultsRound != game.round) {
                    resultsRound = game.round
                    resultsText = resultLines(game) + listOf("", START_HINT)
                }
                drawOverlay(c, dest, unit, "ROUND OVER", resultsText)
            }
        }
    }

    private fun drawLantern(c: Canvas, r: Float, variant: Int) {
        val base = LANTERN_COLORS[variant % LANTERN_COLORS.size]
        fill.color = base
        c.drawCircle(0f, 0f, r, fill)
        fill.color = withAlpha(Color.WHITE, 70)
        c.drawCircle(-r * 0.2f, -r * 0.2f, r * 0.55f, fill)
        stroke.color = withAlpha(Color.BLACK, 90)
        stroke.strokeWidth = max(2f, r * 0.07f)
        c.drawLine(0f, -r, 0f, r, stroke)
        arcBounds.set(-r * 0.5f, -r, r * 0.5f, r)
        c.drawOval(arcBounds, stroke)
        fill.color = Color.rgb(68, 38, 20)
        c.drawRect(-r * 0.32f, -r * 1.12f, r * 0.32f, -r * 0.88f, fill)
        c.drawRect(-r * 0.32f, r * 0.88f, r * 0.32f, r * 1.1f, fill)
    }

    private fun drawThunder(c: Canvas, r: Float) {
        stroke.color = Color.rgb(167, 139, 250)
        stroke.strokeWidth = max(2f, r * 0.14f)
        for (i in 0 until SPIKES) {
            val cx = SPIKE_COS[i]
            val cy = SPIKE_SIN[i]
            c.drawLine(cx * r * 0.8f, cy * r * 0.8f, cx * r * 1.3f, cy * r * 1.3f, stroke)
        }
        fill.color = Color.rgb(30, 27, 75)
        c.drawCircle(0f, 0f, r, fill)
        fill.color = Color.rgb(250, 204, 21)
        c.drawCircle(0f, 0f, r * 0.35f, fill)
    }

    private fun drawTrail(
        c: Canvas, points: List<SliceGame.TrailPoint>, slot: Int, dest: RectF, s: Float, unit: Float, now: Long,
    ) {
        val color = playerColors[slot % playerColors.size]
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            val life = (1f - (now - b.nanos).toFloat() / SliceGame.TRAIL_NANOS).coerceIn(0f, 1f)
            if (life <= 0f) continue
            val ax = dest.left + a.x * s
            val ay = dest.top + a.y * s
            val bx = dest.left + b.x * s
            val by = dest.top + b.y * s
            stroke.color = withAlpha(color, (200 * life).toInt())
            stroke.strokeWidth = unit * (1f + 3f * life)
            c.drawLine(ax, ay, bx, by, stroke)
            stroke.color = withAlpha(Color.WHITE, (230 * life).toInt())
            stroke.strokeWidth = unit * (0.4f + 1f * life)
            c.drawLine(ax, ay, bx, by, stroke)
        }
    }

    private fun drawScoreboard(c: Canvas, game: SliceGame, dest: RectF, unit: Float) {
        text.textAlign = Paint.Align.CENTER
        text.textSize = unit * 7f
        val secs = kotlin.math.ceil(game.timeLeft.toDouble()).toInt()
        if (secs != timerSecs) {
            timerSecs = secs
            timerText = secs.toString()
        }
        c.drawText(timerText, dest.centerX(), dest.top + unit * 8f, text)

        text.textAlign = Paint.Align.RIGHT
        text.textSize = unit * 4.4f
        var y = dest.top + unit * 6f
        for (p in game.players()) {
            val label = scoreLabel(p)
            text.color = playerColors[p.slot % playerColors.size]
            c.drawText(label, dest.right - unit * 2f, y, text)
            y += unit * 5.4f
        }
        text.color = Color.WHITE
        text.textAlign = Paint.Align.LEFT
    }

    private fun scoreLabel(p: SliceGame.PlayerState): String {
        val slot = p.slot % LABEL_SLOTS
        val key = p.score.toLong() * 10_000L + p.combo
        labelText[slot]?.let { if (labelKey[slot] == key) return it }
        val mult = SliceGame.multiplier(p.combo)
        val text = "P${p.slot + 1}  ${p.score}" +
            if (p.combo >= 2) "   x${p.combo} combo" + (if (mult > 1) " (x$mult)" else "") else ""
        labelKey[slot] = key
        labelText[slot] = text
        return text
    }

    private fun resultLines(game: SliceGame): List<String> {
        val players = game.players()
        if (players.isEmpty()) return listOf("No players were in view.")
        val top = players.maxOf { it.score }
        return players.map { p ->
            val crown = if (players.size > 1 && p.score == top) "  WINNER" else ""
            "P${p.slot + 1}: ${p.score} pts, ${p.slices} sliced, best combo ${p.bestCombo}$crown"
        }
    }

    private fun drawOverlay(c: Canvas, dest: RectF, unit: Float, title: String, lines: List<String>) {
        text.textAlign = Paint.Align.CENTER
        val titleSize = unit * 8f
        val lineSize = unit * 4f
        val lineH = lineSize * 1.5f
        text.textSize = lineSize
        val widest = max(lines.maxOfOrNull { text.measureText(it) } ?: 0f, titleSize * title.length * 0.6f)
        val h = titleSize * 1.6f + lineH * lines.size + unit * 4f
        val cx = dest.centerX()
        val top = dest.centerY() - h / 2f
        c.drawRoundRect(cx - widest / 2f - unit * 4f, top, cx + widest / 2f + unit * 4f, top + h, unit * 2, unit * 2, panel)
        text.textSize = titleSize
        text.color = Color.rgb(250, 204, 21)
        c.drawText(title, cx, top + titleSize * 1.15f, text)
        text.color = Color.WHITE
        text.textSize = lineSize
        lines.forEachIndexed { i, line ->
            c.drawText(line, cx, top + titleSize * 1.6f + lineH * (i + 1), text)
        }
        text.textAlign = Paint.Align.LEFT
    }

    private fun withAlpha(color: Int, alpha: Int) =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    companion object {
        private const val LABEL_SLOTS = 8
        private const val SPIKES = 8
        private val SPIKE_COS = FloatArray(SPIKES) { Math.cos(it * Math.PI / 4).toFloat() }
        private val SPIKE_SIN = FloatArray(SPIKES) { Math.sin(it * Math.PI / 4).toFloat() }
        private const val START_HINT = "Press Cross / A, or click, to start. Options opens the menu."
        private val LANTERN_COLORS = intArrayOf(
            Color.rgb(239, 68, 68),
            Color.rgb(249, 115, 22),
            Color.rgb(45, 212, 191),
        )
        private val READY_LINES = listOf("Swipe your hands through the lanterns.", "Avoid the thunder orbs.", "", START_HINT)
    }
}
