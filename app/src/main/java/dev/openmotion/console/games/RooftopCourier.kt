package dev.openmotion.console.games

import android.graphics.Canvas
import android.graphics.Color
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.Joint
import dev.openmotion.console.MotionGame
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * A run across the rooftops: signs and beams rush in, and the player leans or ducks out of their way,
 * grabbing parcels in between. Both players run the same course, each in their own lane.
 *
 * Obstacles are visible for [LEAD_S] and judged over a window around their arrival, corrected for
 * camera and TV delay, so it is about moving in time, not about reflexes.
 */
class RooftopCourier : MotionGame(
    id = "rooftop_courier",
    title = "Rooftop Courier",
    tagline = "Lean and duck across the roofs",
    howTo = "Lean away from signs, duck under beams, and grab parcels with your hands.",
    theme = Color.rgb(192, 132, 252),
) {
    enum class Dodge(val label: String) { LEFT("LEAN LEFT"), RIGHT("LEAN RIGHT"), DUCK("DUCK") }

    private class Obstacle(val dodge: Dodge, var at: Float) {
        /** Best dodge per player inside the judging window; 1 is just enough. */
        val best = FloatArray(MAX_SLOTS)
        val seen = BooleanArray(MAX_SLOTS)
        var resolved = false
        val color = IntArray(MAX_SLOTS) { SIGN }
    }

    /** [side] is -1 left or 1 right, [height] is up from the shoulders; both in arm's reaches. */
    private class Parcel(val slot: Int, var at: Float, val side: Int, val height: Float) {
        var x = 0f
        var y = 0f
        var placed = false
    }

    private val stances = Array(MAX_SLOTS) { Stance() }
    private var settling = true
    private val obstacles = ArrayDeque<Obstacle>()
    private val parcels = ArrayList<Parcel>()
    private val grabbed = IntArray(MAX_SLOTS)
    private var nextAt = 0f
    private var last: Dodge? = null
    private var streak = 0

    override fun onRoundStart() {
        stances.forEach { it.reset() }
        settling = true
        obstacles.clear()
        parcels.clear()
        grabbed.fill(0)
        nextAt = LEAD_S
        last = null
        streak = 0
    }

    override fun onPlay() { settling = false }

    /** After a break people stand somewhere else. */
    override fun onPausedChanged(paused: Boolean) {
        settling = paused
        if (paused) makeRoom()
    }

    /**
     * Moves the course back so that it starts again with a clear stretch. Someone still ducking under an
     * obstacle right in front of them would otherwise have that taken for their normal stance.
     */
    private fun makeRoom() {
        val next = obstacles.firstOrNull { !it.resolved } ?: return
        val delay = RUN_UP_S - (next.at - elapsed)
        if (delay <= 0f) return
        val end = roundSeconds - 0.5f
        for (o in obstacles) if (!o.resolved) {
            o.at += delay
            o.seen.fill(false)
            o.best.fill(0f)
        }
        for (p in parcels) {
            p.at += delay
            p.placed = false
        }
        nextAt += delay
        obstacles.removeAll { !it.resolved && it.at >= end }
        parcels.removeAll { it.at >= end }
    }

    override fun onPose(slot: Int, joints: List<Joint>) {
        val stance = stances[slot]
        stance.update(joints, map, nowNanos, if (settling) Stance.Mode.SETTLE else Stance.Mode.FOLLOW)
        if (settling || stance.seenNanos != nowNanos) return
        for (o in obstacles) {
            if (o.resolved || playerTime() !in o.at - EARLY_S..o.at + LATE_S) continue
            o.seen[slot] = true
            o.best[slot] = max(o.best[slot], amount(stance, o.dodge))
        }
    }

    /** The moment on the course the player's current pose was a reaction to. */
    private fun playerTime() = elapsed - inputLag

    private fun amount(st: Stance, d: Dodge): Float = when (d) {
        Dodge.LEFT -> -st.lean / leanNeeded
        Dodge.RIGHT -> st.lean / leanNeeded
        Dodge.DUCK -> st.drop / duckNeeded
    }

    /** In shoulder widths. */
    private val leanNeeded get() = when (level) { Level.EASY -> 0.4f; Level.NORMAL -> 0.5f; Level.HARD -> 0.6f }
    private val duckNeeded get() = when (level) { Level.EASY -> 0.3f; Level.NORMAL -> 0.4f; Level.HARD -> 0.5f }

    override fun onTick(dt: Float) {
        while (nextAt <= elapsed + LEAD_S && nextAt < roundSeconds - 0.5f) addObstacle()
        for (o in obstacles) if (!o.resolved && playerTime() > o.at + LATE_S) resolve(o)
        while (obstacles.isNotEmpty() && obstacles.first().let { it.resolved && elapsed > it.at + GONE_S }) obstacles.removeFirst()
        parcels.removeAll { p ->
            if (!p.placed && elapsed >= p.at - GRAB_EARLY_S) place(p)
            when {
                p.placed && handNear(p.slot, p.x, p.y, PARCEL_R + HAND_R) -> {
                    grabbed[p.slot]++
                    score(p.slot).score += PARCEL_POINTS
                    popup(p.x, p.y, "+$PARCEL_POINTS", Art.ACCENT, 3.6f)
                    audio.play(Audio.Sfx.POP)
                    true
                }
                else -> elapsed > p.at + GRAB_LATE_S
            }
        }
    }

    private fun addObstacle() {
        val progress = (nextAt / roundSeconds).coerceIn(0f, 1f)
        val options = Dodge.entries.filter { streak < MAX_REPEAT || it != last }
        val dodge = options[rng.nextInt(options.size)]
        streak = if (dodge == last) streak + 1 else 1
        last = dodge
        obstacles.addLast(Obstacle(dodge, nextAt))
        val gap = when (level) {
            Level.EASY -> 2.7f - 0.6f * progress
            Level.NORMAL -> 2.3f - 0.7f * progress
            Level.HARD -> 1.9f - 0.6f * progress
        }
        // A parcel halfway to the next obstacle, when there is time to reach for it.
        if (gap >= PARCEL_GAP_S && rng.nextFloat() < 0.7f) {
            val side = if (rng.nextBoolean()) 1 else -1
            val height = -0.2f + rng.nextFloat() * 0.8f
            for (slot in 0 until playerCount) parcels.add(Parcel(slot, nextAt + gap / 2f, side, height))
        }
        nextAt += gap
    }

    /** Fixes a parcel within reach of where the player is now. */
    private fun place(p: Parcel) {
        p.x = parcelX(p)
        p.y = parcelY(p)
        p.placed = true
    }

    private fun parcelX(p: Parcel) = if (p.placed) p.x else
        (body(p.slot).cx + p.side * reach(p.slot) * 0.75f).coerceIn(laneLeft(p.slot) + PARCEL_R, laneLeft(p.slot) + laneWidth - PARCEL_R)

    private fun parcelY(p: Parcel) = if (p.placed) p.y else
        (body(p.slot).shoulderY - p.height * reach(p.slot)).coerceIn(0.24f, 0.9f)

    private fun resolve(o: Obstacle) {
        o.resolved = true
        var cleared = false
        for (p in players) {
            // Lost by the camera while it passed: nobody's fault, no verdict.
            if (!o.seen[p.slot]) continue
            val x = homeX(p.slot)
            if (o.best[p.slot] >= 1f) {
                cleared = true
                o.color[p.slot] = Art.GOOD
                val clean = o.best[p.slot] >= CLEAN
                hit(p.slot, if (clean) 150 else 100, x, 0.62f, if (clean) "CLEAN" else "SAFE")
            } else {
                o.color[p.slot] = Art.BAD
                miss(p.slot, x, 0.62f, "BONK")
            }
        }
        if (cleared) audio.play(Audio.Sfx.HIT)
    }

    /** What is coming next and in how many seconds, as the player should act on it. */
    fun nextDodge(): Pair<Dodge, Float>? = obstacles.firstOrNull { !it.resolved }?.let { it.dodge to it.at - elapsed }

    /** Parcels within reach now; see [nextDodge] for the obstacles. */
    override fun cues(slot: Int): List<Cue> =
        parcels.filter { it.slot == slot && it.placed }.map { Cue(it, it.x, it.y, it.at + GRAB_LATE_S - elapsed) }

    // ---- Drawing ----

    private val laneWidth get() = aspect / playerCount
    private fun laneLeft(slot: Int) = laneWidth * slot
    private fun homeX(slot: Int) = stances[slot].let { if (it.seenNanos == 0L) body(slot).cx else it.homeX }

    /** Size of something [remaining] seconds away, relative to its size on arrival. */
    private fun scaleAt(remaining: Float) = 1f / (1f + max(remaining, -0.3f) * 1.8f)

    override fun hudExtra(): String {
        val total = grabbed.sum()
        return hudText(total) { "Parcels $total" }
    }

    override fun resultDetail(p: PlayerScore) = "${p.hits} dodged, ${p.misses} hits taken, ${grabbed[p.slot]} parcels"

    override fun drawWorld(c: Canvas, art: Art) {
        for (slot in 0 until playerCount) {
            val left = laneLeft(slot)
            c.save()
            c.clipRect(sx(left), sy(0f), sx(left + laneWidth), sy(1f))
            drawRoof(c, art, slot)
            // Farthest first, so nearer things cover them.
            for (i in obstacles.indices.reversed()) drawObstacle(c, art, slot, obstacles[i])
            for (p in parcels) if (p.slot == slot) drawParcel(c, art, p)
            drawCue(c, art, slot)
            c.restore()
        }
        if (playerCount > 1) {
            art.stroke.color = Art.withAlpha(Color.WHITE, 90)
            art.stroke.strokeWidth = art.u(0.4f)
            c.drawLine(sx(aspect / 2f), sy(0f), sx(aspect / 2f), sy(1f), art.stroke)
        }
    }

    /** Roof edges running to the horizon, with seams rushing past. */
    private fun drawRoof(c: Canvas, art: Art, slot: Int) {
        val vx = laneLeft(slot) + laneWidth / 2f
        art.stroke.color = Art.withAlpha(theme, 130)
        art.stroke.strokeWidth = art.u(0.5f)
        for (side in -1..1 step 2) c.drawLine(sx(vx), sy(HORIZON), sx(vx + side * laneWidth * 0.55f), sy(1.05f), art.stroke)
        val phase = if (phase == Phase.PLAYING) elapsed % SEAM_S else 0f
        for (i in 0 until SEAMS) {
            val e = scaleAt(i * SEAM_S - phase)
            if (e > 1.1f) continue
            val y = HORIZON + (1.05f - HORIZON) * e
            val half = laneWidth * 0.55f * e
            art.stroke.color = Art.withAlpha(theme, (150 * e).toInt())
            c.drawLine(sx(vx - half), sy(y), sx(vx + half), sy(y), art.stroke)
        }
    }

    private fun drawObstacle(c: Canvas, art: Art, slot: Int, o: Obstacle) {
        val remaining = o.at - elapsed
        val e = scaleAt(remaining)
        val fade = if (remaining >= 0f) 1f else (1f + remaining / GONE_S).coerceIn(0f, 1f)
        if (fade <= 0f) return
        val st = stances[slot]
        val hx = homeX(slot)
        val w = st.homeW
        val left = laneLeft(slot)
        // Full-size edges: exactly where the shoulders (or, ducking, the top of the head) must get past.
        val l: Float
        val r: Float
        val t: Float
        val b: Float
        when (o.dodge) {
            Dodge.LEFT -> { l = hx - leanNeeded * w; r = left + laneWidth * 1.2f; t = 0.1f; b = 1.05f }
            Dodge.RIGHT -> { l = left - laneWidth * 0.2f; r = hx + leanNeeded * w; t = 0.1f; b = 1.05f }
            Dodge.DUCK -> {
                val edge = (if (st.seenNanos == 0L) body(slot).shoulderY else st.homeY) + (duckNeeded - HEAD_W) * w
                l = left - laneWidth * 0.2f; r = left + laneWidth * 1.2f; t = -0.2f; b = max(edge, 0.12f)
            }
        }
        val vx = left + laneWidth / 2f
        val sl = sx(vx + (l - vx) * e)
        val sr = sx(vx + (r - vx) * e)
        val stp = sy(HORIZON + (t - HORIZON) * e)
        val sb = sy(HORIZON + (b - HORIZON) * e)
        val near = ((e - 0.15f) / 0.85f).coerceIn(0f, 1f)
        val color = o.color[slot]
        art.fill.color = Art.withAlpha(color, ((70 + 90 * near) * fade).toInt())
        c.drawRect(sl, stp, sr, sb, art.fill)
        art.stroke.color = Art.withAlpha(Color.WHITE, ((90 + 160 * near) * fade).toInt())
        art.stroke.strokeWidth = art.u(0.3f + 0.7f * near)
        c.drawRect(sl, stp, sr, sb, art.stroke)
    }

    private fun drawParcel(c: Canvas, art: Art, p: Parcel) {
        val e = min(scaleAt(p.at - GRAB_EARLY_S - elapsed), 1f)
        val vx = laneLeft(p.slot) + laneWidth / 2f
        val x = sx(vx + (parcelX(p) - vx) * e)
        val y = sy(HORIZON + (parcelY(p) - HORIZON) * e)
        val r = PARCEL_R * s * e
        if (p.placed) {
            art.fill.color = Art.withAlpha(Art.ACCENT, 70)
            c.drawCircle(x, y, r * (1.6f + 0.15f * sin(elapsed * 12f)), art.fill)
        }
        drawBox(c, art, x, y, r)
    }

    private fun drawBox(c: Canvas, art: Art, x: Float, y: Float, r: Float) {
        art.panel(c, x - r, y - r * 0.8f, x + r, y + r * 0.8f, BOX, r * 0.2f)
        art.fill.color = Art.ACCENT
        c.drawRect(x - r * 0.18f, y - r * 0.8f, x + r * 0.18f, y + r * 0.8f, art.fill)
    }

    /** Which way to move next; green once the player is far enough. */
    private fun drawCue(c: Canvas, art: Art, slot: Int) {
        val o = obstacles.firstOrNull { !it.resolved } ?: return
        if (o.at - elapsed > CUE_S || phase != Phase.PLAYING) return
        val color = if (amount(stances[slot], o.dodge) >= 1f) Art.GOOD else Color.WHITE
        val edge = min(0.2f, laneWidth / 2f)
        val x = sx(homeX(slot).coerceIn(laneLeft(slot) + edge, laneLeft(slot) + laneWidth - edge))
        val y = sy(0.27f)
        art.title(c, o.dodge.label, x, y, art.u(5f), color)
        val dx = when (o.dodge) { Dodge.LEFT -> -1f; Dodge.RIGHT -> 1f; Dodge.DUCK -> 0f }
        art.arrow(c, x + dx * art.u(3f), y + art.u(5f), dx, if (dx == 0f) 1f else 0f, art.u(3f), color)
    }

    override fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float) {
        val lean = sin(t * 2.5f)
        art.fill.color = Art.withAlpha(SIGN, 230)
        val edge = size * 0.12f
        c.drawRect(cx - size * 0.5f, cy - size * 0.4f, cx - edge, cy + size * 0.4f, art.fill)
        art.stroke.color = Color.WHITE
        art.stroke.strokeWidth = size * 0.06f
        val hipX = cx + size * 0.12f
        val topX = hipX + size * (0.14f + 0.06f * lean)
        c.drawLine(hipX, cy + size * 0.1f, topX, cy - size * 0.16f, art.stroke)
        c.drawLine(hipX, cy + size * 0.1f, hipX - size * 0.08f, cy + size * 0.38f, art.stroke)
        c.drawLine(hipX, cy + size * 0.1f, hipX + size * 0.12f, cy + size * 0.38f, art.stroke)
        c.drawLine(topX, cy - size * 0.12f, topX + size * 0.16f, cy + size * 0.02f, art.stroke)
        art.fill.color = Color.WHITE
        c.drawCircle(topX + size * 0.04f, cy - size * 0.28f, size * 0.08f, art.fill)
        drawBox(c, art, topX + size * 0.2f, cy + size * 0.06f, size * 0.09f)
    }

    private companion object {
        val SIGN = Color.rgb(129, 90, 213)
        val BOX = Color.rgb(180, 120, 70)
        /** Seconds an obstacle is visible before it arrives. */
        const val LEAD_S = 3f
        /** Clear course after a break. */
        const val RUN_UP_S = 1.6f
        const val CUE_S = 1.8f
        /** Being clear at any moment in this window around the arrival counts. */
        const val EARLY_S = 0.3f
        const val LATE_S = 0.12f
        /** Fully past, no longer drawn; after the verdict even at the longest input lag. */
        const val GONE_S = 0.35f
        /** Dodging this much more than needed is a clean pass. */
        const val CLEAN = 1.4f
        const val MAX_REPEAT = 2
        const val HORIZON = 0.38f
        const val SEAM_S = 0.5f
        const val SEAMS = 7
        /** Top of the head above the shoulders, in shoulder widths. */
        const val HEAD_W = 1.1f
        const val PARCEL_R = 0.05f
        const val HAND_R = 0.035f
        const val PARCEL_POINTS = 40
        const val PARCEL_GAP_S = 1.6f
        const val GRAB_EARLY_S = 0.35f
        const val GRAB_LATE_S = 0.6f
    }
}
