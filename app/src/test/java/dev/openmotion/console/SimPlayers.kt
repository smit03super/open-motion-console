package dev.openmotion.console

import dev.openmotion.console.games.PulseBlades
import dev.openmotion.console.games.RooftopCourier
import dev.openmotion.console.games.ShapeShift
import dev.openmotion.console.games.Updraft
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** How a simulated player plays. Times in seconds, distances in screen heights. */
internal enum class Style(
    /** From something appearing on screen to starting to act on it. */
    val notice: Float,
    val aimError: Float,
    val timeError: Float,
    val handSpeed: Float,
    /** Share of targets never noticed. */
    val skips: Float,
    val angleError: Float,
) {
    COMPETENT(0.25f, 0.018f, 0.06f, 3f, 0f, 7f),
    CLUMSY(0.5f, 0.045f, 0.14f, 1.4f, 0.12f, 14f),
    /** Hangs their arms, sways a little. */
    IDLE(9f, 0f, 0f, 1f, 1f, 0f),
    /** Swings both arms at random as fast as they can, rocking and bobbing, without looking. */
    FLAILING(9f, 0f, 0f, 3.2f, 1f, 0f),
    /** Stands with both arms out and never moves. */
    HOLDING(9f, 0f, 0f, 2f, 1f, 0f),
}

/** A body in world units (screen height = 1) with real arm lengths, and what the camera makes of it. */
internal class SimBody(val slot: Int, var cx: Float, var shoulderY: Float, val width: Float, val legsSeen: Boolean, seed: Int) {
    private val rnd = java.util.Random(seed.toLong())
    private val segment = width * 0.85f

    /** Shoulders' offset from standing straight, in shoulder widths, and where they are going. */
    var lean = 0f
    var drop = 0f
    var leanTo = 0f
    var dropTo = 0f
    var trunkSpeed = 2.2f
    /** Fastest each hand goes. */
    val handSpeeds = floatArrayOf(3f, 3f)
    var lostHands = 0f
    val thighs = floatArrayOf(265f, 275f)

    // Elbow and hand of each arm, from its shoulder.
    private val at = Array(2) { FloatArray(4) }
    private val to = Array(2) { FloatArray(4) }
    private val speed = FloatArray(2)

    init {
        for (side in 0..1) { rest(side); to[side].copyInto(at[side]) }
    }

    fun shoulderX(side: Int) = cx + (lean + if (side == 0) -0.5f else 0.5f) * width
    private fun shouldersY() = shoulderY + drop * width
    fun handX(side: Int) = shoulderX(side) + at[side][2]
    fun handY(side: Int) = shouldersY() + at[side][3]

    /** Arm angles on screen: 0 = right, 90 = up. */
    fun pose(side: Int, upper: Float, fore: Float) {
        val u = upper * PI.toFloat() / 180f
        val f = fore * PI.toFloat() / 180f
        val a = to[side]
        a[0] = cos(u) * segment
        a[1] = -sin(u) * segment
        a[2] = a[0] + cos(f) * segment
        a[3] = a[1] - sin(f) * segment
    }

    fun rest(side: Int) = if (side == 0) pose(0, 262f, 268f) else pose(1, 278f, 272f)

    /** Hands loosely in front, ready to move. */
    fun ready(side: Int) = reachFor(side, shoulderX(side) + (if (side == 0) -0.2f else 0.2f) * width, shouldersY() + 0.7f * width)

    /** Moves the hand toward (x, y), as far as the arm goes; the elbow hangs down or out. */
    fun reachFor(side: Int, x: Float, y: Float) {
        var dx = x - shoulderX(side)
        var dy = y - shouldersY()
        val full = segment * 1.98f
        val d = max(hypot(dx, dy), 1e-3f)
        if (d > full) { dx *= full / d; dy *= full / d }
        val len = min(d, full)
        val off = sqrt(max(segment * segment - len * len / 4f, 0f))
        val nx = -dy / max(d, 1e-3f).coerceAtMost(full)
        val ny = dx / max(d, 1e-3f).coerceAtMost(full)
        val sign = if (abs(ny) > 0.2f) (if (ny > 0f) 1f else -1f) else if ((nx < 0f) == (side == 0)) 1f else -1f
        val a = to[side]
        a[0] = dx / 2f + nx * off * sign
        a[1] = dy / 2f + ny * off * sign
        a[2] = dx
        a[3] = dy
    }

    /** The hand is at (x, y) at once. */
    fun jumpTo(side: Int, x: Float, y: Float) {
        reachFor(side, x, y)
        to[side].copyInto(at[side])
    }

