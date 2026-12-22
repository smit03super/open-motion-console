package dev.openmotion.console.games

import android.graphics.Canvas
import android.graphics.Color
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.Joint
import dev.openmotion.console.MotionGame
import dev.openmotion.console.PoseTopology
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Walls with a pose cut-out rush toward you; strike the pose before the wall arrives. Each player
 * gets a figure on their own spot whose limbs turn green as they match.
 *
 * A pose is a set of body segments pointing in given directions: straight arms, bent arms (upper
 * arm and forearm separately), the torso for leans, and thighs for leg poses. Harder poses are
 * mixed in as the round goes on. Legs are only judged when the camera can see them. Once everyone holds
 * the pose the wall speeds up, so nobody stands waiting.
 */
class ShapeShift : MotionGame(
    id = "shape_shift",
    title = "Shape Shift",
    tagline = "Match the pose before the wall hits",
    howTo = "Copy the figure and hold it until the wall is through. Holding it early speeds the wall up.",
    theme = Color.rgb(129, 140, 248),
) {
    /** A body segment, from one joint (or midpoint) toward another. */
    private enum class Seg(val leg: Boolean = false) {
        L_ARM, R_ARM,
        L_UPPER, L_FORE, R_UPPER, R_FORE,
        TORSO,
        L_THIGH(leg = true), R_THIGH(leg = true),
    }

    /**
     * Directions in degrees, screen space: 0 = right, 90 = up, 180 = left, 270 = down. The screen is a
     * mirror, so the player's left arm is on the left and "left" angles point left. [tier] 1 is simple
     * straight arms, 2 bent arms, 3 torso and legs.
     */
    private class Shape(val name: String, val tier: Int, val target: Map<Seg, Float>)

    private class Wall(val shape: Shape, val travel: Float) {
        var t = 0f
        var resolved = false
        var quality = 0f
        var after = 0f
    }

    private class Pose {
        /** Last seen angle per segment, and when; stale angles do not count. */
        val angle = FloatArray(Seg.entries.size)
        val nanos = LongArray(Seg.entries.size)
        /** When the legs were last seen; leg segments only count for players whose legs are in view. */
        var legsNanos = 0L
        /** Best match while the wall was arriving. */
        var best = 0f
        /** Seconds the pose has been held on this wall. */
        var held = 0f
        /** How well the last sighting matched. */
        var now = 0f
    }

    private val poses = Array(MAX_SLOTS) { Pose() }
    private var wall: Wall? = null
    private var gap = 0f
    private val recent = ArrayDeque<Shape>()
    private var cleared = 0
    private var walls = 0
    private var rushing = false

    override fun onRoundStart() {
        wall = null
        gap = 0.3f
        cleared = 0
        walls = 0
        recent.clear()
    }

    override fun onPose(slot: Int, joints: List<Joint>) {
        val p = poses[slot]
        fun put(seg: Seg, angle: Float?) {
            if (angle == null) return
            p.angle[seg.ordinal] = angle
            p.nanos[seg.ordinal] = nowNanos
        }
        put(Seg.L_ARM, angle(joints, PoseTopology.LEFT_SHOULDER, PoseTopology.LEFT_WRIST))
        put(Seg.R_ARM, angle(joints, PoseTopology.RIGHT_SHOULDER, PoseTopology.RIGHT_WRIST))
        put(Seg.L_UPPER, angle(joints, PoseTopology.LEFT_SHOULDER, L_ELBOW))
        put(Seg.L_FORE, angle(joints, L_ELBOW, PoseTopology.LEFT_WRIST))
        put(Seg.R_UPPER, angle(joints, PoseTopology.RIGHT_SHOULDER, R_ELBOW))
        put(Seg.R_FORE, angle(joints, R_ELBOW, PoseTopology.RIGHT_WRIST))
        put(Seg.TORSO, torsoAngle(joints))
        val left = angle(joints, PoseTopology.LEFT_HIP, L_KNEE)
        val right = angle(joints, PoseTopology.RIGHT_HIP, R_KNEE)
        put(Seg.L_THIGH, left)
        put(Seg.R_THIGH, right)
        if (left != null && right != null) p.legsNanos = nowNanos
        // Judged over the last moments, not one instant: a tracking hiccup must not cost the wall.
        val w = wall ?: return
        if (w.resolved) return
        p.now = quality(p, w.shape)
        if ((1f - w.t) * w.travel <= JUDGE_S * (if (rushing) RUSH else 1f)) p.best = maxOf(p.best, p.now)
    }

    private fun angle(j: List<Joint>, from: Int, to: Int): Float? {
        val a = j[from]
        val b = j[to]
        if (a.visibility < SEEN || b.visibility < SEEN) return null
        return direction(map.x(b.x) - map.x(a.x), map.y(b.y) - map.y(a.y))
    }

    /** Hips' midpoint to shoulders' midpoint: 90 standing straight, more when leaning left. */
    private fun torsoAngle(j: List<Joint>): Float? {
        val ids = intArrayOf(PoseTopology.LEFT_SHOULDER, PoseTopology.RIGHT_SHOULDER, PoseTopology.LEFT_HIP, PoseTopology.RIGHT_HIP)
        if (ids.any { j[it].visibility < SEEN }) return null
        val sx = (map.x(j[ids[0]].x) + map.x(j[ids[1]].x)) / 2f
        val sy = (map.y(j[ids[0]].y) + map.y(j[ids[1]].y)) / 2f
        val hx = (map.x(j[ids[2]].x) + map.x(j[ids[3]].x)) / 2f
        val hy = (map.y(j[ids[2]].y) + map.y(j[ids[3]].y)) / 2f
        return direction(sx - hx, sy - hy)
    }

    private fun direction(dx: Float, dy: Float): Float {
        val deg = Math.toDegrees(atan2(-dy, dx).toDouble()).toFloat()
        return (deg + 360f) % 360f
    }

    override fun onTick(dt: Float) {
        val w = wall
        if (w == null) {
            gap -= dt
            if (gap <= 0f) {
                val progress = (elapsed / roundSeconds).coerceIn(0f, 1f)
                val travel = when (level) {
                    Level.EASY -> 4.2f - 1.2f * progress
                    Level.NORMAL -> 3.5f - 1.3f * progress
                    Level.HARD -> 2.8f - 1.2f * progress
                }
                // No wall that could not arrive in time.
                if (timeLeft < travel) return
                val shape = pickShape(progress)
                recent.addLast(shape)
                while (recent.size > RECENT) recent.removeFirst()
                poses.forEach { it.best = 0f; it.held = 0f; it.now = 0f }
                rushing = false
                wall = Wall(shape, travel)
            }
            return
        }
        if (!w.resolved) {
            var all = true
            for (slot in 0 until playerCount) {
                if (!inView(slot)) continue
                val p = poses[slot]
                p.held = if (p.now >= PASS) p.held + dt else 0f
                if (p.held < HOLD_S) all = false
            }
            rushing = all
            w.t += dt / w.travel * if (rushing) RUSH else 1f
            // What the camera saw when the wall arrived is only known a moment later.
            if ((w.t - 1f) * w.travel >= inputLag) resolve(w)
        } else {
            w.after += dt
            if (w.after > 0.9f) {
                wall = null
                gap = 0.35f
            }
        }
    }

    /** Harder poses unlock as the round goes on; none of the last few repeats. */
    private fun pickShape(progress: Float): Shape {
        val maxTier = when (level) {
            Level.EASY -> if (progress < 0.4f) 1 else 2
            Level.NORMAL -> if (progress < 0.2f) 1 else if (progress < 0.45f) 2 else 3
            Level.HARD -> if (progress < 0.15f) 2 else 3
        }
        val pool = SHAPES.filter { it.tier <= maxTier && it !in recent }.ifEmpty { SHAPES.filter { it.tier <= maxTier } }
        return pool[rng.nextInt(pool.size)]
    }

    private fun resolve(w: Wall) {
        w.resolved = true
        walls++
        for (p in players) {
            val q = poses[p.slot].best
            w.quality = maxOf(w.quality, q)
            val x = body(p.slot).cx
            when {
                q >= 0.8f -> hit(p.slot, 300, x, 0.34f, "PERFECT")
                q >= PASS -> hit(p.slot, (120 + 150 * q).toInt(), x, 0.34f, "GOOD")
                else -> miss(p.slot, x, 0.34f, "SPLAT")
            }
        }
        if (w.quality >= PASS) {
            cleared++
            audio.play(Audio.Sfx.HIT)
        }
    }

    /** 1 = exact, 0 = [tolerance] degrees or more off on the worst judged segment. */
    private fun quality(p: Pose, shape: Shape): Float {
        var worst = 0f
        var judged = 0
        for ((seg, target) in shape.target) {
            if (!judges(p, seg)) continue
            if (!fresh(p, seg)) return 0f
            worst = maxOf(worst, angleDiff(p.angle[seg.ordinal], target) / tolerance(seg))
            judged++
        }
        return if (judged == 0) 0f else (1f - worst).coerceIn(0f, 1f)
    }

    /** Legs count only while the camera sees them: a pose must never ask for what it cannot check. */
    private fun judges(p: Pose, seg: Seg) = !seg.leg || nowNanos - p.legsNanos < STALE_NANOS

    private fun tolerance(seg: Seg): Float {
        val base = when (level) { Level.EASY -> 75f; Level.NORMAL -> 60f; Level.HARD -> 45f }
        // Forearms and thighs are short and jittery on camera; the torso barely moves, so a lean is a small angle.
        return when (seg) {
            Seg.L_FORE, Seg.R_FORE, Seg.L_THIGH, Seg.R_THIGH -> base * 1.2f
            Seg.TORSO -> base * 0.45f
            else -> base
        }
    }

    private fun fresh(p: Pose, seg: Seg) = nowNanos - p.nanos[seg.ordinal] < STALE_NANOS

    private fun matches(p: Pose, seg: Seg, target: Float) =
        judges(p, seg) && fresh(p, seg) && angleDiff(p.angle[seg.ordinal], target) < tolerance(seg) * (1f - PASS)

    private fun angleDiff(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return min(d, 360f - d)
    }

    /** The pose on the wall as segment name to angle, and the seconds until it hits; null between walls. */
    internal fun wanted(): Pair<Map<String, Float>, Float>? =
        wall?.takeIf { !it.resolved }?.let { w -> w.shape.target.mapKeys { it.key.name } to (1f - w.t) * w.travel }

    override fun hudExtra() = hudText(cleared * 1000 + walls) { "Walls $cleared / $walls" }

    override fun resultDetail(p: PlayerScore) = "${p.hits} walls cleared, ${p.misses} splats, best streak ${p.bestCombo}"

    override fun drawWorld(c: Canvas, art: Art) {
        val w = wall ?: return
        val e = if (w.resolved) 1f else (w.t * w.t).coerceAtMost(1f)
        // Wall grows from a small panel far away to the full screen.
        val width = aspect * (0.18f + 0.82f * e)
        val height = 1f * (0.18f + 0.82f * e)
        val cx = aspect / 2f
        val cy = 0.5f
        val l = sx(cx - width / 2f)
        val t = sy(cy - height / 2f)
        val r = sx(cx + width / 2f)
        val b = sy(cy + height / 2f)
        val wallColor = when {
            !w.resolved -> if (rushing) Art.mix(WALL, Art.GOOD, 0.5f) else WALL
            w.quality >= PASS -> Art.GOOD
            else -> Art.BAD
        }
        val alpha = if (w.resolved) (160 * (1f - w.after / 0.9f)).toInt() else (60 + 90 * e).toInt()
        art.fill.color = Art.withAlpha(wallColor, alpha)
        c.drawRect(l, t, r, b, art.fill)
        art.stroke.color = Art.withAlpha(Color.WHITE, alpha + 40)
        art.stroke.strokeWidth = art.u(0.5f)
        c.drawRect(l, t, r, b, art.stroke)

        art.title(c, w.shape.name, sx(cx), sy(0.95f), art.u(5f + 2f * e), Color.WHITE)
        if (w.resolved) return

        // The figure to copy, on each player's own spot, growing with the wall.
        val scale = 0.5f + 0.5f * e
        for (slot in 0 until playerCount) drawFigure(c, art, body(slot), scale, w.shape, poses[slot])
    }

    /** Stick figure in the target pose; each judged segment turns green while the player matches it. */
    private fun drawFigure(c: Canvas, art: Art, b: Body, scale: Float, shape: Shape, p: Pose) {
        val sw = b.shoulderW * scale
        val arm = b.reach * scale * 0.85f
        val torsoLen = sw * 1.6f
        val leg = sw * 1.9f
        val torso = shape.target[Seg.TORSO] ?: 90f
        // Hips stay on the player's spot; a lean tips the shoulders over them.
        val hipX = b.cx
        val hipY = b.shoulderY + sw * 1.6f
        val shX = hipX + dirX(torso) * torsoLen
        val shY = hipY + dirY(torso) * torsoLen
        // Shoulder line is square to the torso.
        val acrossX = dirX(torso - 90f) * sw / 2f
        val acrossY = dirY(torso - 90f) * sw / 2f
        val white = Art.withAlpha(Color.WHITE, 220)

        fun colorOf(vararg segs: Seg): Int {
            val judged = segs.filter { it in shape.target }
            if (judged.isEmpty()) return white
            return if (judged.all { matches(p, it, shape.target.getValue(it)) }) Art.GOOD else Art.ACCENT
        }
        fun line(x0: Float, y0: Float, x1: Float, y1: Float, color: Int, width: Float) {
            art.stroke.color = color
            art.stroke.strokeWidth = art.u(width)
            c.drawLine(sx(x0), sy(y0), sx(x1), sy(y1), art.stroke)
        }

        // Torso, shoulders and head.
        line(hipX, hipY, shX, shY, colorOf(Seg.TORSO), 2.2f)
        line(shX - acrossX, shY - acrossY, shX + acrossX, shY + acrossY, white, 2.2f)
        art.fill.color = white
        c.drawCircle(sx(shX + dirX(torso) * sw * 0.55f), sy(shY + dirY(torso) * sw * 0.55f), sw * 0.35f * s, art.fill)

        // Legs: thigh direction, shin carrying on.
        for (side in 0..1) {
            val thigh = if (side == 0) Seg.L_THIGH else Seg.R_THIGH
            val a = shape.target[thigh] ?: if (side == 0) 265f else 275f
            val fromX = hipX + (if (side == 0) -sw else sw) * 0.2f
            line(fromX, hipY, fromX + dirX(a) * leg, hipY + dirY(a) * leg, colorOf(thigh), 2.2f)
        }

        // Arms: one straight segment, or upper arm then forearm.
        for (side in 0..1) {
            val fromX = shX + if (side == 0) -acrossX else acrossX
            val fromY = shY + if (side == 0) -acrossY else acrossY
            val straight = if (side == 0) Seg.L_ARM else Seg.R_ARM
            val upper = if (side == 0) Seg.L_UPPER else Seg.R_UPPER
            val fore = if (side == 0) Seg.L_FORE else Seg.R_FORE
            val upperA = shape.target[upper] ?: shape.target[straight] ?: (if (side == 0) 250f else 290f)
            val foreA = shape.target[fore] ?: shape.target[straight] ?: upperA
            val ex = fromX + dirX(upperA) * arm / 2f
            val ey = fromY + dirY(upperA) * arm / 2f
            line(fromX, fromY, ex, ey, colorOf(straight, upper), 3f)
            line(ex, ey, ex + dirX(foreA) * arm / 2f, ey + dirY(foreA) * arm / 2f, colorOf(straight, fore), 3f)
        }
    }

    private fun dirX(deg: Float) = cos(Math.toRadians(deg.toDouble())).toFloat()
    /** Screen y grows downward, so "up" (90 degrees) is negative y. */
    private fun dirY(deg: Float) = -sin(Math.toRadians(deg.toDouble())).toFloat()

    override fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float) {
        art.fill.color = Art.withAlpha(Color.rgb(99, 102, 241), 200)
        c.drawRect(cx - size * 0.42f, cy - size * 0.4f, cx + size * 0.42f, cy + size * 0.4f, art.fill)
        art.stroke.color = Color.WHITE
        art.stroke.strokeWidth = size * 0.05f
        val y = cy - size * 0.12f
        c.drawLine(cx, y, cx, cy + size * 0.12f, art.stroke)
        val lift = sin(t * 2f) * 0.3f
        c.drawLine(cx, y, cx - size * 0.28f, y - size * (0.2f + lift * 0.3f), art.stroke)
        c.drawLine(cx, y, cx + size * 0.28f, y - size * (0.2f - lift * 0.3f), art.stroke)
        c.drawLine(cx, cy + size * 0.12f, cx - size * 0.12f, cy + size * 0.33f, art.stroke)
        c.drawLine(cx, cy + size * 0.12f, cx + size * 0.12f, cy + size * 0.33f, art.stroke)
        art.fill.color = Color.WHITE
        c.drawCircle(cx, y - size * 0.1f, size * 0.06f, art.fill)
    }

    private companion object {
        /** Match needed to clear a wall. */
        const val PASS = 0.5f
        /** Seconds before arrival during which the best match counts. */
        const val JUDGE_S = 0.4f
        /** Everyone holding the pose this long makes the wall come [RUSH] times as fast. */
        const val HOLD_S = 0.7f
        const val RUSH = 3f
        val WALL = Color.rgb(99, 102, 241)
        const val STALE_NANOS = 400_000_000L
        const val SEEN = 0.3f
        /** Shapes that may not come back right away. */
        const val RECENT = 4

        const val L_ELBOW = 13
        const val R_ELBOW = 14
        const val L_KNEE = 25
        const val R_KNEE = 26

        private fun arms(left: Float, right: Float) = mapOf(Seg.L_ARM to left, Seg.R_ARM to right)

        val SHAPES = listOf(
            // Straight arms.
            Shape("T POSE", 1, arms(180f, 0f)),
            Shape("Y POSE", 1, arms(135f, 45f)),
            Shape("REACH UP", 1, arms(100f, 80f)),
            // Well away from hanging arms (about 255 and 285), which must not pass for it.
            Shape("LOW V", 1, arms(212f, 328f)),
            Shape("LEFT HIGH", 1, arms(135f, 315f)),
            Shape("RIGHT HIGH", 1, arms(225f, 45f)),
            Shape("LEFT OUT", 1, arms(180f, 270f)),
            Shape("RIGHT OUT", 1, arms(270f, 0f)),
            Shape("ARROW", 1, arms(135f, 0f)),
            Shape("POINT UP", 1, arms(270f, 80f)),
            // Bent arms.
            Shape("GOALPOST", 2, mapOf(Seg.L_UPPER to 180f, Seg.L_FORE to 90f, Seg.R_UPPER to 0f, Seg.R_FORE to 90f)),
            Shape("ROBOT", 2, mapOf(Seg.L_UPPER to 180f, Seg.L_FORE to 270f, Seg.R_UPPER to 0f, Seg.R_FORE to 270f)),
            Shape("HANDS ON HIPS", 2, mapOf(Seg.L_UPPER to 235f, Seg.L_FORE to 315f, Seg.R_UPPER to 305f, Seg.R_FORE to 225f)),
            Shape("HANDS ON HEAD", 2, mapOf(Seg.L_UPPER to 150f, Seg.L_FORE to 20f, Seg.R_UPPER to 30f, Seg.R_FORE to 160f)),
            Shape("ARCHER", 2, mapOf(Seg.L_ARM to 180f, Seg.R_UPPER to 0f, Seg.R_FORE to 180f)),
            Shape("SALUTE", 2, mapOf(Seg.L_ARM to 270f, Seg.R_UPPER to 10f, Seg.R_FORE to 150f)),
            Shape("FLEX LEFT", 2, mapOf(Seg.L_UPPER to 180f, Seg.L_FORE to 90f, Seg.R_ARM to 270f)),
            // Torso and legs.
            Shape("LEAN LEFT", 3, mapOf(Seg.TORSO to 112f, Seg.L_ARM to 250f, Seg.R_ARM to 120f)),
            Shape("LEAN RIGHT", 3, mapOf(Seg.TORSO to 68f, Seg.L_ARM to 60f, Seg.R_ARM to 290f)),
            Shape("STAR", 3, mapOf(Seg.L_ARM to 135f, Seg.R_ARM to 45f, Seg.L_THIGH to 245f, Seg.R_THIGH to 295f)),
            Shape("WIDE STANCE", 3, mapOf(Seg.L_ARM to 180f, Seg.R_ARM to 0f, Seg.L_THIGH to 240f, Seg.R_THIGH to 300f)),
            Shape("LEFT LEG OUT", 3, mapOf(Seg.L_ARM to 135f, Seg.R_ARM to 0f, Seg.L_THIGH to 220f, Seg.R_THIGH to 270f)),
            Shape("RIGHT LEG OUT", 3, mapOf(Seg.L_ARM to 180f, Seg.R_ARM to 45f, Seg.L_THIGH to 270f, Seg.R_THIGH to 320f)),
        )
    }
}
