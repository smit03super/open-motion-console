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
 * forearm wipes, so it does not depend on the exact hand position. Fog thins with every stroke (one on
 * Easy, more above that), grime needs rubbing, and later on the fog creeps back. Above Easy a moth sleeps
 * on the glass: a hand that touches it scares it off and fogs up the spot, so wild waving does not pay.
 * Two players race, each on a window of their own.
 */
class FogPainters : MotionGame(
    id = "fog_painters",
    title = "Fog Painters",
    tagline = "Wipe the window, find the picture",
    howTo = "Sweep your arms to clear the fog. Rub the dark spots. If a moth lands, do not touch it!",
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
        val moth = Moth()
        val bitmap: Bitmap = Bitmap.createBitmap(COLS, ROWS, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(COLS * ROWS)

        val cleared: Float get() = fog.count { it <= CLEAR_BELOW }.toFloat() / fog.size
    }

    /** Sleeps somewhere on the glass; flies to a new spot when touched. */
    private class Moth {
        var there = false
        var x = 0f
        var y = 0f
        var fromX = 0f
        var fromY = 0f
        var age = 0f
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
        for (slot in 0 until playerCount) open(slot, 0)
    }

    override fun onPausedChanged(paused: Boolean) { live = !paused }

    /** Puts the window within reach of where the player stands now. */
    private fun place(slot: Int, p: Pane) {
        val b = body(slot)
        val reach = reach(slot)
        val laneW = aspect / playerCount
        p.w = reach * 1.6f
        p.l = (b.cx - p.w / 2f).coerceIn(laneW * slot + MARGIN, max(laneW * (slot + 1) - MARGIN - p.w, laneW * slot + MARGIN))
        p.t = max(b.shoulderY - reach * 0.75f, TOP)
        p.h = min(b.shoulderY + reach * 0.6f, 0.95f) - p.t
        // Someone very low or high in the picture still gets a window worth wiping, but never one their
        // arms are too short for.
        val least = min(MIN_HEIGHT, reach * 0.9f)
        if (p.h < least) {
            p.h = least
            p.t = min(p.t, 0.95f - least)
        }
    }

    /** A fresh window with picture number [index] of the round. */
    private fun open(slot: Int, index: Int) {
        val p = panes[slot]
        place(slot, p)
        p.picture = index
        val progress = (elapsed / roundSeconds).coerceIn(0f, 1f)
        p.limit = when (level) {
            Level.EASY -> 16f - 3f * progress
            Level.NORMAL -> 13f - 3f * progress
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
        p.moth.there = level == Level.HARD || level == Level.NORMAL && index > 0
        if (p.moth.there) {
            // Comes in from above.
            p.moth.x = p.l + p.w / 2f
            p.moth.y = p.t - 0.1f
            settle(slot, p)
        }
    }

    /** Lands the moth on a spot away from the player's hands, and clears the glass under it. */
    private fun settle(slot: Int, p: Pane) {
        val moth = p.moth
        moth.fromX = moth.x
        moth.fromY = moth.y
        moth.age = 0f
        for (i in 0 until 12) {
            moth.x = p.l + p.w * (0.12f + 0.76f * rng.nextFloat())
            moth.y = p.t + p.h * (0.15f + 0.7f * rng.nextFloat())
            if (!handNear(slot, moth.x, moth.y, 0.15f)) break
        }
        blobAt(p, moth.x, moth.y, 2.5f) { i -> p.fog[i] = 0f }
    }

    private inline fun blobAt(p: Pane, x: Float, y: Float, radius: Float, action: (Int) -> Unit) =
        blob(p, ((x - p.l) / p.w * COLS).toInt(), ((y - p.t) / p.h * ROWS).toInt(), radius, action)

    /** The hand went from (x0, y0) to (x1, y1). */
    private fun wake(slot: Int, p: Pane, x0: Float, y0: Float, x1: Float, y1: Float) {
        val moth = p.moth
        if (!moth.there || moth.age < MOTH_SETTLES_S || distToSegment(moth.x, moth.y, x0, y0, x1, y1) > MOTH_R) return
        blobAt(p, moth.x, moth.y, MOTH_FOG_R) { i -> p.fog[i] = 1f }
        p.dirty = true
        popup(moth.x, moth.y, "SHOO!", Art.BAD, 3.6f)
        audio.play(Audio.Sfx.BLOCK)
        settle(slot, p)
    }

    private inline fun blob(p: Pane, col: Int, row: Int, radius: Float, action: (Int) -> Unit) {
        for (y in 0 until ROWS) for (x in 0 until COLS) {
            if (hypot((x - col).toFloat(), (y - row).toFloat()) <= radius) action(y * COLS + x)
        }
    }

    override fun onPose(slot: Int, joints: List<Joint>) {
        if (phase == Phase.COUNTDOWN) place(slot, panes[slot])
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
                // Trembling is not wiping: slow strokes add up until they count.
                if (linked && max(hypot(hx - arm.hx, hy - arm.hy), hypot(ex - arm.ex, ey - arm.ey)) < STILL) {
                    arm.nanos = nowNanos
                    continue
                }
                if (linked) {
                    wipe(slot, arm, ex, ey, hx, hy)
                    wake(slot, panes[slot], arm.hx, arm.hy, hx, hy)
                }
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
        val rub = min(travel / steps, WIPE_R)
        for (i in 1..steps) {
            val k = i.toFloat() / steps
            wipeLine(
                panes[slot],
                from.ex + (ex - from.ex) * k, from.ey + (ey - from.ey) * k,
                from.hx + (hx - from.hx) * k, from.hy + (hy - from.hy) * k, rub,
            )
        }
    }

    /** Clears fog along one arm position. [rub] is how far the arm came. */
    private fun wipeLine(p: Pane, ex: Float, ey: Float, hx: Float, hy: Float, rub: Float) {
        val perUnit = when (level) { Level.EASY -> 12f; Level.NORMAL -> 7f; Level.HARD -> 5f }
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
            p.fog[i] = max(0f, p.fog[i] - rub * if (p.grime[i]) GRIME_PER_UNIT else perUnit)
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
            p.moth.age += dt
            creep(p, dt)
            val x = p.l + p.w / 2f
            val y = p.t + p.h * 0.45f
            if (p.cleared >= DONE) {
                p.over = 0f
                p.won = true
                p.fog.fill(0f)
                p.dirty = true
                finished[slot]++
                val base = when (level) { Level.EASY -> 120; Level.NORMAL -> 200; Level.HARD -> 300 }
                hit(slot, base + (base * p.left / p.limit).toInt(), x, y, "CLEAR")
                audio.play(Audio.Sfx.HIT)
            } else if (p.left <= 0f) {
                val share = p.cleared
                p.over = 0f
                p.won = false
                p.fog.fill(1f)
                p.dirty = true
                miss(slot, x, y, "FROZEN OVER")
                if (share >= PART) {
                    val points = (100 * share).toInt()
                    score(slot).score += points
                    popup(x, y + 0.07f, "+$points for trying", Color.WHITE, 3f)
                }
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

    /** Every cell of the window that still needs wiping. */
    override fun cues(slot: Int): List<Cue> {
        val p = panes[slot]
        if (p.over >= 0f) return emptyList()
        val moth = if (p.moth.there) listOf(Cue(p.moth, p.moth.x, p.moth.y, 0f, avoid = true)) else emptyList()
        return moth + p.fog.indices.filter { p.fog[it] > CLEAR_BELOW }.map {
            Cue(it, p.l + (it % COLS + 0.5f) * p.w / COLS, p.t + (it / COLS + 0.5f) * p.h / ROWS, p.left)
        }
    }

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

        if (p.moth.there && p.over < 0f && phase == Phase.PLAYING) drawMoth(c, art, p.moth)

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

    private fun drawMoth(c: Canvas, art: Art, m: Moth) {
        val k = (m.age / MOTH_FLIGHT_S).coerceAtMost(1f)
        val flying = k < 1f
        val x = sx(m.fromX + (m.x - m.fromX) * k)
        val y = sy(m.fromY + (m.y - m.fromY) * k - sin(k * Math.PI.toFloat()) * 0.05f)
        val r = MOTH_R * s
        // Wings beat in the air and breathe on the glass.
        val open = if (flying) 0.55f + 0.45f * sin(m.age * 45f) else 0.9f + 0.1f * sin(m.age * 2f)
        for (side in -1..1 step 2) {
            art.path.reset()
            art.path.moveTo(x, y - r * 0.35f)
            art.path.lineTo(x + side * r * 1.15f * open, y - r * 0.75f)
            art.path.lineTo(x + side * r * 0.95f * open, y + r * 0.35f)
            art.path.lineTo(x, y + r * 0.45f)
            art.path.close()
            art.fill.color = MOTH_WING
            c.drawPath(art.path, art.fill)
            art.fill.color = MOTH_SPOT
            c.drawCircle(x + side * r * 0.62f * open, y - r * 0.28f, r * 0.17f, art.fill)
        }
        art.fill.color = MOTH_SPOT
        c.drawRoundRect(x - r * 0.12f, y - r * 0.5f, x + r * 0.12f, y + r * 0.6f, r * 0.12f, r * 0.12f, art.fill)
        if (!flying) art.center(c, "z", x + r * 0.9f, y - r * (0.9f + 0.2f * sin(m.age * 2f)), r * 0.8f, Color.WHITE)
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
            5 -> { // Lighthouse
                paint(Color.rgb(60, 60, 120), 190); box(0f, 0f, 1f, 0.75f)
                paint(Color.rgb(254, 240, 138), 130); shape(0.5f, 0.24f, 1f, 0.08f, 1f, 0.44f)
                paint(Color.rgb(15, 60, 110), 200); box(0f, 0.75f, 1f, 1f)
                paint(Color.WHITE, 220); shape(0.43f, 0.3f, 0.57f, 0.3f, 0.61f, 0.85f, 0.39f, 0.85f)
                paint(Color.rgb(239, 68, 68)); box(0.42f, 0.42f, 0.58f, 0.52f); box(0.4f, 0.64f, 0.6f, 0.74f)
                paint(Color.rgb(250, 204, 21)); box(0.45f, 0.19f, 0.55f, 0.3f)
                paint(Color.rgb(90, 80, 80)); dot(0.5f, 1.05f, 0.22f)
            }
            6 -> { // Snowman
                paint(Color.rgb(110, 170, 220), 180); box(0f, 0f, 1f, 1f)
                paint(Color.WHITE, 220); box(0f, 0.82f, 1f, 1f); dot(0.5f, 0.7f, 0.2f); dot(0.5f, 0.42f, 0.14f)
                for (k in STARS.indices step 2) dot(STARS[k], STARS[k + 1], 0.018f)
                paint(Color.rgb(40, 40, 60), 230); box(0.4f, 0.25f, 0.6f, 0.3f); box(0.44f, 0.12f, 0.56f, 0.26f)
                dot(0.475f, 0.4f, 0.016f); dot(0.525f, 0.4f, 0.016f)
                paint(Color.rgb(249, 115, 22), 230); shape(0.5f, 0.43f, 0.5f, 0.46f, 0.6f, 0.455f)
            }
            7 -> { // Rocket
                paint(Color.rgb(30, 20, 60), 200); box(0f, 0f, 1f, 1f)
                paint(Color.rgb(250, 245, 210)); for (k in STARS.indices step 2) dot(STARS[k], STARS[k + 1], 0.014f)
                paint(Color.rgb(170, 130, 220)); dot(0.85f, 0.8f, 0.16f)
                paint(Color.rgb(249, 115, 22)); shape(0.45f, 0.7f, 0.55f, 0.7f, 0.5f, 0.92f)
                paint(Color.rgb(239, 68, 68)); shape(0.43f, 0.5f, 0.34f, 0.74f, 0.43f, 0.7f); shape(0.57f, 0.5f, 0.66f, 0.74f, 0.57f, 0.7f)
                paint(Color.WHITE, 230); box(0.43f, 0.32f, 0.57f, 0.72f); shape(0.43f, 0.32f, 0.5f, 0.12f, 0.57f, 0.32f)
                paint(Color.rgb(56, 189, 248)); dot(0.5f, 0.42f, 0.045f)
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
        const val PICTURES = 9
        const val ELBOW = 13
        const val SEEN = 0.2f
        const val LINK_NANOS = 250_000_000L
        /** Half the width an arm wipes, in screen heights. */
        const val WIPE_R = 0.035f
        /** Arm movement below this, in screen heights, is trembling. */
        const val STILL = 0.012f
        /** Grime removed per screen height the arm travels over it. */
        const val GRIME_PER_UNIT = 2.2f
        /** An unfinished picture at least this clear still earns something. */
        const val PART = 0.3f
        const val CLEAR_BELOW = 0.05f
        /** Share of the window that counts as finished: nobody should hunt for the last speck. */
        const val DONE = 0.9f
        const val SHOW_S = 1.1f
        const val MIN_LEFT_S = 3f
        const val GRIME_R = 2.2f
        const val CREEP_R = 1.6f
        const val CREEP_FIRST_S = 3f
        /** How near a hand wakes the moth, and the fog it leaves, in cells. */
        const val MOTH_R = 0.045f
        const val MOTH_FOG_R = 4.5f
        const val MOTH_FLIGHT_S = 0.6f
        /** After landing it cannot be woken for a moment: hands need time to see it. */
        const val MOTH_SETTLES_S = 1.2f
        val MOTH_WING = Color.rgb(196, 160, 110)
        val MOTH_SPOT = Color.rgb(84, 52, 30)
        const val MARGIN = 0.03f
        const val TOP = 0.23f
        const val MIN_HEIGHT = 0.3f
        const val FOG_ALPHA = 238
        val FOG = Color.rgb(214, 226, 236)
        val GRIME = Color.rgb(84, 74, 66)
        val STARS = floatArrayOf(0.1f, 0.15f, 0.25f, 0.3f, 0.42f, 0.1f, 0.6f, 0.2f, 0.9f, 0.45f, 0.14f, 0.5f)
    }
}