    fun step(dt: Float) {
        lean += (leanTo - lean).coerceIn(-trunkSpeed * dt, trunkSpeed * dt)
        drop += (dropTo - drop).coerceIn(-trunkSpeed * dt, trunkSpeed * dt)
        for (side in 0..1) {
            var moved = 0f
            for (k in 0..1) {
                val dx = to[side][k * 2] - at[side][k * 2]
                val dy = to[side][k * 2 + 1] - at[side][k * 2 + 1]
                val d = hypot(dx, dy)
                if (d < 1e-5f) continue
                val go = min(d, min(d / 0.05f, handSpeeds[side]) * dt)
                at[side][k * 2] += dx / d * go
                at[side][k * 2 + 1] += dy / d * go
                moved = max(moved, go)
            }
            speed[side] = moved / dt
        }
    }

    /** What the pose model reports: jittery, and fast hands blur out of sight in a quarter of the pictures. */
    fun seen(map: CameraMap): List<Joint> {
        val j = MutableList(PoseTopology.COUNT) { Joint(0.5f, 0.6f, 0f) }
        fun put(i: Int, x: Float, y: Float, noise: Float, visibility: Float = 0.85f) {
            j[i] = Joint(
                (x + rnd.nextGaussian().toFloat() * noise - map.offX) / map.scaleX,
                (y + rnd.nextGaussian().toFloat() * noise - map.offY) / map.scaleY, visibility,
            )
        }
        val y = shouldersY()
        val fine = width * 0.015f
        put(0, cx + lean * width * 1.2f, y - width * 0.6f, fine)
        for (side in 0..1) {
            val sx = shoulderX(side)
            put(11 + side, sx, y, fine)
            val a = at[side]
            val noise = width * if (speed[side] > 1.2f) 0.07f else 0.035f
            val lost = rnd.nextFloat() < (if (speed[side] > 1.2f) 0.25f else 0f) + lostHands
            put(13 + side, sx + a[0], y + a[1], width * 0.03f)
            val v = if (lost) 0.05f else 0.8f
            put(15 + side, sx + a[0] + (a[2] - a[0]) * 0.8f, y + a[1] + (a[3] - a[1]) * 0.8f, noise, v)
            put(19 + side, sx + a[2], y + a[3], noise, v)
            val hx = cx + (if (side == 0) -0.35f else 0.35f) * width
            val hy = shoulderY + drop * width * 0.6f + 1.45f * width
            put(23 + side, hx, hy, width * 0.03f, if (hy < 1f) 0.8f else 0.1f)
            val angle = thighs[side] * PI.toFloat() / 180f
            put(25 + side, hx + cos(angle) * width * 1.1f, hy - sin(angle) * width * 1.1f, width * 0.03f, if (legsSeen) 0.8f else 0.05f)
        }
        return j
    }
}

/** Plays any game in one [Style], from what [MotionGame.cues] says is on screen. */
internal class SimPlayer(private val game: MotionGame, private val body: SimBody, private val style: Style, seed: Int) {
    private val rnd = java.util.Random(seed * 31L + 5)
    private class Plan(val seenAt: Float, val dx: Float, val dy: Float, val dt: Float, val skip: Boolean, val flip: Boolean)
    private val plans = HashMap<Any, Plan>()
    private val slot get() = body.slot
    private val swingAt = Array<Any?>(2) { null }
    private var flailNext = FloatArray(2)
    private var fogAt = 0f
    private var steer = 0f

    init { body.handSpeeds.fill(style.handSpeed) }

    private fun gauss(sd: Float) = rnd.nextGaussian().toFloat() * sd

    private fun plan(key: Any, t: Float) = plans.getOrPut(key) {
        Plan(t, gauss(style.aimError), gauss(style.aimError), gauss(style.timeError), rnd.nextFloat() < style.skips, rnd.nextBoolean())
    }

    fun act(t: Float) {
        when (style) {
            Style.IDLE -> {
                for (side in 0..1) body.rest(side)
                body.leanTo = 0.05f * sin(t * 0.7f)
            }
            Style.HOLDING -> { body.pose(0, 165f, 165f); body.pose(1, 15f, 15f) }
            Style.FLAILING -> flail(t)
            else -> when (game.id) {
                "pulse_blades" -> blades(t)
                "lantern_slash" -> lanterns(t)
                "keeper", "pop_pads" -> touch(t)
                "rooftop_courier" -> courier(t)
                "updraft" -> fly(t)
                "fog_painters" -> wipe(t)
                "shape_shift" -> shape(t)
                else -> error(game.id)
            }
        }
    }

