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

/** Walls with a pose cut-out rush toward you; strike the pose before the wall arrives. */
class ShapeShift : MotionGame(
    id = "shape_shift",
    title = "Shape Shift",
    tagline = "Match the pose before the wall hits",
    howTo = "Copy the figure with your arms. Hold it as the wall arrives.",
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
        var seen = false
        var left = 270f
        var right = 270f
        var leftSeen = false
        var rightSeen = false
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
        if (slot !in arms.indices) return
        val a = arms[slot]
        a.seen = true
        a.leftSeen = armAngle(joints, PoseTopology.LEFT_SHOULDER, PoseTopology.LEFT_WRIST)?.also { a.left = it } != null
        a.rightSeen = armAngle(joints, PoseTopology.RIGHT_SHOULDER, PoseTopology.RIGHT_WRIST)?.also { a.right = it } != null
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
                var shape = SHAPES[rng.nextInt(SHAPES.size)]
                if (shape === lastShape) shape = SHAPES[(SHAPES.indexOf(shape) + 1) % SHAPES.size]
                lastShape = shape
                wall = Wall(shape, 3.4f - 1.4f * progress)
                walls++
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
        var bestQ = 0f
        for (p in players) {
            val a = arms[p.slot]
            if (!a.seen) continue
            val q = quality(a, w.shape)
            bestQ = maxOf(bestQ, q)
            val x = primaryBody().cx
            when {
                q >= 0.85f -> hit(p.slot, 300, x, 0.3f, "PERFECT")
                q >= 0.55f -> hit(p.slot, (120 + 150 * q).toInt(), x, 0.3f, "GOOD")
                else -> miss(p.slot, x, 0.3f, "SPLAT")
            }
        }
        w.quality = bestQ
        if (bestQ >= 0.55f) {
            cleared++
            audio.play(Audio.Sfx.HIT)
        } else {
            flash(Art.BAD)
        }
    }

    /** 1 = exact, 0 = 50 degrees or more off on average. */
    private fun quality(a: Arms, shape: Shape): Float {
        if (!a.leftSeen || !a.rightSeen) return 0f
        val err = (angleDiff(a.left, shape.left) + angleDiff(a.right, shape.right)) / 2f
        return (1f - err / 50f).coerceIn(0f, 1f)
    }

    private fun angleDiff(a: Float, b: Float): Float {
        val d = abs(a - b) % 360f
        return min(d, 360f - d)
    }

    override fun hudExtra() = "Walls $cleared / $walls"

    override fun resultDetail(p: PlayerScore) = "${p.hits} walls cleared, ${p.misses} splats, best streak ${p.bestCombo}"

    override fun drawWorld(c: Canvas, art: Art) {
        val body = primaryBody()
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
            w.quality >= 0.55f -> Art.GOOD
            else -> Art.BAD
        }
        val alpha = if (w.resolved) (160 * (1f - w.after / 0.9f)).toInt() else (60 + 90 * e).toInt()
        art.fill.color = Art.withAlpha(wallColor, alpha)
        c.drawRect(l, t, r, b, art.fill)
        art.stroke.color = Art.withAlpha(Color.WHITE, alpha + 40)
        art.stroke.strokeWidth = art.u(0.5f)
        c.drawRect(l, t, r, b, art.stroke)

        // The cut-out figure, sized to the player and scaled with the wall.
        val figScale = 0.35f + 0.65f * e
        val fx = body.cx + (cx - body.cx) * (1f - e)
        drawFigure(c, art, fx, body.shoulderY, body.shoulderW * figScale, body.reach * figScale, w.shape, Art.withAlpha(Color.WHITE, 235))
        art.center(c, w.shape.name, sx(cx), t + art.u(6f), art.u(3.6f + 2f * e), Color.WHITE)

        // Live feedback: how close each arm is.
        if (!w.resolved) {
            for (p in players) {
                val a = arms[p.slot]
                if (!a.seen) continue
                val lOk = a.leftSeen && angleDiff(a.left, w.shape.left) < 25f
                val rOk = a.rightSeen && angleDiff(a.right, w.shape.right) < 25f
                val y = sy(0.94f) - p.slot * art.u(5f)
                art.center(c, "P${p.slot + 1}  LEFT ${if (lOk) "OK" else "--"}   RIGHT ${if (rOk) "OK" else "--"}", sx(cx), y, art.u(3.2f), if (lOk && rOk) Art.GOOD else Art.MUTED)
            }
        }
    }

    /** Stick figure with arms at the shape's angles: shoulders at (x, y), [sw] shoulder width, [arm] arm length (world units). */
    private fun drawFigure(c: Canvas, art: Art, x: Float, y: Float, sw: Float, arm: Float, shape: Shape, color: Int) {
        art.stroke.color = color
        art.stroke.strokeWidth = art.u(2.2f)
        val hipY = y + sw * 1.6f
        c.drawLine(sx(x - sw / 2f), sy(y), sx(x + sw / 2f), sy(y), art.stroke)
        c.drawLine(sx(x), sy(y), sx(x), sy(hipY), art.stroke)
        c.drawLine(sx(x), sy(hipY), sx(x - sw * 0.4f), sy(hipY + sw * 1.7f), art.stroke)
        c.drawLine(sx(x), sy(hipY), sx(x + sw * 0.4f), sy(hipY + sw * 1.7f), art.stroke)
        art.fill.color = color
        c.drawCircle(sx(x), sy(y - sw * 0.55f), sw * 0.35f * s, art.fill)
        for ((sxw, deg) in listOf(x - sw / 2f to shape.left, x + sw / 2f to shape.right)) {
            val rad = Math.toRadians(deg.toDouble())
            c.drawLine(sx(sxw), sy(y), sx(sxw + cos(rad).toFloat() * arm * 0.85f), sy(y - sin(rad).toFloat() * arm * 0.85f), art.stroke)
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
