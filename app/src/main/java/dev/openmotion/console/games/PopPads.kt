package dev.openmotion.console.games

import android.graphics.Canvas
import android.graphics.Color
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.MotionGame
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * Reaction game: pads light up within arm's reach; tap them before they fade. Colored pads need that
 * hand. With two players every pad belongs to one of them and only they can take or miss it.
 */
class PopPads : MotionGame(
    id = "pop_pads",
    title = "Pop Pads",
    tagline = "Hit the lights before they fade",
    howTo = "White: any hand. L: left hand. R: right hand. Gold is triple points.",
    theme = Color.rgb(56, 189, 248),
) {
    private enum class Kind(val color: Int, val points: Int) {
        ANY(Color.WHITE, 30), LEFT(Art.LEFT_HAND, 40), RIGHT(Art.RIGHT_HAND, 40), GOLD(Art.ACCENT, 90)
    }

    private class Pad(val owner: Int, val x: Float, val y: Float, val r: Float, val kind: Kind, val life: Float) {
        var age = 0f
        var warned = false
    }

    private class Burst(val x: Float, val y: Float, val r: Float, val color: Int) {
        var age = 0f
    }

    private val pads = ArrayList<Pad>()
    private val bursts = ArrayList<Burst>()
    private val spawnTimer = FloatArray(MAX_SLOTS)

    override fun onRoundStart() {
        pads.clear()
        bursts.clear()
        spawnTimer.fill(0.3f)
    }

    override fun onTick(dt: Float) {
        val progress = (elapsed / roundSeconds).coerceIn(0f, 1f)
        val life = when (level) {
            Level.EASY -> 2.8f - 0.8f * progress
            Level.NORMAL -> 2.2f - 0.9f * progress
            Level.HARD -> 1.8f - 0.9f * progress
        }
        val maxPads = when (level) { Level.EASY -> 1; Level.NORMAL -> 2; Level.HARD -> 2 } + (progress * 2.99f).toInt()
        for (slot in 0 until playerCount) {
            spawnTimer[slot] -= dt
            if (spawnTimer[slot] > 0f || timeLeft < life || pads.count { it.owner == slot } >= maxPads) continue
            // No free spot this frame: try again on the next one.
            if (spawn(slot, progress, life)) spawnTimer[slot] = 0.8f - 0.4f * progress
        }
        pads.removeAll { p ->
            p.age += dt
            (p.age >= p.life).also { gone -> if (gone) miss(p.owner, p.x, p.y, "TOO SLOW") }
        }
        bursts.removeAll { b ->
            b.age += dt
            b.age > 0.4f
        }
    }

    private fun spawn(slot: Int, progress: Float, life: Float): Boolean {
        val b = body(slot)
        val reach = reach(slot)
        val r = (b.shoulderW * 0.45f).coerceIn(0.045f, 0.08f)
        repeat(12) {
            // A point on an arc around the shoulders: from beside the hips to above the head.
            val angle = Math.toRadians((-200 + rng.nextInt(220)).toDouble())
            val dist = reach * (0.55f + rng.nextFloat() * 0.45f)
            val x = b.cx + cos(angle).toFloat() * dist
            val y = b.shoulderY + sin(angle).toFloat() * dist
            if (x < r || x > aspect - r || y < 0.2f || y > 0.95f) return@repeat
            // Never on top of a hand: that would be a free point.
            if (handNear(slot, x, y, r * 2f)) return@repeat
            if (pads.any { (it.x - x) * (it.x - x) + (it.y - y) * (it.y - y) < (r * 2.6f) * (r * 2.6f) }) return@repeat
            val roll = rng.nextFloat()
            val colored = if (level == Level.EASY) 0f else 0.1f + 0.3f * progress
            val kind = when {
                roll < 0.08f -> Kind.GOLD
                roll < 0.08f + colored -> if (x < b.cx) Kind.LEFT else Kind.RIGHT
                else -> Kind.ANY
            }
            pads.add(Pad(slot, x, y, r, kind, life))
            return true
        }
        return false
    }

    override fun onHandPath(slot: Int, side: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        pads.removeAll { p ->
            if (p.owner != slot || distToSegment(p.x, p.y, x0, y0, x1, y1) > p.r + HAND_R) return@removeAll false
            if (p.kind == Kind.LEFT && side != 0 || p.kind == Kind.RIGHT && side != 1) {
                if (!p.warned) popup(p.x, p.y, if (p.kind == Kind.LEFT) "LEFT HAND" else "RIGHT HAND", Color.WHITE, 3f)
                p.warned = true
                return@removeAll false
            }
            hit(slot, p.kind.points + ((1f - p.age / p.life) * 20).toInt(), p.x, p.y)
            bursts.add(Burst(p.x, p.y, p.r, p.kind.color))
            audio.play(if (p.kind == Kind.GOLD) Audio.Sfx.HIT else Audio.Sfx.POP)
            true
        }
    }

    override fun hudExtra(): String {
        val popped = players.sumOf { it.hits }
        return hudText(popped) { "Popped $popped" }
    }

    override fun resultDetail(p: PlayerScore) = "${p.hits} popped, ${p.misses} missed, best combo ${p.bestCombo}"

    override fun drawWorld(c: Canvas, art: Art) {
        for (p in pads) {
            val x = sx(p.x)
            val y = sy(p.y)
            val r = p.r * s
            val left = 1f - p.age / p.life
            val grow = (p.age / 0.15f).coerceAtMost(1f)
            art.fill.color = Art.withAlpha(p.kind.color, 60)
            c.drawCircle(x, y, r * 1.4f * grow, art.fill)
            art.fill.color = Art.withAlpha(p.kind.color, 235)
            c.drawCircle(x, y, r * grow, art.fill)
            art.progressRing(c, x, y, r * 1.35f, left, if (left < 0.3f) Art.BAD else if (playerCount > 1) Art.playerColor(p.owner) else Color.WHITE, art.u(0.8f))
            when (p.kind) {
                Kind.LEFT -> art.center(c, "L", x, y + r * 0.35f, r, Color.WHITE)
                Kind.RIGHT -> art.center(c, "R", x, y + r * 0.35f, r, Color.WHITE)
                Kind.GOLD -> art.center(c, "x3", x, y + r * 0.3f, r * 0.8f, Color.BLACK)
                Kind.ANY -> Unit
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
        for (i in ICON_COLORS.indices) {
            val a = i * 1.5708f + t * 0.8f
            art.fill.color = ICON_COLORS[i]
            c.drawCircle(cx + cos(a) * size * 0.28f, cy + sin(a) * size * 0.28f, size * (0.12f + 0.03f * sin(t * 4f + i)), art.fill)
        }
        art.progressRing(c, cx, cy, size * 0.12f, (t * 0.5f) % 1f, Color.WHITE, max(2f, size * 0.02f))
    }

    private companion object {
        /** Hand "size" in world units added to pad radius. */
        const val HAND_R = 0.025f
        val ICON_COLORS = intArrayOf(Color.WHITE, Art.LEFT_HAND, Art.ACCENT, Art.RIGHT_HAND)
    }
}