    private fun flail(t: Float) {
        for (side in 0..1) {
            if (t < flailNext[side]) continue
            flailNext[side] = t + 0.15f + rnd.nextFloat() * 0.15f
            val angle = rnd.nextFloat() * 6.283f
            val far = body.width * (0.8f + 0.9f * rnd.nextFloat())
            body.reachFor(side, body.shoulderX(side) + cos(angle) * far, body.shoulderY + sin(angle) * far)
        }
        body.leanTo = 0.7f * sin(t * 5.5f)
        body.dropTo = max(0f, 0.6f * sin(t * 3.7f))
    }

    /** Puts a hand on each target in turn, soonest first. */
    private fun touch(t: Float) {
        val free = booleanArrayOf(true, true)
        for (cue in game.cues(slot).sortedBy { it.due }) {
            val p = plan(cue.key, t)
            if (p.skip || cue.avoid || t - p.seenAt < style.notice) continue
            val near = if (cue.x < body.cx) 0 else 1
            val side = if (cue.side >= 0) cue.side else if (free[near]) near else 1 - near
            if (!free[side]) continue
            free[side] = false
            // Clumsy hands correct themselves after a moment.
            val fix = if (t - p.seenAt > style.notice + 0.5f) 0.4f else 1f
            go(side, cue.x + p.dx * fix, cue.y + p.dy * fix, t)
        }
        for (side in 0..1) if (free[side]) body.ready(side)
    }

    /** Moves a hand to (x, y), around traps for those who notice them. */
    private fun go(side: Int, x: Float, y: Float, t: Float) {
        val hx = body.handX(side)
        val hy = body.handY(side)
        val trap = if (style != Style.COMPETENT) null else game.cues(slot).firstOrNull {
            it.avoid && t - plan(it.key, t).seenAt > style.notice && MotionGame.distToSegment(it.x, it.y, hx, hy, x, y) < 0.1f
        }
        if (trap == null) return body.reachFor(side, x, y)
        // Past it on the side away from its middle, at right angles to the straight way.
        val len = max(hypot(x - hx, y - hy), 0.01f)
        val nx = -(y - hy) / len
        val ny = (x - hx) / len
        val away = if ((hx - trap.x) * nx + (hy - trap.y) * ny >= 0f) 0.15f else -0.15f
        body.reachFor(side, trap.x + nx * away, trap.y + ny * away)
    }

    private fun blades(t: Float) {
        for (side in 0..1) {
            val cue = game.cues(slot).filter { it.side == side && plan(it.key, t).let { p -> !p.skip && t - p.seenAt > style.notice } }.minByOrNull { it.due }
            if (cue == null || cue.due > 1.2f) { body.handSpeeds[side] = 0.55f; body.ready(side); continue }
            val p = plan(cue.key, t)
            val any = cue.vx == 0f && cue.vy == 0f
            val dx = cue.vx
            val dy = if (any) (if (p.flip) 1f else -1f) else cue.vy
            // The TV shows the block a moment late, and that is what they swing at.
            val swing = cue.due + SCREEN_LAG + p.dt < 0.08f
            val k = if (swing) 0.15f else -0.2f
            // Unhurried on the way to where the swing starts.
            body.handSpeeds[side] = if (swing) style.handSpeed else 0.55f
            body.reachFor(side, cue.x + p.dx + dx * k, cue.y + p.dy + dy * k)
        }
    }

    private fun lanterns(t: Float) {
        val cues = game.cues(slot)
        val taken = HashSet<Any>()
        for (side in 0..1) {
            val best = cues.filter { c ->
                val p = plan(c.key, t)
                !c.avoid && c.key !in taken && !p.skip && t - p.seenAt > style.notice && c.y < 0.85f &&
                    (style != Style.COMPETENT || cues.none { it.avoid && crosses(it, c, side) })
            }.minByOrNull { hypot(it.x - body.handX(side), it.y - body.handY(side)) }
            if (best == null) { body.ready(side); continue }
            taken += best.key
            val p = plan(best.key, t)
            val ahead = 0.15f
            val x = best.x + best.vx * ahead + p.dx
            val y = best.y + best.vy * ahead + p.dy
            val dx = x - body.handX(side)
            val dy = y - body.handY(side)
            val d = max(hypot(dx, dy), 0.01f)
            body.reachFor(side, x + dx / d * 0.12f, y + dy / d * 0.12f)
        }
    }

