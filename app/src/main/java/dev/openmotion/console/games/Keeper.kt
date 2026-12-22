package dev.openmotion.console.games

import android.graphics.Canvas
import android.graphics.Color
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.MotionGame
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Goalkeeper: a glove marks where each shot will land; have a hand there when the ball arrives.
 * With two players each keeps their own goal and faces the same number of shots.
 */
class Keeper : MotionGame(
    id = "keeper",
    title = "Keeper",
    tagline = "Save every shot",
    howTo = "Put a hand on the circle before the ball gets there, and hold it.",
    theme = Color.rgb(74, 222, 128),
) {
    private class Ball(
        val owner: Int, val fromX: Float, val fromY: Float, val toX: Float, val toY: Float,
        val flight: Float, val curve: Float,
    ) {
        var t = 0f
        var saved = false
        var covered = false
        var outVx = 0f
        var outVy = 0f
        var x = fromX
        var y = fromY
        var after = 0f
    }

    private val balls = ArrayList<Ball>()
    private var shotTimer = 0f
    private var lastSide = 1
    private val netShake = FloatArray(MAX_SLOTS)

    private val catchR: Float
        get() = BALL_R + when (level) { Level.EASY -> 0.075f; Level.NORMAL -> 0.055f; Level.HARD -> 0.03f }

    override fun onRoundStart() {
        balls.clear()
        shotTimer = 0.4f
        lastSide = 1
        netShake.fill(0f)
    }

    override fun onTick(dt: Float) {
        val progress = (elapsed / roundSeconds).coerceIn(0f, 1f)
        val flight = when (level) {
            Level.EASY -> 2.1f - 0.4f * progress
            Level.NORMAL -> 1.8f - 0.55f * progress
            Level.HARD -> 1.3f - 0.5f * progress
        }
        shotTimer -= dt
        // The last shots always get to land before the whistle.
        if (shotTimer <= 0f && timeLeft > flight + 0.2f) {
            shotTimer = when (level) {
                Level.EASY -> 2f - 0.6f * progress
                Level.NORMAL -> 1.7f - 0.65f * progress
                Level.HARD -> 1.4f - 0.7f * progress
            }
            lastSide = if (rng.nextFloat() < 0.65f) -lastSide else lastSide
            val double = level == Level.HARD && progress > 0.5f && rng.nextFloat() < 0.25f
            for (slot in 0 until playerCount) {
                shoot(slot, lastSide, flight, progress)
                if (double) shoot(slot, -lastSide, flight, progress)
            }
        }
        for (i in netShake.indices) netShake[i] = max(0f, netShake[i] - dt * 3f)
        balls.removeAll { step(it, dt) }
    }

    /** Moves one ball; true when it is finished. */
    private fun step(b: Ball, dt: Float): Boolean {
        if (b.saved) {
            b.after += dt
            b.x += b.outVx * dt
            b.y += b.outVy * dt
            b.outVy += 1.5f * dt
            return b.after > 1f
        }
        b.t += dt / b.flight
        val p = b.t.coerceAtMost(1f)
        val e = p * p
        b.x = b.fromX + (b.toX - b.fromX) * e + sin(p * Math.PI.toFloat()) * b.curve
        b.y = b.fromY + (b.toY - b.fromY) * e
        b.covered = handNear(b.owner, b.toX, b.toY, catchR)
        if (b.t >= ARRIVED && b.covered) {
            save(b)
        } else if ((b.t - 1f) * b.flight >= LATE_S + inputLag) {
            netShake[b.owner] = 1f
            miss(b.owner, b.toX, b.toY, "GOAL")
            return true
        }
        return false
    }

    private fun save(b: Ball) {
        b.saved = true
        b.outVx = (b.toX - body(b.owner).cx) * 2.5f
        b.outVy = -0.8f
        val perfect = handNear(b.owner, b.toX, b.toY, catchR * 0.5f)
        hit(b.owner, if (perfect) 100 else 70, b.toX, b.toY, if (perfect) "GREAT SAVE" else "SAVE")
        audio.play(Audio.Sfx.BLOCK)
    }

    /** Lands left (-1) or right (+1) of the player, from hip height to overhead. */
    private fun shoot(slot: Int, side: Int, flight: Float, progress: Float) {
        val b = body(slot)
        val reach = reach(slot)
        val up = Math.toRadians((-15 + rng.nextInt(90)).toDouble())
        val dist = reach * (0.55f + rng.nextFloat() * 0.4f)
        val tx = (b.cx + side * cos(up).toFloat() * dist).coerceIn(0.08f, aspect - 0.08f)
        val ty = (b.shoulderY - sin(up).toFloat() * dist).coerceIn(0.24f, 0.9f)
        val bend = when (level) { Level.EASY -> 0f; Level.NORMAL -> 0.08f; Level.HARD -> 0.2f }
        val curve = if (progress > 0.3f) (rng.nextFloat() - 0.5f) * bend else 0f
        balls.add(Ball(slot, b.cx, b.shoulderY - b.reach * 0.6f, tx, ty, flight, curve))
    }

    /** A fast hand that sweeps through the landing spot between two pose frames also saves. */
    override fun onHandPath(slot: Int, side: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        for (b in balls) {
            if (b.saved || b.owner != slot || b.t < SWEEP_FROM) continue
            if (distToSegment(b.toX, b.toY, x0, y0, x1, y1) <= catchR) save(b)
        }
    }

    override fun cues(slot: Int): List<Cue> =
        balls.filter { it.owner == slot && !it.saved }.map { Cue(it, it.toX, it.toY, (1f - it.t) * it.flight) }

    override fun hudExtra(): String {
        val saves = players.sumOf { it.hits }
        val goals = players.sumOf { it.misses }
        return hudText(saves * 1000 + goals) { "Saves $saves   Goals $goals" }
    }

    override fun resultDetail(p: PlayerScore) = "${p.hits} saves, ${p.misses} goals let in, best streak ${p.bestCombo}"

    override fun drawWorld(c: Canvas, art: Art) {
        for (slot in 0 until playerCount) drawGoal(c, art, slot)
        for (b in balls) if (!b.saved) drawTarget(c, art, b)
        for (b in balls) {
            val scale = if (b.saved) 1f else 0.25f + 0.75f * (b.t * b.t).coerceAtMost(1f)
            drawBall(c, art, sx(b.x), sy(b.y), BALL_R * s * scale, if (b.saved) b.after * 12f else b.t * 8f)
        }
    }

    /** The goal around a player, shaking when a ball goes in. */
    private fun drawGoal(c: Canvas, art: Art, slot: Int) {
        val b = body(slot)
        val half = reach(slot) * 1.2f
        val shake = sin(nowNanos / 2e7).toFloat() * netShake[slot] * art.u(1f)
        val l = sx(b.cx - half) + shake
        val r = sx(b.cx + half) + shake
        val t = sy(max(b.shoulderY - b.reach * 1.1f, 0.22f))
        val bottom = sy(0.98f)
        art.stroke.color = Art.withAlpha(Color.WHITE, 30)
        art.stroke.strokeWidth = art.u(0.25f)
        val step = (r - l) / 8f
        for (i in 1 until 8) c.drawLine(l + i * step, t, l + i * step, bottom, art.stroke)
        art.stroke.color = if (netShake[slot] > 0f) Art.BAD else Art.withAlpha(Color.WHITE, 190)
        art.stroke.strokeWidth = art.u(1.2f)
        c.drawLine(l, bottom, l, t, art.stroke)
        c.drawLine(l, t, r, t, art.stroke)
        c.drawLine(r, t, r, bottom, art.stroke)
    }

    /** Where to put the hand: green once it is there, with a ring that closes in as the ball arrives. */
    private fun drawTarget(c: Canvas, art: Art, b: Ball) {
        val x = sx(b.toX)
        val y = sy(b.toY)
        val r = catchR * s
        val color = if (b.covered) Art.GOOD else Art.playerColor(b.owner)
        art.fill.color = Art.withAlpha(color, if (b.covered) 130 else 70)
        c.drawCircle(x, y, r, art.fill)
        art.stroke.color = color
        art.stroke.strokeWidth = art.u(0.7f)
        c.drawCircle(x, y, r, art.stroke)
        art.stroke.color = Art.withAlpha(Color.WHITE, 200)
        art.stroke.strokeWidth = art.u(0.4f)
        c.drawCircle(x, y, r * (1f + 1.2f * (1f - b.t).coerceAtLeast(0f)), art.stroke)
    }

    private fun drawBall(c: Canvas, art: Art, x: Float, y: Float, r: Float, spin: Float) {
        art.fill.color = Color.WHITE
        c.drawCircle(x, y, r, art.fill)
        art.fill.color = Color.rgb(30, 30, 40)
        for (i in 0 until 5) {
            val a = spin + i * 1.2566f
            c.drawCircle(x + cos(a) * r * 0.6f, y + sin(a) * r * 0.6f, r * 0.18f, art.fill)
        }
        c.drawCircle(x, y, r * 0.22f, art.fill)
    }

    override fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float) {
        art.stroke.color = Color.WHITE
        art.stroke.strokeWidth = size * 0.035f
        val l = cx - size * 0.42f
        val r = cx + size * 0.42f
        val top = cy - size * 0.3f
        val bottom = cy + size * 0.35f
        c.drawLine(l, bottom, l, top, art.stroke)
        c.drawLine(l, top, r, top, art.stroke)
        c.drawLine(r, top, r, bottom, art.stroke)
        val p = abs((t * 0.5f) % 2f - 1f)
        drawBall(c, art, cx + (p - 0.5f) * size * 0.35f, cy + size * 0.05f - sqrt(p) * size * 0.08f, size * 0.15f, t * 4f)
    }

    private companion object {
        const val BALL_R = 0.055f
        /** Fraction of the flight at which a hand already in place makes the save. */
        const val ARRIVED = 0.97f
        const val SWEEP_FROM = 0.85f
        /** Seconds after arrival, on top of the camera and TV delay, before it is a goal. */
        const val LATE_S = 0.1f
    }
}
