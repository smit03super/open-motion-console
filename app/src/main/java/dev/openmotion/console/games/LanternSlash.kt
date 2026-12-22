package dev.openmotion.console.games

import android.graphics.Canvas
import android.graphics.Color
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.MotionGame
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Lanterns arc up from below; swipe through them. Letting one fall breaks the combo; thunder orbs
 * cost points and gold lanterns are worth four. Two players share the sky, with equal numbers launched at each.
 */
class LanternSlash : MotionGame(
    id = "lantern_slash",
    title = "Lantern Slash",
    tagline = "Swipe through flying lanterns",
    howTo = "Swipe fast through lanterns. Gold ones count four times. Never touch the dark thunder orbs.",
    theme = Color.rgb(249, 115, 22),
) {
    private class Target(
        val owner: Int, val thunder: Boolean, val r: Float, val variant: Int,
        var x: Float, var y: Float, var vx: Float, var vy: Float, val spin: Float,
    ) {
        var angle = 0f
        val gold get() = variant == GOLD
    }

    private class Half(
        val r: Float, val variant: Int, val side: Int,
        var x: Float, var y: Float, var vx: Float, var vy: Float, var angle: Float, val spin: Float,
    ) {
        var age = 0f
    }

    private val targets = ArrayList<Target>()
    private val halves = ArrayList<Half>()
    private var spawnTimer = 0f
    private var nextOwner = 0

    override fun onRoundStart() {
        targets.clear()
        halves.clear()
        spawnTimer = 0.4f
        nextOwner = 0
    }

    override fun onTick(dt: Float) {
        spawnTimer -= dt
        // Stop early enough that everything launched can still be sliced.
        if (spawnTimer <= 0f && timeLeft > 1.5f) {
            val progress = (elapsed / roundSeconds).coerceIn(0f, 1f)
            val pace = when (level) { Level.EASY -> 1.3f; Level.NORMAL -> 1f; Level.HARD -> 0.8f }
            spawnTimer = (1.15f - 0.55f * progress) * pace
            val most = when (level) { Level.EASY -> 1.5f; Level.NORMAL -> 2f; Level.HARD -> 3f }
            val count = 1 + rng.nextInt(1 + (progress * most).toInt())
            val thunderShare = when (level) { Level.EASY -> 0.08f; Level.NORMAL -> 0.18f; Level.HARD -> 0.26f } * (1f + progress)
            repeat(count * playerCount) {
                launch(nextOwner, thunder = false)
                nextOwner = (nextOwner + 1) % playerCount
            }
            if (rng.nextFloat() < thunderShare) launch(rng.nextInt(playerCount), thunder = true)
        }
        targets.removeAll { t ->
            t.vy += GRAVITY * dt
            t.x += t.vx * dt
            t.y += t.vy * dt
            t.angle += t.spin * dt
            val fell = t.vy > 0f && t.y > 1f + t.r + 0.05f
            if (fell && !t.thunder && inView(t.owner)) {
                val p = score(t.owner)
                p.misses++
                if (p.combo >= 2) {
                    popup(t.x, 0.95f, "COMBO LOST", Art.BAD, 3f)
                    audio.play(Audio.Sfx.MISS)
                }
                p.combo = 0
            }
            fell
        }
        val hi = halves.iterator()
        while (hi.hasNext()) {
            val h = hi.next()
            h.vy += GRAVITY * dt
            h.x += h.vx * dt
            h.y += h.vy * dt
            h.angle += h.spin * dt
            h.age += dt
            if (h.y > 1.3f || h.age > 1.4f) hi.remove()
        }
    }

    override fun onRoundEnd() {
        targets.clear()
    }

    private fun launch(owner: Int, thunder: Boolean) {
        val b = body(owner)
        val reach = reach(owner)
        val r = if (thunder) 0.058f else 0.065f
        val spread = reach * 1.3f
        val x0 = (b.cx + (rng.nextFloat() * 2f - 1f) * spread).coerceIn(0.1f * aspect, 0.9f * aspect)
        val y0 = 1f + r
        // Apex between overhead and chest height of the player.
        val apex = (b.shoulderY - reach * 0.7f + rng.nextFloat() * reach).coerceIn(0.22f, 0.6f)
        val vy = -sqrt(2f * GRAVITY * (y0 - apex))
        val flight = -vy / GRAVITY
        val xApex = (b.cx + (rng.nextFloat() * 2f - 1f) * reach).coerceIn(0.1f * aspect, 0.9f * aspect)
        targets.add(Target(owner, thunder, r, if (!thunder && rng.nextFloat() < GOLD_SHARE) GOLD else rng.nextInt(GOLD), x0, y0, (xApex - x0) / flight, vy, (rng.nextFloat() - 0.5f) * 3f))
    }

    override fun onSwipe(slot: Int, side: Int, x0: Float, y0: Float, x1: Float, y1: Float, speed: Float) {
        val dx = x1 - x0
        val dy = y1 - y0
        val len = max(sqrt(dx * dx + dy * dy), 1e-4f)
        var count = 0
        val it = targets.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (distToSegment(t.x, t.y, x0, y0, x1, y1) > t.r + HIT_PAD) continue
            it.remove()
            if (t.thunder) {
                penalty(slot, 40, t.x, t.y)
                audio.play(Audio.Sfx.BOMB)
                continue
            }
            hit(slot, if (t.gold) 40 else 10, t.x, t.y, if (t.gold) "GOLD" else null)
            count++
            val nx = -dy / len
            val ny = dx / len
            val cut = atan2(dy, dx)
            for (sd in 0..1) {
                val sgn = if (sd == 0) 1f else -1f
                halves.add(Half(t.r, t.variant, sd, t.x, t.y, t.vx * 0.5f + nx * sgn * 0.45f, t.vy * 0.5f + ny * sgn * 0.45f, cut, t.spin * sgn))
            }
        }
        if (count > 0) audio.play(Audio.Sfx.SLICE)
        if (count >= 2) {
            val bonus = 10 * count
            score(slot).score += bonus
            popup(x1, y1 - 0.08f, "${count}x slice +$bonus", Art.ACCENT)
        }
    }

    override fun cues(slot: Int): List<Cue> = targets.filter { it.owner == slot || it.thunder }.map {
        val fall = (it.vy + sqrt(max(it.vy * it.vy + 2f * GRAVITY * (1f - it.y), 0f))) / GRAVITY
        Cue(it, it.x, it.y, fall, vx = it.vx, vy = it.vy, avoid = it.thunder)
    }

    override fun hudExtra(): String {
        val sliced = players.sumOf { it.hits }
        return hudText(sliced) { "Sliced $sliced" }
    }

    override fun resultDetail(p: PlayerScore) = "${p.hits} sliced, ${p.misses} dropped, best combo ${p.bestCombo}"

    override fun drawWorld(c: Canvas, art: Art) {
        for (t in targets) {
            c.save()
            c.translate(sx(t.x), sy(t.y))
            c.rotate(Math.toDegrees(t.angle.toDouble()).toFloat())
            if (t.thunder) drawThunder(c, art, t.r * s) else drawLantern(c, art, t.r * s, t.variant)
            c.restore()
        }
        for (h in halves) {
            val r = h.r * s
            c.save()
            c.translate(sx(h.x), sy(h.y))
            c.rotate(Math.toDegrees(h.angle.toDouble()).toFloat())
            art.rect.set(-r, -r, r, r)
            art.fill.color = Art.withAlpha(COLORS[h.variant], (255 * (1f - h.age / 1.4f)).toInt())
            c.drawArc(art.rect, if (h.side == 0) 0f else 180f, 180f, true, art.fill)
            c.restore()
        }
    }

    override fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float) {
        c.save()
        c.translate(cx - size * 0.15f, cy + size * 0.05f + kotlin.math.sin(t * 2f) * size * 0.05f)
        drawLantern(c, art, size * 0.3f, 0)
        c.restore()
        c.save()
        c.translate(cx + size * 0.25f, cy - size * 0.2f)
        drawLantern(c, art, size * 0.18f, 2)
        c.restore()
        art.stroke.color = Color.WHITE
        art.stroke.strokeWidth = size * 0.04f
        c.drawLine(cx - size * 0.45f, cy + size * 0.35f, cx + size * 0.4f, cy - size * 0.35f, art.stroke)
    }

    private fun drawLantern(c: Canvas, art: Art, r: Float, variant: Int) {
        art.fill.color = COLORS[variant % COLORS.size]
        c.drawCircle(0f, 0f, r, art.fill)
        art.fill.color = Art.withAlpha(Color.WHITE, 70)
        c.drawCircle(-r * 0.2f, -r * 0.2f, r * 0.55f, art.fill)
        art.stroke.color = Art.withAlpha(Color.BLACK, 90)
        art.stroke.strokeWidth = max(2f, r * 0.07f)
        c.drawLine(0f, -r, 0f, r, art.stroke)
        art.rect.set(-r * 0.5f, -r, r * 0.5f, r)
        c.drawOval(art.rect, art.stroke)
        art.fill.color = Color.rgb(68, 38, 20)
        c.drawRect(-r * 0.32f, -r * 1.12f, r * 0.32f, -r * 0.88f, art.fill)
        c.drawRect(-r * 0.32f, r * 0.88f, r * 0.32f, r * 1.1f, art.fill)
    }

    private fun drawThunder(c: Canvas, art: Art, r: Float) {
        art.stroke.color = Color.rgb(167, 139, 250)
        art.stroke.strokeWidth = max(2f, r * 0.14f)
        for (i in 0 until 8) {
            c.drawLine(SPIKE_X[i] * r * 0.8f, SPIKE_Y[i] * r * 0.8f, SPIKE_X[i] * r * 1.3f, SPIKE_Y[i] * r * 1.3f, art.stroke)
        }
        art.fill.color = Color.rgb(30, 27, 75)
        c.drawCircle(0f, 0f, r, art.fill)
        art.fill.color = Art.ACCENT
        c.drawCircle(0f, 0f, r * 0.35f, art.fill)
    }

    private companion object {
        const val GRAVITY = 1.5f
        const val HIT_PAD = 0.02f
        val COLORS = intArrayOf(Color.rgb(239, 68, 68), Color.rgb(249, 115, 22), Color.rgb(45, 212, 191), Art.ACCENT)
        const val GOLD = 3
        const val GOLD_SHARE = 0.07f
        val SPIKE_X = FloatArray(8) { Math.cos(it * Math.PI / 4).toFloat() }
        val SPIKE_Y = FloatArray(8) { Math.sin(it * Math.PI / 4).toFloat() }
    }
}