    /** Swinging at [target] now would hit [orb], which moves meanwhile. */
    private fun crosses(orb: MotionGame.Cue, target: MotionGame.Cue, side: Int): Boolean {
        val x = target.x + (target.x - body.handX(side)) * 0.3f
        val y = target.y + (target.y - body.handY(side)) * 0.3f
        return MotionGame.distToSegment(orb.x + orb.vx * 0.12f, orb.y + orb.vy * 0.12f, body.handX(side), body.handY(side), x, y) < 0.17f
    }

    private fun courier(t: Float) {
        val next = (game as RooftopCourier).nextDodge()
        body.leanTo = 0f
        body.dropTo = 0f
        body.trunkSpeed = if (style == Style.COMPETENT) 2.4f else 1.5f
        if (next != null) {
            // One plan per obstacle: its arrival time tells them apart.
            val p = plan((game.elapsed + next.second).times(50).toInt() / 5, t)
            val size = if (style == Style.COMPETENT) 0.85f else 0.7f + p.dx * 4f
            if (!p.skip && next.second + SCREEN_LAG + p.dt < (if (style == Style.COMPETENT) 0.65f else 0.6f)) when (next.first) {
                RooftopCourier.Dodge.LEFT -> body.leanTo = -size
                RooftopCourier.Dodge.RIGHT -> body.leanTo = size
                RooftopCourier.Dodge.DUCK -> body.dropTo = size
            }
        }
        touch(t)
    }

    private fun fly(t: Float) {
        val sky = game as Updraft
        val x = sky.across(slot)
        val y = sky.altitude(slot)
        val good = style == Style.COMPETENT
        val cues = sky.cues(slot)
        val seed = cues.filter { !it.avoid && plan(it.key, t).let { p -> !p.skip && t - p.seenAt > style.notice } }
            .minByOrNull { hypot(it.x - x, it.y - y) }
        var goal = seed?.y ?: 0.4f
        val cloud = cues.firstOrNull { it.avoid && abs(it.x - x) < 0.45f && abs(it.y - y) < 0.2f }
        if (good && cloud != null) goal = if (cloud.y > 0.5f) cloud.y - 0.3f else cloud.y + 0.3f
        val aim = ((seed?.x ?: 0f) * 0.8f + (seed?.let { plan(it.key, t).dx * 2f } ?: 0f)).coerceIn(-0.9f, 0.9f)
        body.trunkSpeed = if (good) 1.2f else 0.7f
        // They see where the bird ends up and correct.
        steer = if (seed == null) 0f else (steer + (seed.x - x) / 60f * if (good) 1.5f else 0.8f).coerceIn(-0.5f, 0.5f)
        body.leanTo = (aim + steer).coerceIn(-1f, 1f)
        val up = goal - y
        val height = when {
            up > 0.03f -> (if (good) 0.8f else 0.55f) * sin(t * if (good) 6.5f else 5f)
            up > -0.12f -> 0f
            else -> -0.95f
        }
        val a = Math.toDegrees(kotlin.math.asin(height.toDouble())).toFloat()
        body.pose(0, 180f - a, 180f - a)
        body.pose(1, a, a)
    }

    private fun wipe(t: Float) {
        if (t < fogAt) return
        fogAt = t + if (style == Style.COMPETENT) 0.1f else 0.2f
        val all = game.cues(slot)
        val moth = all.firstOrNull { it.avoid }
        // Careful players leave the fog right beside the moth for last.
        val cues = all.filter { !it.avoid && (moth == null || style != Style.COMPETENT || hypot(it.x - moth.x, it.y - moth.y) > 0.075f) }
        for (side in 0..1) {
            val mine = cues.filter { (it.x < body.cx) == (side == 0) }.ifEmpty { cues }
            // A nearby patch, not the very next speck: people wipe in strokes.
            val spot = if (mine.isEmpty()) null else List(6) { mine[rnd.nextInt(mine.size)] }.minByOrNull { hypot(it.x - body.handX(side), it.y - body.handY(side)) }
            if (spot == null) body.ready(side) else go(side, spot.x + gauss(style.aimError), spot.y + gauss(style.aimError), t)
        }
    }

