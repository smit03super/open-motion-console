package dev.openmotion.console.games

import android.graphics.Canvas
import android.graphics.Color
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.MotionGame
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** Reaction game: pads light up within arm's reach; tap them before they fade. Colored pads need that hand. */
class PopPads : MotionGame(
    id = "pop_pads",
    title = "Pop Pads",
    tagline = "Hit the lights before they fade",
    howTo = "Touch pads with any hand. Pink needs left, blue needs right, gold is triple.",
) {
    private enum class Kind(val color: Int, val points: Int) {
        ANY(Color.WHITE, 30), LEFT(Art.LEFT_HAND, 40), RIGHT(Art.RIGHT_HAND, 40), GOLD(Art.ACCENT, 90)
    }

    private class Pad(val x: Float, val y: Float, val r: Float, val kind: Kind, val life: Float) {
        var age = 0f
    }

    private class Burst(val x: Float, val y: Float, val r: Float, val color: Int) {
        var age = 0f
    }

    private val pads = ArrayList<Pad>()
    private val bursts = ArrayList<Burst>()
    private var spawnTimer = 0f
    private var popped = 0

    override fun onRoundStart() {
        pads.clear()
        bursts.clear()
        spawnTimer = 0.3f
        popped = 0
    }

    override fun onTick(dt: Float) {
        val progress = (elapsed / roundSeconds).coerceIn(0f, 1f)
        spawnTimer -= dt
        val maxPads = 2 + (progress * 3f).toInt() + (players.size - 1).coerceAtLeast(0)
        if (spawnTimer <= 0f && pads.size < maxPads) {
            spawnTimer = 0.75f - 0.4f * progress
            spawn(progress)
        }
        val it = pads.iterator()
        while (it.hasNext()) {
            val p = it.next()
            p.age += dt
            if (p.age >= p.life) {
                it.remove()
                miss(nearestSlot(p.x), p.x, p.y, "TOO SLOW")
            }
        }
        val bi = bursts.iterator()
        while (bi.hasNext()) {
            val b = bi.next()
            b.age += dt
            if (b.age > 0.4f) bi.remove()
        }
    }

    private fun spawn(progress: Float) {
        val b = anyBody()
        val r = (b.shoulderW * 0.45f).coerceIn(0.045f, 0.08f)
        repeat(12) {
            // A point on an arc around the shoulders: from beside the hips to above the head.
            val angle = Math.toRadians((-200 + rng.nextInt(220)).toDouble())
            val dist = b.reach * (0.55f + rng.nextFloat() * 0.45f)
            val x = b.cx + cos(angle).toFloat() * dist
            val y = b.shoulderY + sin(angle).toFloat() * dist
            if (x < r || x > aspect - r || y < 0.12f || y > 0.95f) return@repeat
            if (pads.any { (it.x - x) * (it.x - x) + (it.y - y) * (it.y - y) < (r * 2.6f) * (r * 2.6f) }) return@repeat
            val roll = rng.nextFloat()
            val kind = when {
                roll < 0.08f -> Kind.GOLD
                roll < 0.08f + 0.3f * progress + 0.1f -> if (x < b.cx) Kind.LEFT else Kind.RIGHT
                else -> Kind.ANY
            }
            pads.add(Pad(x, y, r, kind, 1.9f - 0.9f * progress))
            return
        }
    }

    override fun onHandPath(slot: Int, side: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        val it = pads.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (distToSegment(p.x, p.y, x0, y0, x1, y1) > p.r + HAND_R) continue
            val ok = when (p.kind) {
                Kind.LEFT -> side == 0
                Kind.RIGHT -> side == 1
                else -> true
            }
            if (!ok) {
                popup(p.x, p.y, if (p.kind == Kind.LEFT) "LEFT HAND" else "RIGHT HAND", Art.MUTED, 3f)
                continue
            }
            it.remove()
            val speedBonus = ((1f - p.age / p.life) * 20).toInt()
            hit(slot, p.kind.points + speedBonus, p.x, p.y)
            popped++
            bursts.add(Burst(p.x, p.y, p.r, p.kind.color))
            audio.play(if (p.kind == Kind.GOLD) Audio.Sfx.HIT else Audio.Sfx.POP)
        }
    }

    override fun hudExtra() = "Popped $popped"

    override fun resultDetail(p: PlayerScore) = "${p.hits} popped, ${p.misses} missed, best combo ${p.bestCombo}"

    override fun drawWorld(c: Canvas, art: Art) {
        for (p in pads) {
            val x = sx(p.x)
            val y = sy(p.y)
            val r = p.r * s
            val left = 1f - p.age / p.life
            val grow = (p.age / 0.15f).coerceAtMost(1f)
            art.fill.color = Art.withAlpha(p.kind.color, 70)
            c.drawCircle(x, y, r * 1.35f * grow, art.fill)
            art.fill.color = Art.withAlpha(p.kind.color, 230)
            c.drawCircle(x, y, r * grow, art.fill)
            art.progressRing(c, x, y, r * 1.35f, left, if (left < 0.3f) Art.BAD else Color.WHITE, art.u(0.6f))
            if (p.kind == Kind.LEFT || p.kind == Kind.RIGHT) {
                art.center(c, if (p.kind == Kind.LEFT) "L" else "R", x, y + r * 0.35f, r, Color.WHITE)
            } else if (p.kind == Kind.GOLD) {
                art.center(c, "x3", x, y + r * 0.3f, r * 0.8f, Color.BLACK)
            }
        }
        for (b in bursts) {
            val k = b.age / 0.4f
            art.stroke.color = Art.withAlpha(b.color, (255 * (1f - k)).toInt())
            art.stroke.strokeWidth = art.u(1f)
            c.drawCircle(sx(b.x), sy(b.y), b.r * s * (1f + k * 1.5f), art.stroke)
        }
    }

    override fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float) {
        val colors = intArrayOf(Color.WHITE, Art.LEFT_HAND, Art.ACCENT, Art.RIGHT_HAND)
        for (i in 0 until 4) {
            val a = i * 1.5708f + t * 0.8f
            val x = cx + cos(a) * size * 0.28f
            val y = cy + sin(a) * size * 0.28f
            val pulse = 0.12f + 0.03f * sin(t * 4f + i)
            art.fill.color = colors[i]
            c.drawCircle(x, y, size * pulse, art.fill)
        }
        art.progressRing(c, cx, cy, size * 0.12f, (t * 0.5f) % 1f, Color.WHITE, max(2f, size * 0.02f))
    }

    private companion object {
        /** Hand "size" in world units added to pad radius. */
        const val HAND_R = 0.025f
    }
}
