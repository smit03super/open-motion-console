package dev.openmotion.console.games

import android.graphics.Canvas
import android.graphics.Color
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.MotionGame
import dev.openmotion.console.Music
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Rhythm slicing for a camera and a TV: blocks fly toward the player on the beat of a generated
 * track; cut pink with the left hand, blue with the right, along the arrow. Timing comes from the
 * music's playback position. Two players get the same blocks on their own lanes.
 *
 * Forgiving by design: a block can be cut anywhere along its flight, from the moment it gets close
 * until just after its beat, either where it is drawn or where it is heading. There is no line to
 * hit it on, but the closer to the beat, the more it is worth: waving about cuts blocks too early. Any
 * real movement of the right hand through a block cuts it (only Hard demands a real swipe along the arrow), the other hand passing over a block does
 * nothing, and below Hard a cut against the arrow still scores. Arrows are introduced as the song goes on.
 */
class PulseBlades : MotionGame(
    id = "pulse_blades",
    title = "Pulse Blades",
    tagline = "Cut blocks to the beat",
    howTo = "Swipe through the blocks: pink with your left hand, blue with your right. Green edge = best moment.",
    theme = Color.rgb(244, 114, 182),
) {
    private enum class Dir(val dx: Float, val dy: Float) {
        UP(0f, -1f), DOWN(0f, 1f), LEFT(-1f, 0f), RIGHT(1f, 0f), ANY(0f, 0f)
    }

    private class Note(val time: Float, val col: Int, val row: Int, val side: Int, val dir: Dir, val bomb: Boolean) {
        /** Per player: cut or missed. */
        val done = BooleanArray(MAX_SLOTS)
    }

    private class Shard(var x: Float, var y: Float, var vx: Float, var vy: Float, val color: Int, val size: Float) {
        var age = 0f
    }

    /** Lane geometry around one player, smoothed. */
    private class Lanes {
        var x = 0f
        var y = 0f
        var lane = 0.12f
    }

    /** Generated on a background thread during the countdown (synthesis takes a moment). */
    @Volatile private var music: Music? = null
    private var musicLoader: Thread? = null
    /** Runs the beat on the game clock, without music: exact and repeatable, for tests. */
    internal var silent = false
    private var beatLen = 0.5f
    private val notes = ArrayList<Note>()
    /** First note that can still matter; everything before it is finished. */
    private var firstLive = 0
    private val shards = ArrayList<Shard>()
    private val lanes = Array(MAX_SLOTS) { Lanes() }
    private var songTime = 0f
    private var lastBeat = -1
    private var beatPulse = 0f
    private var total = 0
    private var lead = 2f
    /** Seconds before the beat from which a block can be cut, and after it until it counts as missed. */
    private var cutFrom = 1f
    private var late = 0.4f
    /** Cuts this close to the beat score a bonus. */
    private var early = 0.28f
    private val lastCut = FloatArray(MAX_SLOTS * 2)

    override val minSwipeSpeed: Float get() = when (level) { Level.EASY -> 0.4f; Level.NORMAL -> 0.6f; Level.HARD -> 0.9f }
    override val ticksAtEnd get() = false

    override fun onRoundStart() {
        stopMusic()
        val bpm = when (level) { Level.EASY -> 92; Level.NORMAL -> 102; Level.HARD -> 114 } + rng.nextInt(3) * 4
        lead = when (level) { Level.EASY -> 2.4f; Level.NORMAL -> 2.1f; Level.HARD -> 1.6f }
        early = when (level) { Level.EASY -> 0.32f; Level.NORMAL -> 0.26f; Level.HARD -> 0.18f }
        late = when (level) { Level.EASY -> 0.45f; Level.NORMAL -> 0.36f; Level.HARD -> 0.22f }
        cutFrom = when (level) { Level.EASY -> 0.9f; Level.NORMAL -> 0.7f; Level.HARD -> 0.45f }
        lastCut.fill(-1f)
        val seed = rng.nextInt()
        if (!silent) musicLoader = Thread({ music = Music(bpm, seed) }, "music-synth").also { it.start() }
        beatLen = 60f / bpm
        buildChart()
        firstLive = 0
        shards.clear()
        songTime = 0f
        lastBeat = -1
        beatPulse = 0f
        total = notes.count { !it.bomb } * playerCount
        for (slot in 0 until playerCount) followBody(slot, 1f)
    }

    override fun onPlay() {
        // Normally ready long before the countdown ends; wait for it rather than drift off the beat.
        musicLoader?.join(2000)
        musicLoader = null
        music?.start(muted = !audio.enabled)
    }

    override fun onPausedChanged(paused: Boolean) {
        music?.setPaused(paused)
    }

    override fun onRoundEnd() = stopMusic()

    private fun stopMusic() {
        musicLoader?.join(2000)
        musicLoader = null
        music?.stop()
        music = null
    }

    override fun isFinished(): Boolean = elapsed >= roundSeconds

    /** Procedural chart: up to two notes per beat, alternating down and up cuts per hand. */
    private fun buildChart() {
        notes.clear()
        val lastDir = arrayOf(Dir.UP, Dir.UP)
        var lastSide = 1
        // First block lands on a whole beat, after it has had time to fly in.
        var beat = kotlin.math.ceil(lead / beatLen).toInt() + 1f
        val end = roundSeconds - 1f
        while (beat * beatLen < end) {
            val t = beat * beatLen
            val progress = t / end
            val density = when (level) {
                Level.EASY -> 0.35f + 0.25f * progress
                Level.NORMAL -> 0.42f + 0.35f * progress
                Level.HARD -> 0.5f + 0.45f * progress
            }
            if (rng.nextFloat() < density) {
                val pairs = when (level) { Level.EASY -> 0.1f * progress; Level.NORMAL -> 0.08f + 0.17f * progress; Level.HARD -> 0.15f + 0.25f * progress }
                val both = rng.nextFloat() < pairs
                // Mostly left, right, left: each arm gets time to come back.
                val only = if (level != Level.HARD || rng.nextFloat() < 0.6f) 1 - lastSide else lastSide
                lastSide = only
                for (side in 0..1) {
                    if (!both && side != only) continue
                    val dir = pickDir(side, lastDir[side], progress)
                    if (dir == Dir.UP || dir == Dir.DOWN) lastDir[side] = dir
                    val outer = level == Level.HARD && rng.nextFloat() < 0.5f
                    val col = if (side == 0) (if (outer) 0 else 1) else (if (outer) 3 else 2)
                    notes.add(Note(t, col, rng.nextInt(2), side, dir, bomb = false))
                }
                if (!both && level == Level.HARD && progress > 0.25f && rng.nextFloat() < 0.12f) {
                    // On the idle hand's side, so it never hides behind the block to cut.
                    notes.add(Note(t, if (only == 0) 2 else 1, rng.nextInt(2), 0, Dir.ANY, bomb = true))
                }
            }
            val half = level == Level.HARD && progress > 0.4f && rng.nextFloat() < 0.25f
            // Off-beat notes return to the beat afterwards.
            beat += if (half || beat % 1f != 0f) 0.5f else 1f
        }
    }

    private fun pickDir(side: Int, last: Dir, progress: Float): Dir {
        val arrowsFrom = when (level) { Level.EASY -> 0.35f; Level.NORMAL -> 0.15f; Level.HARD -> 0f }
        val anyShare = when (level) { Level.EASY -> 0.5f; Level.NORMAL -> 0.3f; Level.HARD -> 0.15f }
        val sideways = when (level) { Level.EASY -> 0f; Level.NORMAL -> 0.2f * progress; Level.HARD -> 0.2f + 0.2f * progress }
        return when {
            progress < arrowsFrom || rng.nextFloat() < anyShare -> Dir.ANY
            rng.nextFloat() < sideways -> if (side == 0) Dir.LEFT else Dir.RIGHT
            else -> if (last == Dir.DOWN) Dir.UP else Dir.DOWN
        }
    }

    override fun onTick(dt: Float) {
        val m = music
        songTime = if (m != null) max(m.position() - setup.beatOffsetMs / 1000f, 0f) else songTime + dt
        val beatIndex = (songTime / beatLen).toInt()
        if (beatIndex != lastBeat) {
            lastBeat = beatIndex
            beatPulse = 1f
        }
        beatPulse = max(0f, beatPulse - dt * 4f)
        for (slot in 0 until playerCount) followBody(slot, (dt * 3f).coerceAtMost(1f))

        // Uncut notes past the window are misses.
        while (firstLive < notes.size && songTime - inputLag - notes[firstLive].time > late) {
            val n = notes[firstLive++]
            for (slot in 0 until playerCount) {
                if (n.done[slot]) continue
                n.done[slot] = true
                if (!n.bomb) miss(slot, targetX(slot, n.col), targetY(slot, n.row))
            }
        }
        shards.removeAll { sh ->
            sh.vy += 1.6f * dt
            sh.x += sh.vx * dt
            sh.y += sh.vy * dt
            sh.age += dt
            sh.age > SHARD_LIFE
        }
    }

    private fun followBody(slot: Int, k: Float) {
        val b = body(slot)
        val l = lanes[slot]
        val widest = if (playerCount > 1) 0.11f else 0.16f
        l.lane += ((b.shoulderW * 0.8f).coerceIn(0.08f, widest) - l.lane) * k
        // All lanes stay on screen even when the player stands near an edge.
        val half = min(l.lane * 2.6f, aspect / 2f)
        l.x += (b.cx.coerceIn(half, aspect - half) - l.x) * k
        // The upper row stays below the scores.
        val highest = TOP + (blockR(slot) - rowOffset(0) * cell(slot))
        l.y += (b.shoulderY.coerceIn(highest, max(highest, 0.8f)) - l.y) * k
    }

    /** Hard spreads small blocks over four lanes; otherwise each hand has one lane of big ones. */
    private fun cell(slot: Int) = lanes[slot].lane * if (level == Level.HARD) 1.25f else 1.75f
    private fun targetX(slot: Int, col: Int) = lanes[slot].x + (col - 1.5f) * cell(slot)
    private fun targetY(slot: Int, row: Int) = lanes[slot].y + rowOffset(row) * cell(slot)
    /** Rows are at head and chest height, in cells from the shoulders: hands hanging down are not on either. */
    private fun rowOffset(row: Int) = row * ROW_STEP - ROWS_UP
    private fun blockR(slot: Int) = cell(slot) * 0.42f

    private class Flight(val x: Float, val y: Float, val r: Float)

    /** Where block [n] is drawn [until] seconds before its beat: flying in from above the player's head. */
    private fun flight(slot: Int, until: Float, n: Note): Flight {
        val vx = lanes[slot].x
        val vy = lanes[slot].y - lanes[slot].lane * 3.2f
        val p = (1f - until / lead).coerceIn(0f, 1f)
        val e = p * p
        val tx = targetX(slot, n.col)
        val ty = targetY(slot, n.row)
        return Flight(vx + (tx - vx) * e, vy + (ty - vy) * e, blockR(slot) * (0.15f + 0.85f * e))
    }

    override fun onSwipe(slot: Int, side: Int, x0: Float, y0: Float, x1: Float, y1: Float, speed: Float) {
        val dx = x1 - x0
        val dy = y1 - y0
        val len = max(sqrt(dx * dx + dy * dy), 1e-4f)
        val pad = when (level) { Level.EASY -> 0.06f; Level.NORMAL -> 0.05f; Level.HARD -> 0.035f }
        val t = songTime - inputLag
        for (i in firstLive until notes.size) {
            val n = notes[i]
            val off = t - n.time
            if (off < -cutFrom) break
            if (n.done[slot] || if (n.bomb) abs(off) > BOMB_WINDOW else off > late) continue
            // The other hand crossing a block is not a mistake.
            if (!n.bomb && (n.side != side || t - lastCut[slot * 2 + side] < RECUT_S)) continue
            val tx = targetX(slot, n.col)
            val ty = targetY(slot, n.row)
            val onTarget = distToSegment(tx, ty, x0, y0, x1, y1) <= blockR(slot) + (if (n.bomb) 0f else pad)
            // Or where the player sees it right now, on its way in.
            val onBlock = !n.bomb && run {
                val f = flight(slot, -off, n)
                distToSegment(f.x, f.y, x0, y0, x1, y1) <= f.r + pad
            }
            if (!onTarget && !onBlock) continue
            n.done[slot] = true
            if (!n.bomb) lastCut[slot * 2 + side] = t
            if (n.bomb) {
                penalty(slot, 50, tx, ty)
                audio.play(Audio.Sfx.BOMB)
                continue
            }
            val along = n.dir == Dir.ANY || (dx / len) * n.dir.dx + (dy / len) * n.dir.dy >= DIR_DOT
            if (!along && level == Level.HARD) {
                miss(slot, tx, ty, "WRONG WAY")
                continue
            }
            val at = if (onBlock && !onTarget) flight(slot, -off, n) else Flight(tx, ty, blockR(slot))
            when {
                !along -> hit(slot, 50, at.x, at.y, "OK")
                off > -early -> hit(slot, points(100), at.x, at.y, "PERFECT")
                off > -early * NICE -> hit(slot, points(70), at.x, at.y, "NICE")
                else -> hit(slot, points(30), at.x, at.y, "EARLY")
            }
            audio.play(Audio.Sfx.HIT)
            burst(at.x, at.y, dx / len, dy / len, if (n.side == 0) Art.LEFT_HAND else Art.RIGHT_HAND, at.r)
        }
    }

    /** Real swipes along the arrows are worth half as much again. */
    private fun points(base: Int) = if (level == Level.HARD) base * 3 / 2 else base

    /** The next block [side] has to cut: seconds until its beat, then its position (tests play with this). */
    internal fun nextBlock(slot: Int, side: Int): Triple<Float, Float, Float>? {
        val n = notes.drop(firstLive).firstOrNull { it.side == side && !it.bomb && !it.done[slot] } ?: return null
        return Triple(n.time - songTime, targetX(slot, n.col), targetY(slot, n.row))
    }

    override fun cues(slot: Int): List<Cue> = notes.drop(firstLive).filter { !it.done[slot] && it.time - songTime < lead }.map {
        Cue(it, targetX(slot, it.col), targetY(slot, it.row), it.time - songTime, if (it.bomb) -1 else it.side, it.dir.dx, it.dir.dy, it.bomb)
    }

    private fun burst(x: Float, y: Float, dx: Float, dy: Float, color: Int, r: Float) {
        repeat(6) {
            val a = rng.nextFloat() * 6.283f
            shards.add(Shard(x, y, dx * 0.6f + cos(a) * 0.4f, dy * 0.6f + sin(a) * 0.4f, color, r * (0.3f + rng.nextFloat() * 0.3f)))
        }
    }

    override fun handColor(slot: Int, side: Int) = if (side == 0) Art.LEFT_HAND else Art.RIGHT_HAND

    override fun hudExtra(): String {
        val cuts = players.sumOf { it.hits }
        return hudText(cuts) { "Cut $cuts / $total" }
    }

    override fun resultDetail(p: PlayerScore) = "${p.hits} cuts, ${p.misses} misses, best combo ${p.bestCombo}"

    override fun drawWorld(c: Canvas, art: Art) {
        for (slot in 0 until playerCount) drawLanes(c, art, slot)
        for (sh in shards) {
            art.fill.color = Art.withAlpha(sh.color, (255 * (1f - sh.age / SHARD_LIFE)).toInt())
            val h = sh.size * s
            c.drawRect(sx(sh.x) - h, sy(sh.y) - h, sx(sh.x) + h, sy(sh.y) + h, art.fill)
        }
    }

    private fun drawLanes(c: Canvas, art: Art, slot: Int) {
        val vx = lanes[slot].x
        val vy = lanes[slot].y - lanes[slot].lane * 3.2f
        val r = blockR(slot) * s
        val cols = if (level == Level.HARD) 0..3 else 1..2
        for (col in cols) {
            val tint = if (col < 2) Art.LEFT_HAND else Art.RIGHT_HAND
            for (row in 0..1) {
                val x = sx(targetX(slot, col))
                val y = sy(targetY(slot, row))
                art.stroke.strokeWidth = art.u(0.25f)
                art.stroke.color = Art.withAlpha(tint, (35 + 50 * beatPulse).toInt())
                c.drawLine(sx(vx), sy(vy), x, y, art.stroke)
                art.outline(c, x - r, y - r, x + r, y + r, Art.withAlpha(tint, 90 + (80 * beatPulse).toInt()), art.u(0.35f), r * 0.25f)
            }
        }
        // Blocks in flight, far to near.
        var last = firstLive
        while (last < notes.size && notes[last].time - songTime <= lead) last++
        for (i in last - 1 downTo firstLive) {
            val n = notes[i]
            if (n.done[slot]) continue
            val until = n.time - songTime
            val p = (1f - until / lead).coerceIn(0f, 1f)
            val f = flight(slot, until, n)
            // Bright once it can be cut, faded while still too far away.
            val cuttable = !n.bomb && until <= cutFrom
            val alpha = if (cuttable) 255 else (255 * (0.35f + 0.45f * p)).toInt()
            drawBlock(c, art, sx(f.x), sy(f.y), f.r * s, n, alpha)
            if (cuttable) {
                art.outline(c, sx(f.x) - f.r * s, sy(f.y) - f.r * s, sx(f.x) + f.r * s, sy(f.y) + f.r * s,
                    if (until < early) Art.GOOD else Art.withAlpha(Color.WHITE, 170), art.u(if (until < early) 0.8f else 0.45f), f.r * s * 0.25f)
            }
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
            c.drawCircle(x, y, r * 0.3f, art.fill)
        } else {
            art.arrow(c, x, y, n.dir.dx, n.dir.dy, r * 0.6f, Art.withAlpha(Color.WHITE, alpha))
        }
    }

    override fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float) {
        val bob = sin(t * 3f) * size * 0.03f
        val r = size * 0.2f
        for (side in 0..1) {
            val x = if (side == 0) cx - size * 0.22f else cx + size * 0.22f
            val y = if (side == 0) cy + bob else cy - bob
            art.fill.color = if (side == 0) Art.LEFT_HAND else Art.RIGHT_HAND
            c.drawRoundRect(x - r, y - r, x + r, y + r, r * 0.25f, r * 0.25f, art.fill)
            art.arrow(c, x, y, 0f, if (side == 0) 1f else -1f, r * 0.55f, Color.WHITE)
        }
    }

    private companion object {
        /** One swing cuts one block: the same hand needs this long before the next. */
        const val RECUT_S = 0.12f
        /** Cut direction must be within ~65 degrees of the arrow. */
        const val DIR_DOT = 0.42f
        /** Bombs only count while they are right in front of the player. */
        const val BOMB_WINDOW = 0.12f
        const val SHARD_LIFE = 0.8f
        const val ROWS_UP = 0.65f
        const val ROW_STEP = 0.85f
        const val TOP = 0.2f
        /** Up to this many times the "perfect" margin ahead of the beat is still nice. */
        const val NICE = 2f
    }
}
