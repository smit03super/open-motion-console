package dev.openmotion.console.games

import android.graphics.Canvas
import android.graphics.Color
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.MotionGame
import kotlin.math.sin

/** Goalkeeper: shots fly at you from the striker's spot; block each with a hand as it arrives. */
class Keeper : MotionGame(
    id = "keeper",
    title = "Keeper",
    tagline = "Save every shot",
    howTo = "Put a hand where the ball lands, just as it arrives.",
) {
    private class Ball(
        val fromX: Float, val fromY: Float, val toX: Float, val toY: Float,
        val flight: Float, val curve: Float,
    ) {
        var t = 0f
        var saved = false
        var savedBy = 0
        var outVx = 0f
        var outVy = 0f
        var x = fromX
        var y = fromY
        var after = 0f
    }

    private val balls = ArrayList<Ball>()
    private var shotTimer = 0f
    private var saves = 0
    private var goals = 0
    private var netShake = 0f

    override fun onRoundStart() {
        balls.clear()
        shotTimer = 0.5f
        saves = 0
        goals = 0
    }

    override fun onTick(dt: Float) {
        val progress = (elapsed / roundSeconds).coerceIn(0f, 1f)
        shotTimer -= dt
        if (shotTimer <= 0f) {
            shotTimer = 1.5f - 0.8f * progress
            shoot(progress)
            if (progress > 0.5f && rng.nextFloat() < 0.25f) shoot(progress)
        }
        netShake = kotlin.math.max(0f, netShake - dt * 3f)
        val it = balls.iterator()
        while (it.hasNext()) {
            val b = it.next()
            if (b.saved) {
                b.after += dt
                b.x += b.outVx * dt
                b.y += b.outVy * dt
                b.outVy += 1.5f * dt
                if (b.after > 1f) it.remove()
                continue
            }
            b.t += dt / b.flight
            val e = b.t * b.t
            b.x = b.fromX + (b.toX - b.fromX) * e + sin(b.t * Math.PI.toFloat()) * b.curve
            b.y = b.fromY + (b.toY - b.fromY) * e
            if (b.t >= 1f + LATE) {
                it.remove()
                goals++
                netShake = 1f
                miss(nearestSlot(b.toX), b.toX, b.toY, "GOAL!")
                flash(Art.BAD)
            }
        }
    }

    private fun shoot(progress: Float) {
        val b = anyBody()
        val angle = Math.toRadians((-200 + rng.nextInt(220)).toDouble())
        val dist = b.reach * (0.4f + rng.nextFloat() * 0.6f)
        val tx = (b.cx + kotlin.math.cos(angle).toFloat() * dist).coerceIn(0.08f, aspect - 0.08f)
        val ty = (b.shoulderY + sin(angle).toFloat() * dist).coerceIn(0.1f, 0.92f)
        val curve = if (progress > 0.3f) (rng.nextFloat() - 0.5f) * 0.2f else 0f
        balls.add(Ball(b.cx, b.shoulderY - b.reach * 1.1f, tx, ty, 1.3f - 0.5f * progress, curve))
    }

    override fun onHandPath(slot: Int, side: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        for (b in balls) {
            if (b.saved || b.t < 1f - EARLY) continue
            if (distToSegment(b.x, b.y, x0, y0, x1, y1) > BALL_R + HAND_R) continue
            b.saved = true
            b.savedBy = slot
            saves++
            val dx = x1 - x0
            val dy = y1 - y0
            b.outVx = dx * 8f + (b.x - aspect / 2f) * 0.8f
            b.outVy = -0.8f + dy * 4f
            val timing = 1f - kotlin.math.abs(b.t - 1f) / EARLY
            hit(slot, 60 + (40 * timing.coerceIn(0f, 1f)).toInt(), b.x, b.y, if (timing > 0.7f) "GREAT SAVE" else "SAVE")
            audio.play(Audio.Sfx.BLOCK)
        }
    }

    override fun hudExtra() = "Saves $saves  Goals $goals"

    override fun resultDetail(p: PlayerScore) = "${p.hits} saves, ${p.misses} goals let in, best streak ${p.bestCombo}"

    override fun drawWorld(c: Canvas, art: Art) {
        // The goal frame around the play area, shaking when a ball goes in.
        val shake = sin(nowNanos / 2e7.toFloat()) * netShake * art.u(1f)
        val b = primaryBody()
        val gw = b.reach * 2.4f
        val l = sx(b.cx - gw / 2f) + shake
        val r = sx(b.cx + gw / 2f) + shake
        val t = sy(b.shoulderY - b.reach * 1.05f)
        val bottom = sy(0.98f)
        art.stroke.color = Art.withAlpha(Color.WHITE, 160)
        art.stroke.strokeWidth = art.u(1.2f)
        c.drawLine(l, bottom, l, t, art.stroke)
        c.drawLine(l, t, r, t, art.stroke)
        c.drawLine(r, t, r, bottom, art.stroke)
        art.stroke.color = Art.withAlpha(Color.WHITE, 35)
        art.stroke.strokeWidth = art.u(0.25f)
        val step = (r - l) / 10f
        for (i in 1 until 10) c.drawLine(l + i * step, t, l + i * step, bottom, art.stroke)

        // Landing markers, then balls (far ones small).
        for (ball in balls) {
            if (ball.saved) continue
            val urgency = ball.t.coerceIn(0f, 1f)
            art.progressRing(c, sx(ball.toX), sy(ball.toY), BALL_R * s * 1.3f, urgency, if (urgency > 0.8f) Art.ACCENT else Color.WHITE, art.u(0.5f))
        }
        for (ball in balls) {
            val scale = if (ball.saved) 1f else 0.25f + 0.75f * (ball.t * ball.t).coerceAtMost(1f)
            drawBall(c, art, sx(ball.x), sy(ball.y), BALL_R * s * scale, if (ball.saved) ball.after * 12f else ball.t * 8f)
        }
    }

    private fun drawBall(c: Canvas, art: Art, x: Float, y: Float, r: Float, spin: Float) {
        art.fill.color = Color.WHITE
        c.drawCircle(x, y, r, art.fill)
        art.fill.color = Color.rgb(30, 30, 40)
        for (i in 0 until 5) {
            val a = spin + i * 1.2566f
            c.drawCircle(x + kotlin.math.cos(a) * r * 0.55f, y + sin(a) * r * 0.55f, r * 0.2f, art.fill)
        }
        c.drawCircle(x, y, r * 0.22f, art.fill)
    }

    override fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float) {
        art.stroke.color = Color.WHITE
        art.stroke.strokeWidth = size * 0.03f
        val l = cx - size * 0.42f
        val r = cx + size * 0.42f
        val top = cy - size * 0.3f
        val bottom = cy + size * 0.35f
        c.drawLine(l, bottom, l, top, art.stroke)
        c.drawLine(l, top, r, top, art.stroke)
        c.drawLine(r, top, r, bottom, art.stroke)
        val p = (t * 0.7f) % 1f
        drawBall(c, art, cx + (p - 0.5f) * size * 0.3f, cy + size * 0.1f - p * size * 0.2f, size * (0.06f + 0.1f * p), t * 6f)
    }

    private companion object {
        const val BALL_R = 0.055f
        const val HAND_R = 0.03f
        /** Fraction of the flight before arrival when a block already counts. */
        const val EARLY = 0.18f
        /** Fraction after arrival before it is a goal. */
        const val LATE = 0.1f
    }
}
