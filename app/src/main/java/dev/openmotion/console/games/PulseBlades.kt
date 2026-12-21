package dev.openmotion.console.games

import android.graphics.Canvas
import android.graphics.Color
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.MotionGame
import dev.openmotion.console.Music
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Rhythm slicing in the style of block-cutting VR games, rebuilt for a camera and a TV: blocks fly
 * toward the player on the beat of a generated track; cut pink with the left hand, blue with the
 * right, in the arrow's direction. Timing comes from the music's playback position.
 */
class PulseBlades : MotionGame(
    id = "pulse_blades",
    title = "Pulse Blades",
    tagline = "Cut blocks to the beat",
    howTo = "Pink = left hand, blue = right. Cut along the arrow. Dodge nothing, miss nothing.",
) {
    private enum class Dir(val dx: Float, val dy: Float) {
        UP(0f, -1f), DOWN(0f, 1f), LEFT(-1f, 0f), RIGHT(1f, 0f), ANY(0f, 0f)
    }

    private class Note(val time: Float, val col: Int, val row: Int, val side: Int, val dir: Dir, val bomb: Boolean) {
        var done = false
        /** Screen-world position and size at the moment it was resolved (for effects). */
        var hx = 0f
        var hy = 0f
    }

    private class Shard(var x: Float, var y: Float, var vx: Float, var vy: Float, val color: Int, val size: Float) {
        var age = 0f
    }

    /** Generated on a background thread during the countdown (synthesis takes a moment). */
    @Volatile private var music: Music? = null
    private var musicLoader: Thread? = null
    private var musicStarted = false
    private val notes = ArrayList<Note>()
    private var nextNote = 0
    private val shards = ArrayList<Shard>()
    private var songTime = 0f
    private var lastBeat = -1
    private var beatPulse = 0f
    private var cuts = 0
    private var total = 0

    // Lane geometry around the player, smoothed.
    private var ax = 0f
    private var ay = 0f
    private var lane = 0.12f

    override fun onRoundStart() {
        music?.stop()
        music = null
        musicStarted = false
        val bpm = 110 + rng.nextInt(4) * 5
        val seed = rng.nextInt()
        musicLoader = Thread({ music = Music(bpm, seed) }, "music-synth").also { it.start() }
        buildChart(60f / bpm)
        nextNote = 0
        shards.clear()
        songTime = 0f
        lastBeat = -1
        cuts = 0
        total = notes.count { !it.bomb }
        val b = primaryBody()
        ax = b.cx
        ay = b.shoulderY
        lane = (b.shoulderW * 0.8f).coerceIn(0.08f, 0.16f)
    }

    override fun onPlay() {
        // Normally ready long before the countdown ends; wait for it rather than drift off the beat.
        musicLoader?.join(2000)
        musicLoader = null
        music?.start()
        musicStarted = true
    }

    override fun onPausedChanged(paused: Boolean) {
        music?.setPaused(paused)
    }

    override fun onRoundEnd() {
        musicLoader?.join(2000)
        musicLoader = null
        music?.stop()
        music = null
        musicStarted = false
    }

    override fun isFinished(): Boolean = songTime > roundSeconds + 1.5f

    /** Procedural chart: phrases of 1-2 notes per beat, alternating down/up cuts per hand. */
    private fun buildChart(beat: Float) {
        notes.clear()
        val lastDir = arrayOf(Dir.UP, Dir.UP)
        var t = LEAD + beat * 2
        val end = roundSeconds.toFloat()
        while (t < end) {
            val progress = t / end
            val density = 0.45f + 0.5f * progress
            if (rng.nextFloat() < density) {
                val both = rng.nextFloat() < 0.15f + 0.25f * progress
                val sides = if (both) intArrayOf(0, 1) else intArrayOf(rng.nextInt(2))
                for (side in sides) {
                    val dir = when {
                        rng.nextFloat() < 0.15f -> Dir.ANY
                        rng.nextFloat() < 0.2f + 0.2f * progress -> if (side == 0) Dir.LEFT else Dir.RIGHT
                        else -> if (lastDir[side] == Dir.DOWN) Dir.UP else Dir.DOWN
                    }
                    if (dir == Dir.UP || dir == Dir.DOWN) lastDir[side] = dir
                    val col = if (side == 0) rng.nextInt(2) else 2 + rng.nextInt(2)
                    notes.add(Note(t, col, rng.nextInt(2), side, dir, bomb = false))
                }
                if (!both && rng.nextFloat() < 0.06f + 0.1f * progress) {
                    notes.add(Note(t, if (rng.nextBoolean()) 1 else 2, rng.nextInt(2), 0, Dir.ANY, bomb = true))
                }
            }
            val half = progress > 0.4f && rng.nextFloat() < 0.25f
            t += if (half) beat / 2f else beat
        }
    }

    override fun onTick(dt: Float) {
        val m = music?.takeIf { musicStarted }
        songTime = if (m != null) m.position() else songTime + dt
        val beatLen = m?.beatSeconds ?: 0.5f
        val beatIndex = (songTime / beatLen).toInt()
        if (beatIndex != lastBeat && songTime >= 0f) {
            lastBeat = beatIndex
            beatPulse = 1f
        }
        beatPulse = max(0f, beatPulse - dt * 4f)

        val b = primaryBody()
        ax += (b.cx - ax) * 0.05f
        ay += (b.shoulderY - ay) * 0.05f
        lane += ((b.shoulderW * 0.8f).coerceIn(0.08f, 0.16f) - lane) * 0.05f

        // Unhit notes past the window are misses.
        for (n in notes) {
            if (n.done || songTime - n.time <= WINDOW) continue
            if (n.time > songTime) break
            n.done = true
            if (!n.bomb) miss(nearestSlot(targetX(n.col)), targetX(n.col), targetY(n.row))
        }
        val it = shards.iterator()
        while (it.hasNext()) {
            val sh = it.next()
            sh.vy += 1.6f * dt
            sh.x += sh.vx * dt
            sh.y += sh.vy * dt
            sh.age += dt
            if (sh.age > 0.8f) it.remove()
        }
    }

    private fun targetX(col: Int) = ax + (col - 1.5f) * lane * 1.25f
    private fun targetY(row: Int) = ay - lane * 0.3f + row * lane * 1.25f
    private val blockR: Float get() = lane * 0.5f

    override fun onSwipe(slot: Int, side: Int, x0: Float, y0: Float, x1: Float, y1: Float, speed: Float) {
        val dx = x1 - x0
        val dy = y1 - y0
        val len = max(sqrt(dx * dx + dy * dy), 1e-4f)
        for (n in notes) {
            if (n.time - songTime > WINDOW) break
            if (n.done || abs(n.time - songTime) > WINDOW) continue
            val tx = targetX(n.col)
            val ty = targetY(n.row)
            if (distToSegment(tx, ty, x0, y0, x1, y1) > blockR + HIT_PAD) continue
            n.done = true
            n.hx = tx
            n.hy = ty
            if (n.bomb) {
                penalty(slot, 50, tx, ty)
                audio.play(Audio.Sfx.BOMB)
                continue
            }
            val dirOk = n.dir == Dir.ANY || (dx / len) * n.dir.dx + (dy / len) * n.dir.dy >= DIR_DOT
            if (n.side != side || !dirOk) {
                miss(slot, tx, ty, if (n.side != side) "WRONG HAND" else "WRONG WAY")
                continue
            }
            val accuracy = 1f - abs(n.time - songTime) / WINDOW
            val base = 60 + (40 * accuracy).toInt()
            hit(slot, base, tx, ty, if (accuracy > 0.7f) "PERFECT" else null)
            cuts++
            audio.play(Audio.Sfx.HIT)
            val color = if (n.side == 0) Art.LEFT_HAND else Art.RIGHT_HAND
            for (k in 0 until 6) {
                val a = rng.nextFloat() * 6.283f
                shards.add(Shard(tx, ty, dx / len * 0.6f + kotlin.math.cos(a) * 0.4f, dy / len * 0.6f + kotlin.math.sin(a) * 0.4f, color, blockR * (0.3f + rng.nextFloat() * 0.3f)))
            }
        }
    }

    override fun handColor(slot: Int, side: Int) = if (side == 0) Art.LEFT_HAND else Art.RIGHT_HAND

    override fun hudExtra() = "Cut $cuts / $total"

    override fun resultDetail(p: PlayerScore) = "${p.hits} cuts, ${p.misses} misses, best combo ${p.bestCombo}"

    override fun drawWorld(c: Canvas, art: Art) {
        val vx = ax
        val vy = ay - lane * 3.2f
        // Lane rails from the horizon to each target, pulsing on the beat.
        art.stroke.strokeWidth = art.u(0.3f)
        art.stroke.color = Art.withAlpha(Color.WHITE, (50 + 80 * beatPulse).toInt())
        for (col in 0..3) for (row in 0..1) {
            c.drawLine(sx(vx), sy(vy), sx(targetX(col)), sy(targetY(row)), art.stroke)
        }
        // Target frames.
        val r = blockR * s
        for (col in 0..3) for (row in 0..1) {
            val x = sx(targetX(col))
            val y = sy(targetY(row))
            art.outline(c, x - r, y - r, x + r, y + r, Art.withAlpha(Color.WHITE, 60 + (60 * beatPulse).toInt()), art.u(0.3f), r * 0.25f)
        }
        // Blocks in flight, far to near (drawn back to front).
        for (i in notes.indices.reversed()) {
            val n = notes[i]
            if (n.done) continue
            val until = n.time - songTime
            if (until > LEAD || until < -WINDOW) continue
            val p = (1f - until / LEAD).coerceIn(0f, 1.1f)
            val e = p * p
            val x = vx + (targetX(n.col) - vx) * e
            val y = vy + (targetY(n.row) - vy) * e
            val size = blockR * (0.15f + 0.85f * e)
            drawBlock(c, art, sx(x), sy(y), size * s, n, (255 * (0.4f + 0.6f * p).coerceAtMost(1f)).toInt())
        }
        for (sh in shards) {
            art.fill.color = Art.withAlpha(sh.color, (255 * (1f - sh.age / 0.8f)).toInt())
            val h = sh.size * s
            c.drawRect(sx(sh.x) - h, sy(sh.y) - h, sx(sh.x) + h, sy(sh.y) + h, art.fill)
        }
    }

    private fun drawBlock(c: Canvas, art: Art, x: Float, y: Float, r: Float, n: Note, alpha: Int) {
        if (n.bomb) {
            art.fill.color = Art.withAlpha(Color.rgb(30, 27, 45), alpha)
            c.drawCircle(x, y, r * 0.8f, art.fill)
            art.stroke.color = Art.withAlpha(Art.BAD, alpha)
            art.stroke.strokeWidth = r * 0.12f
            c.drawCircle(x, y, r * 0.8f, art.stroke)
            art.center(c, "X", x, y + r * 0.3f, r * 0.9f, Art.withAlpha(Art.BAD, alpha))
            return
        }
        val color = if (n.side == 0) Art.LEFT_HAND else Art.RIGHT_HAND
        art.fill.color = Art.withAlpha(color, alpha)
        c.drawRoundRect(x - r, y - r, x + r, y + r, r * 0.25f, r * 0.25f, art.fill)
        art.fill.color = Art.withAlpha(Color.BLACK, alpha / 4)
        c.drawRoundRect(x - r * 0.8f, y - r * 0.8f, x + r * 0.8f, y + r * 0.8f, r * 0.2f, r * 0.2f, art.fill)
        if (n.dir == Dir.ANY) {
            art.fill.color = Art.withAlpha(Color.WHITE, alpha)
            c.drawCircle(x, y, r * 0.28f, art.fill)
        } else {
            art.arrow(c, x, y, n.dir.dx, n.dir.dy, r * 0.55f, Art.withAlpha(Color.WHITE, alpha))
        }
    }

    override fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float) {
        val bob = kotlin.math.sin(t * 3f) * size * 0.03f
        val r = size * 0.2f
        art.fill.color = Art.LEFT_HAND
        c.drawRoundRect(cx - size * 0.42f, cy - r + bob, cx - size * 0.42f + 2 * r, cy + r + bob, r * 0.25f, r * 0.25f, art.fill)
        art.arrow(c, cx - size * 0.42f + r, cy + bob, 0f, 1f, r * 0.55f, Color.WHITE)
        art.fill.color = Art.RIGHT_HAND
        c.drawRoundRect(cx + size * 0.02f, cy - r - bob, cx + size * 0.02f + 2 * r, cy + r - bob, r * 0.25f, r * 0.25f, art.fill)
        art.arrow(c, cx + size * 0.02f + r, cy - bob, 0f, -1f, r * 0.55f, Color.WHITE)
    }

    private companion object {
        /** Seconds a block is visible before it reaches the player. */
        const val LEAD = 1.6f
        /** Hit window either side of the beat. */
        const val WINDOW = 0.2f
        const val HIT_PAD = 0.03f
        /** Cut direction must be within ~60 degrees of the arrow. */
        const val DIR_DOT = 0.5f
    }
}