    private var shown: Any? = null
    private fun shape(t: Float) {
        val want = (game as ShapeShift).wanted()
        body.leanTo = 0f
        body.thighs[0] = 265f
        body.thighs[1] = 275f
        if (want == null) { shown = null; body.ready(0); body.ready(1); return }
        if (shown == null) shown = "wall ${rnd.nextInt()}"
        val p = plan(shown!!, t)
        // Working out a pose takes longer than spotting a target.
        if (p.skip || t - p.seenAt < style.notice * 2.5f) return
        val scale = style.angleError / style.aimError
        val e1 = p.dx * scale
        val e2 = p.dy * scale
        val pose = want.first
        for (side in 0..1) {
            val k = if (side == 0) "L" else "R"
            val straight = pose["${k}_ARM"]
            val hang = if (side == 0) 262f else 278f
            val upper = pose["${k}_UPPER"] ?: straight ?: hang
            body.pose(side, upper + e1, (pose["${k}_FORE"] ?: straight ?: upper) + e2)
            pose["${k}_THIGH"]?.let { body.thighs[side] = it }
        }
        pose["TORSO"]?.let { body.leanTo = if (it > 90f) -0.5f else 0.5f }
    }

    companion object { const val SCREEN_LAG = 0.05f }
}

/** Runs whole rounds without drawing: 60 Hz game loop, 30 Hz camera, poses ready [latency] seconds later. */
internal class SimRound(
    val game: MotionGame, level: MotionGame.Level, styles: List<Style>, seed: Long,
    private val aspect: Float = 16f / 9f, private val width: Float = 0.17f, shoulderY: Float = 0.42f, legsSeen: Boolean = false,
    private val latency: Float = 0.08f, seconds: Int = 60,
    /** Two players sharing one pass per picture: each is only seen in every other one. */
    private val takingTurns: Boolean = styles.size > 1,
    /** Share of pictures in which a wrist is not found, on top of fast swings. */
    private val lostHands: Float = 0f,
    /** When the round starts, for playing the same game twice. */
    private val start: Long = 1_000_000_000_000L,
    /** Moves the bodies instead of [styles]. */
    private val act: ((SimBody, Float) -> Unit)? = null,
    centers: List<Float> = List(styles.size) { (it + 0.5f) / styles.size + if (styles.size > 1) (0.5f - it) * 0.06f else 0f },
) {
    val map = CameraMap(0f, 0f, aspect, 1f)
    val bodies = styles.mapIndexed { i, _ -> SimBody(i, aspect * centers[i], shoulderY, width, legsSeen, seed.toInt() + i).also { it.lostHands = lostHands } }
    private val players = styles.mapIndexed { i, s -> SimPlayer(game, bodies[i], s, seed.toInt() + 7 * i) }
    /** Players out of the camera's sight. */
    val hidden = HashSet<Int>()
    private val smoother = PlayerSmoother(2)
    private val waiting = ArrayDeque<PoseFrame>()
    private var last = arrayOfNulls<PlayerPose>(2)
    private var pose: PoseFrame? = null
    private var tick = 0L
    val time get() = tick / 60f

    init {
        // Sets the picture's shape before the round lays itself out.
        game.update(start, null, aspect, map)
        (game as? PulseBlades)?.silent = true
        game.start(MotionGame.Setup(seconds, List(styles.size) { "P${it + 1}" }, level, seed = seed))
    }

    fun step() {
        tick++
        val now = start + tick * 1_000_000_000L / 60
        for (i in players.indices) {
            if (act != null) act.invoke(bodies[i], time) else players[i].act(time)
            bodies[i].step(1f / 60f)
        }
        if (tick % 2 == 0L) {
            val ready = now + (latency * 1e9f).toLong()
            val turn = (tick / 2 % bodies.size).toInt()
            waiting.addLast(PoseFrame(bodies.filter { it.slot !in hidden }.mapNotNull { b ->
                if (!takingTurns || b.slot == turn) smoother.update(b.slot, b.seen(map), now, ready).also { last[b.slot] = it }
                else last[b.slot]?.let { PlayerPose(it.slot, it.joints, fresh = false) }
            }, 640, 360, 15, (latency * 1000).toLong(), ready, now))
        }
        while (waiting.isNotEmpty() && waiting.first().timestampNanos <= now) pose = waiting.removeFirst()
        game.update(now, pose, aspect, map)
    }

    fun run(seconds: Float) = repeat((seconds * 60).toInt()) { step() }

    /** Plays until the round's clock shows [seconds]. */
    fun until(seconds: Float) = untilTrue { game.elapsed >= seconds }

    fun untilTrue(done: () -> Boolean) {
        var left = 60 * 200
        while (!done()) { check(left-- > 0) { "${game.id}: waited too long" }; step() }
    }

    fun finish(): List<MotionGame.PlayerScore> {
        untilTrue { game.phase == MotionGame.Phase.OVER }
        return game.players
    }
}
