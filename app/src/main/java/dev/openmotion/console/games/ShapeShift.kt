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
 * gets a figure on their own spot whose arms turn green as they match.
 */
class ShapeShift : MotionGame(
    id = "shape_shift",
    title = "Shape Shift",
    tagline = "Match the pose before the wall hits",
    howTo = "Copy the figure with your arms. Hold it as the wall arrives.",
    theme = Color.rgb(129, 140, 248),
) {
    /** Arm directions in degrees, screen space: 0 = right, 90 = up, 180 = left, 270 = down. */
    private class Shape(val name: String, val left: Float, val right: Float)

    private class Wall(val shape: Shape, val travel: Float) {
        var t = 0f
        var resolved = false
        var quality = 0f
        var after = 0f
    }

    private class Arms {
        /** Last seen angle per side, and when; stale angles do not count. */
        val angle = FloatArray(2)
        val nanos = LongArray(2)
        /** Best match while the wall was arriving. */
        var best = 0f
    }

    private val arms = Array(MAX_SLOTS) { Arms() }
    private var wall: Wall? = null
    private var gap = 0f
    private var lastShape: Shape? = null
    private var cleared = 0
    private var walls = 0

    override fun onRoundStart() {
        wall = null
        gap = 0.3f
        cleared = 0
        walls = 0
    }

    override fun onPose(slot: Int, joints: List<Joint>) {
        val a = arms[slot]
        armAngle(joints, PoseTopology.LEFT_SHOULDER, PoseTopology.LEFT_WRIST)?.let { a.angle[0] = it; a.nanos[0] = nowNanos }
        armAngle(joints, PoseTopology.RIGHT_SHOULDER, PoseTopology.RIGHT_WRIST)?.let { a.angle[1] = it; a.nanos[1] = nowNanos }
        // Judged over the last moments, not one instant: a tracking hiccup must not cost the wall.
        val w = wall ?: return
        if (!w.resolved && (1f - w.t) * w.travel <= JUDGE_S) a.best = maxOf(a.best, quality(a, w.shape))
    }

    private fun armAngle(j: List<Joint>, shoulder: Int, wrist: Int): Float? {
        val s0 = j[shoulder]
        val w = j[wrist]
        if (s0.visibility < 0.3f || w.visibility < 0.3f) return null
        val dx = map.x(w.x) - map.x(s0.x)
        val dy = map.y(w.y) - map.y(s0.y)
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
                var shape = SHAPES[rng.nextInt(SHAPES.size)]
                if (shape === lastShape) shape = SHAPES[(SHAPES.indexOf(shape) + 1) % SHAPES.size]
                lastShape = shape
                arms.forEach { it.best = 0f }
                wall = Wall(shape, travel)
            }
            return
        }
        if (!w.resolved) {
            w.t += dt / w.travel
            if (w.t >= 1f) resolve(w)
        } else {
            w.after += dt
            if (w.after > 0.9f) {
                wall = null
                gap = 0.35f
            }
        }
    }

    private fun resolve(w: Wall) {
        w.resolved = true
        walls++
        for (p in players) {
            val q = arms[p.slot].best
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

    /** 1 = exact, 0 = [tolerance] degrees or more off on the worse arm. */
    private fun quality(a: Arms, shape: Shape): Float {
        if (!fresh(a, 0) || !fresh(a, 1)) return 0f
        val err = maxOf(angleDiff(a.angle[0], shape.left), angleDiff(a.angle[1], shape.right))
        return (1f - err / tolerance).coerceIn(0f, 1f)
    }

    private val tolerance: Float
        get() = when (level) { Level.EASY -> 75f; Level.NORMAL -> 60f; Level.HARD -> 45f }

    private fun fresh(a: Arms, side: Int) = nowNanos - a.nanos[side] < STALE_NANOS

    private fun matches(a: Arms, side: Int, target: Float) = fresh(a, side) && angleDiff(a.angle[side], target) < tolerance * (1f - PASS)

    private fun angleDiff(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return min(d, 360f - d)
    }

    override fun hudExtra() = hudText(cleared * 1000 + walls) { "Walls $cleared / $walls" }

    override fun resultDetail(p: PlayerScore) = "${p.hits} walls cleared, ${p.misses} splats, best streak ${p.bestCombo}"

    override fun drawWorld(c: Canvas, art: Art) {
        val w = wall ?: return
        val e = if (w.resolved) 1f else w.t * w.t
        // Wall grows from a small panel far away to the full screen.
        val full = aspect
        val width = full * (0.18f + 0.82f * e)
        val height = 1f * (0.18f + 0.82f * e)
        val cx = aspect / 2f
        val cy = 0.5f
        val l = sx(cx - width / 2f)
        val t = sy(cy - height / 2f)
        val r = sx(cx + width / 2f)
        val b = sy(cy + height / 2f)
        val wallColor = when {
            !w.resolved -> Color.rgb(99, 102, 241)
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
        for (slot in 0 until playerCount) {
            val body = body(slot)
            val a = arms[slot]
            drawFigure(c, art, body, scale, w.shape, matches(a, 0, w.shape.left), matches(a, 1, w.shape.right))
        }
    }

    private fun drawFigure(c: Canvas, art: Art, b: Body, scale: Float, shape: Shape, leftOk: Boolean, rightOk: Boolean) {
        val x = b.cx
        val y = b.shoulderY
        val sw = b.shoulderW * scale
        val arm = b.reach * scale * 0.85f
        art.stroke.color = Art.withAlpha(Color.WHITE, 220)
        art.stroke.strokeWidth = art.u(2.2f)
        val hipY = y + sw * 1.6f
        c.drawLine(sx(x - sw / 2f), sy(y), sx(x + sw / 2f), sy(y), art.stroke)
        c.drawLine(sx(x), sy(y), sx(x), sy(hipY), art.stroke)
        c.drawLine(sx(x), sy(hipY), sx(x - sw * 0.4f), sy(hipY + sw * 1.7f), art.stroke)
        c.drawLine(sx(x), sy(hipY), sx(x + sw * 0.4f), sy(hipY + sw * 1.7f), art.stroke)
        art.fill.color = art.stroke.color
        c.drawCircle(sx(x), sy(y - sw * 0.55f), sw * 0.35f * s, art.fill)
        art.stroke.strokeWidth = art.u(3f)
        for (side in 0..1) {
            val rad = Math.toRadians((if (side == 0) shape.left else shape.right).toDouble())
            val from = x + (if (side == 0) -sw else sw) / 2f
            art.stroke.color = if (if (side == 0) leftOk else rightOk) Art.GOOD else Art.ACCENT
            c.drawLine(sx(from), sy(y), sx(from + cos(rad).toFloat() * arm), sy(y - sin(rad).toFloat() * arm), art.stroke)
        }
    }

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
        const val STALE_NANOS = 400_000_000L
        // Player's left arm is shown on the left (mirrored image), so "left" angles point left.
        val SHAPES = listOf(
            Shape("T POSE", 180f, 0f),
            Shape("Y POSE", 135f, 45f),
            Shape("REACH UP", 100f, 80f),
            Shape("LOW V", 225f, 315f),
            Shape("LEFT HIGH", 135f, 315f),
            Shape("RIGHT HIGH", 225f, 45f),
            Shape("LEFT OUT", 180f, 270f),
            Shape("RIGHT OUT", 270f, 0f),
            Shape("ARROW", 135f, 0f),
        )
    }
}
