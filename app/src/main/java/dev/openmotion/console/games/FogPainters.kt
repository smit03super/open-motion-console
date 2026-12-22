package dev.openmotion.console.games

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.Joint
import dev.openmotion.console.MotionGame
import dev.openmotion.console.PoseTopology
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Wipe the fog off a window with your arms to uncover the picture before it freezes over. The whole
 * forearm wipes, so it does not depend on the exact hand position. Grime needs rubbing, and later on
 * the fog creeps back. Two players race, each on a window of their own.
 */
class FogPainters : MotionGame(
    id = "fog_painters",
    title = "Fog Painters",
    tagline = "Wipe the window, find the picture",
    howTo = "Sweep your arms to clear the fog before time runs out. Rub the dark spots.",
    theme = Color.rgb(45, 212, 191),
) {
    /** One player's window. */
    private class Pane {
        var l = 0f
        var t = 0f
        var w = 0f
        var h = 0f
        val fog = FloatArray(COLS * ROWS)
        val grime = BooleanArray(COLS * ROWS)
        var picture = 0
        var limit = 1f
        var left = 1f
        /** Seconds since the picture was uncovered or lost; negative while playing. */
        var over = -1f
        var won = false
        var creep = 0f
        var dirty = true
        val bitmap: Bitmap = Bitmap.createBitmap(COLS, ROWS, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(COLS * ROWS)

        val cleared: Float get() = fog.count { it <= CLEAR_BELOW }.toFloat() / fog.size
    }

    /** Where an arm was at the last sighting: elbow end and hand end. */
    private class Arm {
        var ex = 0f
        var ey = 0f
        var hx = 0f
        var hy = 0f
        var nanos = 0L
    }

    private val panes by lazy { Array(MAX_SLOTS) { Pane() } }
    private val arms = Array(MAX_SLOTS * 2) { Arm() }
    private val order = IntArray(PICTURES) { it }
    private val finished = IntArray(MAX_SLOTS)
    private var live = false
    private val fogPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    override val showTrails get() = false

    override fun onRoundStart() {
        live = false
        order.shuffle(rng)
        finished.fill(0)
        arms.forEach { it.nanos = 0L }
        for (slot in 0 until playerCount) open(slot, 0)
    }

    override fun onPlay() {
        live = true
        // Windows go where the players ended up standing.
        for (slot in 0 until playerCount) open(slot, 0)
    }

    override fun onPausedChanged(paused: Boolean) { live = !paused }

    /** A fresh window with picture number [index] of the round, within the player's reach. */
    private fun open(slot: Int, index: Int) {
        val p = panes[slot]
        val b = body(slot)
        val reach = reach(slot)
        val laneW = aspect / playerCount
        p.w = reach * 1.6f
        p.l = (b.cx - p.w / 2f).coerceIn(laneW * slot + MARGIN, max(laneW * (slot + 1) - MARGIN - p.w, laneW * slot + MARGIN))
        p.t = max(b.shoulderY - reach * 0.75f, TOP)
        p.h = min(b.shoulderY + reach * 0.6f, 0.95f) - p.t
        // Someone very close or low in the picture still gets a window worth wiping.
        if (p.h < MIN_HEIGHT) {
            p.h = MIN_HEIGHT
            p.t = min(p.t, 0.95f - MIN_HEIGHT)
        }
        p.picture = index
        val progress = (elapsed / roundSeconds).coerceIn(0f, 1f)
        p.limit = when (level) {
            Level.EASY -> 18f - 4f * progress
            Level.NORMAL -> 14f - 4f * progress
            Level.HARD -> 11f - 3f * progress
        }
        p.left = p.limit
        p.over = -1f
        p.creep = CREEP_FIRST_S
        p.fog.fill(1f)
        p.grime.fill(false)
        val spots = when (level) { Level.EASY -> 0; Level.NORMAL -> min(index, 3); Level.HARD -> min(index + 1, 5) }
        repeat(spots) { blob(p, rng.nextInt(COLS), rng.nextInt(ROWS), GRIME_R) { i -> p.grime[i] = true } }
        p.dirty = true
    }

    private inline fun blob(p: Pane, col: Int, row: Int, radius: Float, action: (Int) -> Unit) {
        for (y in 0 until ROWS) for (x in 0 until COLS) {
            if (hypot((x - col).toFloat(), (y - row).toFloat()) <= radius) action(y * COLS + x)
        }
    }

    override fun onPose(slot: Int, joints: List<Joint>) {
        for (side in 0..1) {
            val shoulder = joints[PoseTopology.LEFT_SHOULDER + side]
            val elbow = joints[ELBOW + side]
            val hand = joints[PoseTopology.LEFT_HAND + side]
            val elbowSeen = elbow.visibility >= SEEN
            val hx: Float
            val hy: Float
            when {
                hand.visibility >= SEEN -> { hx = map.x(hand.x); hy = map.y(hand.y) }
                // Hand blurred away: carry on along the upper arm. A wrong guess only wipes a little extra.
                elbowSeen && shoulder.visibility >= SEEN -> {
                    hx = map.x(2f * elbow.x - shoulder.x)
                    hy = map.y(2f * elbow.y - shoulder.y)
                }
                else -> continue
            }
            val ex = if (elbowSeen) map.x(elbow.x) else hx
            val ey = if (elbowSeen) map.y(elbow.y) else hy
            val arm = arms[slot * 2 + side]
            val linked = nowNanos - arm.nanos < LINK_NANOS
            if (live && panes[slot].over < 0f) {
                if (linked) wipe(slot, arm, ex, ey, hx, hy) else wipeLine(panes[slot], ex, ey, hx, hy, 0f)
            }
            arm.ex = ex
            arm.ey = ey
            arm.hx = hx
            arm.hy = hy
            arm.nanos = nowNanos
        }
    }

    /** Fills in the sweep between two sightings of the arm, so a fast wipe leaves no stripes. */
    private fun wipe(slot: Int, from: Arm, ex: Float, ey: Float, hx: Float, hy: Float) {
        val travel = max(hypot(hx - from.hx, hy - from.hy), hypot(ex - from.ex, ey - from.ey))
        val steps = ceil(travel / (WIPE_R * 0.8f)).toInt().coerceIn(1, 24)
        val rub = min(travel / steps, WIPE_R) * RUB_PER_UNIT
        for (i in 1..steps) {
            val k = i.toFloat() / steps
            wipeLine(
                panes[slot],
                from.ex + (ex - from.ex) * k, from.ey + (ey - from.ey) * k,
                from.hx + (hx - from.hx) * k, from.hy + (hy - from.hy) * k, rub,
            )
        }
    }

    /** Clears fog along one arm position. [rub] is how much grime comes off. */
    private fun wipeLine(p: Pane, ex: Float, ey: Float, hx: Float, hy: Float, rub: Float) {
        val cw = p.w / COLS
        val ch = p.h / ROWS
        val r = WIPE_R + max(cw, ch) / 2f
        val x0 = ((min(ex, hx) - r - p.l) / cw).toInt().coerceAtLeast(0)
        val x1 = ((max(ex, hx) + r - p.l) / cw).toInt().coerceAtMost(COLS - 1)
        val y0 = ((min(ey, hy) - r - p.t) / ch).toInt().coerceAtLeast(0)
        val y1 = ((max(ey, hy) + r - p.t) / ch).toInt().coerceAtMost(ROWS - 1)
        for (y in y0..y1) for (x in x0..x1) {
            val i = y * COLS + x
            if (p.fog[i] <= 0f) continue
            if (distToSegment(p.l + (x + 0.5f) * cw, p.t + (y + 0.5f) * ch, ex, ey, hx, hy) > r) continue
            p.fog[i] = if (p.grime[i]) max(0f, p.fog[i] - rub) else 0f
            p.dirty = true
        }
    }

    override fun onTick(dt: Float) {
        for (slot in 0 until playerCount) {
            val p = panes[slot]
            if (p.over >= 0f) {
                p.over += dt
                if (p.over > SHOW_S && timeLeft > MIN_LEFT_S) open(slot, p.picture + 1)
                continue
            }
            // Nobody wipes for a player who left the picture; their clock waits too.
            if (!inView(slot)) continue
            p.left -= dt
            creep(p, dt)
            val x = p.l + p.w / 2f
            val y = p.t + p.h * 0.45f
            if (p.cleared >= DONE) {
                p.over = 0f
                p.won = true
                p.fog.fill(0f)
                p.dirty = true
                finished[slot]++
                hit(slot, 150 + (150 * p.left / p.limit).toInt(), x, y, "CLEAR")
                audio.play(Audio.Sfx.HIT)
            } else if (p.left <= 0f) {
                p.over = 0f
                p.won = false
                p.fog.fill(1f)
                p.dirty = true
                miss(slot, x, y, "FROZEN OVER")
            }
        }
    }

    /** From the second picture on, fog grows back in spots. */
    private fun creep(p: Pane, dt: Float) {
        if (level == Level.EASY || p.picture == 0) return
        p.creep -= dt
        if (p.creep > 0f) return
        p.creep = if (level == Level.HARD) 1.3f else 2f
        blob(p, rng.nextInt(COLS), rng.nextInt(ROWS), CREEP_R) { i -> if (!p.grime[i]) p.fog[i] = 1f }
        p.dirty = true
    }

    override fun hudExtra(): String {
        val total = finished.sum()
        return hudText(total) { "Pictures $total" }
    }

    override fun resultDetail(p: PlayerScore) = "${p.hits} pictures, ${p.misses} frozen over, best streak ${p.bestCombo}"

    /** Share of [slot]'s window that is clear now. */
    fun clearedShare(slot: Int): Float = panes[slot].cleared

    // ---- Drawing ----

    override fun drawWorld(c: Canvas, art: Art) {
        for (slot in 0 until playerCount) drawPane(c, art, slot)
    }

    private fun drawPane(c: Canvas, art: Art, slot: Int) {
        val p = panes[slot]
        val l = sx(p.l)
        val t = sy(p.t)
        val r = sx(p.l + p.w)
        val b = sy(p.t + p.h)
        c.save()
        c.clipRect(l, t, r, b)
        scene(c, art, order[p.picture % PICTURES], l, t, r - l, b - t)
        c.restore()
        if (p.dirty) {
            p.dirty = false
            for (i in p.fog.indices) {
                val a = (FOG_ALPHA * p.fog[i].coerceIn(0f, 1f)).toInt()
                p.pixels[i] = if (p.grime[i]) Art.withAlpha(GRIME, a) else Art.withAlpha(FOG, a)
            }
            p.bitmap.setPixels(p.pixels, 0, COLS, 0, 0, COLS, ROWS)
        }
        // A tiny picture stretched smoothly: soft fog edges for one draw call.
        art.rect.set(l, t, r, b)
        c.drawBitmap(p.bitmap, null, art.rect, fogPaint)

        val low = p.left < 4f
        val frame = when {
            p.over >= 0f -> if (p.won) Art.GOOD else Art.BAD
            playerCount > 1 -> Art.playerColor(slot)
            else -> Color.WHITE
        }
        art.outline(c, l, t, r, b, frame, art.u(1f), art.u(1f))
        if (p.over < 0f) {
            val y = t - art.u(2f)
            art.stroke.strokeWidth = art.u(1.2f)
            art.stroke.color = Art.withAlpha(Color.BLACK, 140)
            c.drawLine(l, y, r, y, art.stroke)
            art.stroke.color = if (low) Art.BAD else theme
            c.drawLine(l, y, l + (r - l) * (p.left / p.limit).coerceIn(0f, 1f), y, art.stroke)
        }
    }

    /** Simple original scenes, slightly see-through so players still see themselves. */
    private fun scene(c: Canvas, art: Art, i: Int, l: Float, t: Float, w: Float, h: Float) {
        fun paint(color: Int, alpha: Int = 200) { art.fill.color = Art.withAlpha(color, alpha) }
        fun box(x0: Float, y0: Float, x1: Float, y1: Float) = c.drawRect(l + w * x0, t + h * y0, l + w * x1, t + h * y1, art.fill)
        fun dot(x: Float, y: Float, r: Float) = c.drawCircle(l + w * x, t + h * y, h * r, art.fill)
        fun shape(vararg p: Float) {
            art.path.reset()
            for (k in p.indices step 2) {
                if (k == 0) art.path.moveTo(l + w * p[0], t + h * p[1]) else art.path.lineTo(l + w * p[k], t + h * p[k + 1])
            }
            art.path.close()
            c.drawPath(art.path, art.fill)
        }
        when (i) {
            0 -> { // Sunrise over hills
                paint(Color.rgb(253, 164, 99), 170); box(0f, 0f, 1f, 1f)
                paint(Color.rgb(254, 240, 138)); dot(0.5f, 0.55f, 0.2f)
                paint(Color.rgb(34, 120, 80)); dot(0.2f, 1.15f, 0.55f)
                paint(Color.rgb(22, 90, 66)); dot(0.8f, 1.2f, 0.62f)
            }
            1 -> { // Sailing boat
                paint(Color.rgb(125, 200, 250), 170); box(0f, 0f, 1f, 0.65f)
                paint(Color.rgb(20, 90, 170), 190); box(0f, 0.65f, 1f, 1f)
                paint(Color.WHITE, 220); shape(0.5f, 0.15f, 0.5f, 0.58f, 0.76f, 0.58f)
                paint(Color.rgb(248, 113, 113)); shape(0.47f, 0.25f, 0.47f, 0.58f, 0.28f, 0.58f)
                paint(Color.rgb(120, 70, 40)); shape(0.22f, 0.62f, 0.8f, 0.62f, 0.7f, 0.76f, 0.32f, 0.76f)
            }
            2 -> { // House at night
                paint(Color.rgb(25, 30, 80), 190); box(0f, 0f, 1f, 1f)
                paint(Color.rgb(250, 245, 210)); dot(0.8f, 0.2f, 0.1f)
                for (k in STARS.indices step 2) dot(STARS[k], STARS[k + 1], 0.012f)
                paint(Color.rgb(150, 80, 90)); box(0.28f, 0.5f, 0.68f, 1f)
                paint(Color.rgb(90, 40, 60)); shape(0.22f, 0.52f, 0.48f, 0.26f, 0.74f, 0.52f)
                paint(Color.rgb(250, 204, 21)); box(0.35f, 0.6f, 0.45f, 0.74f); box(0.52f, 0.6f, 0.62f, 0.74f)
            }
            3 -> { // Desert
                paint(Color.rgb(250, 190, 120), 180); box(0f, 0f, 1f, 1f)
                paint(Color.rgb(248, 113, 80)); dot(0.75f, 0.25f, 0.12f)
                paint(Color.rgb(214, 140, 70)); box(0f, 0.75f, 1f, 1f)
                paint(Color.rgb(40, 130, 70)); box(0.4f, 0.25f, 0.5f, 0.85f)
                box(0.26f, 0.5f, 0.42f, 0.58f); box(0.26f, 0.36f, 0.32f, 0.58f)
                box(0.48f, 0.42f, 0.64f, 0.5f); box(0.58f, 0.28f, 0.64f, 0.5f)
            }
            4 -> { // Hot-air balloon
                paint(Color.rgb(150, 215, 250), 170); box(0f, 0f, 1f, 1f)
                paint(Color.WHITE, 200); dot(0.18f, 0.7f, 0.08f); dot(0.26f, 0.68f, 0.1f); dot(0.82f, 0.3f, 0.09f); dot(0.9f, 0.32f, 0.07f)
                paint(Color.rgb(239, 68, 68)); dot(0.52f, 0.38f, 0.26f)
                paint(Art.ACCENT); shape(0.46f, 0.13f, 0.58f, 0.13f, 0.56f, 0.64f, 0.48f, 0.64f)
                paint(Color.rgb(120, 70, 40)); box(0.47f, 0.76f, 0.57f, 0.87f)
            }
            else -> { // Fish
                paint(Color.rgb(14, 100, 150), 190); box(0f, 0f, 1f, 1f)
                paint(Color.rgb(251, 146, 60)); dot(0.48f, 0.5f, 0.22f); shape(0.6f, 0.5f, 0.82f, 0.3f, 0.82f, 0.7f)
                paint(Color.WHITE, 230); dot(0.4f, 0.44f, 0.05f)
                paint(Color.BLACK, 230); dot(0.39f, 0.44f, 0.022f)
                paint(Color.WHITE, 120); dot(0.2f, 0.35f, 0.03f); dot(0.16f, 0.22f, 0.04f); dot(0.24f, 0.12f, 0.025f)
            }
        }
    }

    override fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float) {
        val l = cx - size * 0.45f
        val top = cy - size * 0.38f
        val w = size * 0.9f
        val h = size * 0.76f
        c.save()
        c.clipRect(l, top, l + w, top + h)
        scene(c, art, 0, l, top, w, h)
        val edge = cx + sin(t * 2f) * size * 0.25f
        art.fill.color = Art.withAlpha(FOG, 235)
        c.drawRect(edge, top, l + w, top + h, art.fill)
        c.restore()
        art.outline(c, l, top, l + w, top + h, Color.WHITE, size * 0.04f, size * 0.04f)
        art.stroke.color = Art.ACCENT
        art.stroke.strokeWidth = size * 0.1f
        c.drawLine(edge, cy - size * 0.16f, edge + size * 0.08f, cy + size * 0.22f, art.stroke)
    }

    private companion object {
        const val COLS = 24
        const val ROWS = 18
        const val PICTURES = 6
        const val ELBOW = 13
        const val SEEN = 0.2f
        const val LINK_NANOS = 250_000_000L
        /** Half the width an arm wipes, in screen heights. */
        const val WIPE_R = 0.035f
        /** Grime removed per screen height the arm travels over it. */
        const val RUB_PER_UNIT = 6f
        const val CLEAR_BELOW = 0.05f
        /** Share of the window that counts as finished: nobody should hunt for the last speck. */
        const val DONE = 0.9f
        const val SHOW_S = 1.1f
        const val MIN_LEFT_S = 3f
        const val GRIME_R = 1.8f
        const val CREEP_R = 1.6f
        const val CREEP_FIRST_S = 3f
        const val MARGIN = 0.03f
        const val TOP = 0.23f
        const val MIN_HEIGHT = 0.3f
        const val FOG_ALPHA = 238
        val FOG = Color.rgb(214, 226, 236)
        val GRIME = Color.rgb(84, 74, 66)
        val STARS = floatArrayOf(0.1f, 0.15f, 0.25f, 0.3f, 0.42f, 0.1f, 0.6f, 0.2f, 0.9f, 0.45f, 0.14f, 0.5f)
    }
}
