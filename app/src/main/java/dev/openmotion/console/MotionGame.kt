package dev.openmotion.console

import android.graphics.Canvas
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Shared game loop for body-controlled games. World space: screen height = 1, width = aspect,
 * y grows downward; the camera image covers the screen and pose joints map in via [CameraMap].
 *
 * The base class owns: round phases (countdown, play, over), the timer, per-player scores and
 * combos, wrist tracking (paths and fast swipes between pose frames), body anchors for placing
 * targets within reach, trails, score popups, the in-game HUD and sounds. Subclasses implement
 * the hooks. Everything runs on the render thread under the shell's lock.
 */
abstract class MotionGame(
    val id: String,
    val title: String,
    val tagline: String,
    val howTo: String,
) {
    enum class Phase { IDLE, COUNTDOWN, PLAYING, OVER }

    class PlayerScore(val slot: Int) {
        var score = 0
        var combo = 0
        var bestCombo = 0
        var hits = 0
        var misses = 0
        internal var label = ""
        internal var labelKey = -1L
    }

    /** Where a player's body is, in world units, smoothed. */
    class Body {
        var seen = false
        var cx = 0f
        var shoulderY = 0f
        var shoulderW = 0f
        var hipY = 0f
        var lastNanos = 0L
        val reach: Float get() = (shoulderW * 2.2f).coerceIn(0.2f, 0.42f)
    }

    class TrailPoint(val x: Float, val y: Float, val nanos: Long)

    class Hand {
        var x = 0f
        var y = 0f
        var vx = 0f
        var vy = 0f
        var nanos = 0L
        var valid = false
        val trail = ArrayDeque<TrailPoint>()
    }

    class Popup(val x: Float, val y: Float, val text: String, val color: Int, val size: Float) {
        var age = 0f
    }

    lateinit var audio: Audio
    protected val rng = Random(System.nanoTime())

    var phase = Phase.IDLE
        private set
    var roundSeconds = 75
        private set
    var elapsed = 0f
        private set
    val timeLeft: Float get() = max(0f, roundSeconds - elapsed)
    var nowNanos = 0L
        private set
    var aspect = 16f / 9f
        private set
    var paused = false
        private set
    /** Increments every [start]; lets callers cache per-round data. */
    var round = 0
        private set

    protected val map = CameraMap()
    private val scores = arrayOfNulls<PlayerScore>(MAX_SLOTS)
    var players: List<PlayerScore> = emptyList()
        private set
    protected val bodies = Array(MAX_SLOTS) { Body() }
    protected val hands = Array(MAX_SLOTS * 2) { Hand() }
    protected val popups = ArrayList<Popup>()
    private var flash = 0f
    private var flashColor = Color.RED
    private var countdown = 0f
    private var lastCount = 0
    private var lastUpdate = 0L
    private var lastFrame: PoseFrame? = null

    // Screen transform for the current draw call.
    protected var ox = 0f
    protected var oy = 0f
    protected var s = 1f
    protected fun sx(x: Float) = ox + x * s
    protected fun sy(y: Float) = oy + y * s

    private var timerSecs = -1
    private var timerText = ""

    // ---- Lifecycle ----

    fun start(roundSeconds: Int) {
        this.roundSeconds = roundSeconds
        elapsed = 0f
        countdown = COUNTDOWN_S
        lastCount = 0
        flash = 0f
        paused = false
        round++
        scores.fill(null)
        players = emptyList()
        popups.clear()
        hands.forEach { it.trail.clear() }
        phase = Phase.COUNTDOWN
        lastFrame?.players?.forEach { if (it.slot in 0 until MAX_SLOTS) score(it.slot) }
        onRoundStart()
    }

    /** Leaves the round without results (quit to menu). */
    fun abandon() {
        if (phase == Phase.IDLE) return
        phase = Phase.IDLE
        onRoundEnd()
    }

    fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        onPausedChanged(value)
    }

    fun update(now: Long, frame: PoseFrame?, aspect: Float, camera: CameraMap) {
        val dt = if (lastUpdate == 0L) 0f else ((now - lastUpdate) / 1e9f).coerceIn(0f, MAX_DT)
        lastUpdate = now
        nowNanos = now
        this.aspect = aspect
        map.set(camera.offX, camera.offY, camera.scaleX, camera.scaleY)
        if (paused) return

        if (frame != null && frame !== lastFrame) {
            lastFrame = frame
            ingest(frame)
        }
        when (phase) {
            Phase.COUNTDOWN -> {
                countdown -= dt
                val n = kotlin.math.ceil(countdown.toDouble()).toInt()
                if (n != lastCount && n > 0) {
                    lastCount = n
                    audio.play(Audio.Sfx.TICK)
                }
                if (countdown <= 0f) {
                    phase = Phase.PLAYING
                    audio.play(Audio.Sfx.GO)
                    onPlay()
                }
            }
            Phase.PLAYING -> {
                elapsed += dt
                onTick(dt)
                if (isFinished()) {
                    phase = Phase.OVER
                    onRoundEnd()
                    audio.play(Audio.Sfx.FANFARE)
                }
            }
            else -> Unit
        }
        val pi = popups.iterator()
        while (pi.hasNext()) {
            val p = pi.next()
            p.age += dt
            if (p.age > POPUP_LIFE) pi.remove()
        }
        flash = max(0f, flash - dt * 2.5f)
        for (h in hands) {
            while (h.trail.isNotEmpty() && now - h.trail.first().nanos > TRAIL_NANOS) h.trail.removeFirst()
        }
    }

    // ---- Hooks ----

    protected abstract fun onRoundStart()
    /** Countdown finished; the round clock starts now. */
    protected open fun onPlay() {}
    protected abstract fun onTick(dt: Float)
    protected open fun onRoundEnd() {}
    protected open fun onPausedChanged(paused: Boolean) {}
    protected open fun isFinished(): Boolean = elapsed >= roundSeconds
    /** Every wrist movement between two pose frames while playing (any speed). */
    protected open fun onHandPath(slot: Int, side: Int, x0: Float, y0: Float, x1: Float, y1: Float) {}
    /** A wrist moved faster than [MIN_SWIPE_SPEED] between two pose frames while playing. */
    protected open fun onSwipe(slot: Int, side: Int, x0: Float, y0: Float, x1: Float, y1: Float, speed: Float) {}
    /** Every tracked player on every pose frame (any phase); joints are normalized, use [map] for world. */
    protected open fun onPose(slot: Int, joints: List<Joint>) {}
    protected abstract fun drawWorld(c: Canvas, art: Art)
    /** Small status under the timer, e.g. "Saves 4". */
    protected open fun hudExtra(): String? = null
    protected open fun handColor(slot: Int, side: Int): Int = Art.playerColor(slot)
    protected open val showTrails: Boolean get() = true
    /** One line per player for the results screen. */
    open fun resultDetail(p: PlayerScore): String = "${p.hits} hits, best combo ${p.bestCombo}"
    /** Card art for the game picker; [t] is seconds for animation. */
    abstract fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float)

    // ---- Scoring helpers ----

    protected fun score(slot: Int): PlayerScore {
        val s = slot.coerceIn(0, MAX_SLOTS - 1)
        return scores[s] ?: PlayerScore(s).also {
            scores[s] = it
            players = scores.filterNotNull()
        }
    }

    /** Successful hit: combo +1, returns the points awarded (base x multiplier). */
    protected fun hit(slot: Int, base: Int, x: Float, y: Float, label: String? = null): Int {
        val p = score(slot)
        p.combo++
        p.hits++
        p.bestCombo = max(p.bestCombo, p.combo)
        val points = base * multiplier(p.combo)
        p.score += points
        popup(x, y, label?.let { "$it +$points" } ?: "+$points", Art.playerColor(slot))
        return points
    }

    protected fun miss(slot: Int, x: Float, y: Float, label: String = "MISS") {
        val p = score(slot)
        p.combo = 0
        p.misses++
        popup(x, y, label, Art.BAD)
        audio.play(Audio.Sfx.MISS)
    }

    protected fun penalty(slot: Int, points: Int, x: Float, y: Float) {
        val p = score(slot)
        p.score = max(0, p.score - points)
        p.combo = 0
        popup(x, y, "-$points", Art.BAD)
        flash(Art.BAD)
    }

    protected fun popup(x: Float, y: Float, text: String, color: Int, size: Float = 4.4f) {
        popups.add(Popup(x, y, text, color, size))
    }

    protected fun flash(color: Int) {
        flash = 1f
        flashColor = color
    }

    /** Player slot whose body is nearest to x (for misses nobody caused directly). */
    protected fun nearestSlot(x: Float): Int {
        var best = 0
        var bestD = Float.MAX_VALUE
        for (i in bodies.indices) {
            val b = bodies[i]
            if (!b.seen) continue
            val d = abs(b.cx - x)
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        return best
    }

    /** A seen body (random among players), or a default standing player in the middle of the screen. */
    protected fun anyBody(): Body {
        var count = 0
        for (b in bodies) if (b.seen && nowNanos - b.lastNanos < BODY_STALE_NANOS) count++
        if (count == 0) return defaultBody()
        var pick = rng.nextInt(count)
        for (b in bodies) if (b.seen && nowNanos - b.lastNanos < BODY_STALE_NANOS && pick-- == 0) return b
        return defaultBody()
    }

    /** The lowest-slot player currently in view (stable, for drawing shared scenery), else the default. */
    protected fun primaryBody(): Body {
        for (b in bodies) if (b.seen && nowNanos - b.lastNanos < BODY_STALE_NANOS) return b
        return defaultBody()
    }

    private val fallback = Body()
    protected fun defaultBody(): Body = fallback.apply {
        seen = false
        cx = aspect / 2f
        shoulderY = 0.42f
        shoulderW = 0.14f
        hipY = 0.75f
    }

    // ---- Input ----

    private fun ingest(frame: PoseFrame) {
        val stamp = frame.timestampNanos
        for (p in frame.players) {
            val slot = p.slot
            if (slot !in 0 until MAX_SLOTS) continue
            if (phase == Phase.PLAYING || phase == Phase.COUNTDOWN) score(slot)
            updateBody(bodies[slot], p.joints, stamp)
            onPose(slot, p.joints)
            for (side in 0..1) {
                val j = p.joints[if (side == 0) PoseTopology.LEFT_WRIST else PoseTopology.RIGHT_WRIST]
                val hand = hands[slot * 2 + side]
                if (j.visibility < MIN_VISIBILITY) {
                    hand.valid = false
                    continue
                }
                val x = map.x(j.x)
                val y = map.y(j.y)
                if (hand.valid) {
                    val segDt = (stamp - hand.nanos) / 1e9f
                    if (segDt > 0.001f && segDt <= MAX_SEG_DT) {
                        val dx = x - hand.x
                        val dy = y - hand.y
                        val len = sqrt(dx * dx + dy * dy)
                        val speed = len / segDt
                        val playing = phase == Phase.PLAYING
                        if (playing) onHandPath(slot, side, hand.x, hand.y, x, y)
                        if (speed >= MIN_SWIPE_SPEED) {
                            if (hand.trail.isEmpty() || stamp - hand.trail.last().nanos > TRAIL_NANOS / 2) {
                                hand.trail.addLast(TrailPoint(hand.x, hand.y, hand.nanos))
                            }
                            hand.trail.addLast(TrailPoint(x, y, stamp))
                            if (playing) onSwipe(slot, side, hand.x, hand.y, x, y, speed)
                        }
                    }
                }
                hand.x = x
                hand.y = y
                hand.vx = j.vx * map.scaleX
                hand.vy = j.vy * map.scaleY
                hand.nanos = stamp
                hand.valid = true
            }
        }
    }

    private fun updateBody(b: Body, j: List<Joint>, stamp: Long) {
        val ls = j[PoseTopology.LEFT_SHOULDER]
        val rs = j[PoseTopology.RIGHT_SHOULDER]
        if (ls.visibility < MIN_VISIBILITY || rs.visibility < MIN_VISIBILITY) return
        val cx = map.x((ls.x + rs.x) / 2f)
        val sy = map.y((ls.y + rs.y) / 2f)
        val sw = max(abs(map.x(ls.x) - map.x(rs.x)), 0.06f)
        val lh = j[PoseTopology.LEFT_HIP]
        val rh = j[PoseTopology.RIGHT_HIP]
        val hipY = if (lh.visibility >= MIN_VISIBILITY && rh.visibility >= MIN_VISIBILITY) map.y((lh.y + rh.y) / 2f) else sy + sw * 1.6f
        val k = if (b.seen && stamp - b.lastNanos < BODY_STALE_NANOS) BODY_SMOOTH else 1f
        b.cx += (cx - b.cx) * k
        b.shoulderY += (sy - b.shoulderY) * k
        b.shoulderW += (sw - b.shoulderW) * k
        b.hipY += (hipY - b.hipY) * k
        b.seen = true
        b.lastNanos = stamp
    }

    // ---- Drawing ----

    fun draw(c: Canvas, art: Art, left: Float, top: Float, height: Float) {
        ox = left
        oy = top
        s = height
        drawWorld(c, art)
        drawHands(c, art)

        for (p in popups) {
            val a = (1f - p.age / POPUP_LIFE).coerceIn(0f, 1f)
            art.center(c, p.text, sx(p.x), sy(p.y - p.age * 0.1f), art.u(p.size), Art.withAlpha(p.color, (255 * a).toInt()))
        }
        if (flash > 0f) {
            art.fill.color = Art.withAlpha(flashColor, (flash * 100).toInt())
            c.drawRect(ox, oy, ox + aspect * s, oy + s, art.fill)
        }
        drawHud(c, art)
        if (phase == Phase.COUNTDOWN) {
            val n = kotlin.math.ceil(countdown.toDouble()).toInt().coerceAtLeast(1)
            val pulse = 1f + (countdown % 1f) * 0.4f
            art.center(c, title.uppercase(), ox + aspect * s / 2f, oy + s * 0.28f, art.u(6f), Art.ACCENT)
            art.center(c, howTo, ox + aspect * s / 2f, oy + s * 0.36f, art.u(3.4f), Color.WHITE, bold = false)
            art.center(c, n.toString(), ox + aspect * s / 2f, oy + s * 0.62f, art.u(22f * pulse), Color.WHITE)
        }
    }

    private fun drawHands(c: Canvas, art: Art) {
        if (showTrails) {
            for (i in hands.indices) {
                val trail = hands[i].trail
                if (trail.size < 2) continue
                val color = handColor(i / 2, i % 2)
                for (k in 1 until trail.size) {
                    val a = trail[k - 1]
                    val b = trail[k]
                    val life = (1f - (nowNanos - b.nanos).toFloat() / TRAIL_NANOS).coerceIn(0f, 1f)
                    if (life <= 0f) continue
                    art.stroke.color = Art.withAlpha(color, (200 * life).toInt())
                    art.stroke.strokeWidth = art.u(1f + 3f * life)
                    c.drawLine(sx(a.x), sy(a.y), sx(b.x), sy(b.y), art.stroke)
                    art.stroke.color = Art.withAlpha(Color.WHITE, (220 * life).toInt())
                    art.stroke.strokeWidth = art.u(0.4f + life)
                    c.drawLine(sx(a.x), sy(a.y), sx(b.x), sy(b.y), art.stroke)
                }
            }
        }
        // Hands drawn where they are now: extrapolated past the last pose frame (render runs at 60 fps).
        for (i in hands.indices) {
            val h = hands[i]
            if (!h.valid || nowNanos - h.nanos > HAND_STALE_NANOS) continue
            val ahead = ((nowNanos - h.nanos) / 1e9f).coerceIn(0f, MAX_EXTRAPOLATE_S)
            val x = sx(h.x + h.vx * ahead)
            val y = sy(h.y + h.vy * ahead)
            val color = handColor(i / 2, i % 2)
            art.fill.color = Art.withAlpha(color, 90)
            c.drawCircle(x, y, art.u(3.6f), art.fill)
            art.fill.color = color
            c.drawCircle(x, y, art.u(2f), art.fill)
            art.fill.color = Color.WHITE
            c.drawCircle(x, y, art.u(0.8f), art.fill)
        }
    }

    private fun drawHud(c: Canvas, art: Art) {
        if (phase != Phase.PLAYING && phase != Phase.COUNTDOWN) return
        val cx = ox + aspect * s / 2f
        val secs = kotlin.math.ceil(timeLeft.toDouble()).toInt()
        if (secs != timerSecs) {
            timerSecs = secs
            timerText = secs.toString()
        }
        art.panel(c, cx - art.u(7f), oy + art.u(1f), cx + art.u(7f), oy + art.u(10.5f))
        art.center(c, timerText, cx, oy + art.u(8.5f), art.u(7f), if (secs <= 10) Art.BAD else Color.WHITE)
        hudExtra()?.let { art.center(c, it, cx, oy + art.u(14f), art.u(3f), Art.MUTED) }

        var y = oy + art.u(6f)
        val right = ox + aspect * s - art.u(2f)
        for (p in players) {
            val key = p.score.toLong() * 10_000L + p.combo
            if (key != p.labelKey) {
                p.labelKey = key
                val m = multiplier(p.combo)
                p.label = "P${p.slot + 1}  ${p.score}" + if (p.combo >= 2) "   ${p.combo} combo" + (if (m > 1) " x$m" else "") else ""
            }
            art.right(c, p.label, right, y, art.u(4.4f), Art.playerColor(p.slot))
            y += art.u(5.4f)
        }
    }

    companion object {
        const val MAX_SLOTS = 4
        const val POPUP_LIFE = 0.9f
        const val TRAIL_NANOS = 250_000_000L
        const val MIN_SWIPE_SPEED = 1.1f
        private const val COUNTDOWN_S = 3f
        private const val MAX_DT = 0.05f
        private const val MAX_SEG_DT = 0.2f
        private const val MIN_VISIBILITY = 0.3f
        private const val BODY_SMOOTH = 0.2f
        private const val BODY_STALE_NANOS = 1_500_000_000L
        private const val HAND_STALE_NANOS = 300_000_000L
        private const val MAX_EXTRAPOLATE_S = 0.04f

        /** x1 for combos 1-7, then +1 every 8 hits, up to x4. */
        fun multiplier(combo: Int): Int = 1 + min(max(combo - 1, 0) / 8, 3)

        fun distToSegment(px: Float, py: Float, x0: Float, y0: Float, x1: Float, y1: Float): Float {
            val dx = x1 - x0
            val dy = y1 - y0
            val len2 = dx * dx + dy * dy
            val t = if (len2 < 1e-9f) 0f else (((px - x0) * dx + (py - y0) * dy) / len2).coerceIn(0f, 1f)
            val ex = px - (x0 + t * dx)
            val ey = py - (y0 + t * dy)
            return sqrt(ex * ex + ey * ey)
        }
    }
}
