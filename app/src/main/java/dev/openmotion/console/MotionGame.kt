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
 * the hooks. Only the players picked in the lobby take part: anyone else the tracker reports is
 * ignored. The round waits for everyone before it starts and freezes while nobody is in view.
 * Everything runs on the render thread under the shell's lock.
 */
abstract class MotionGame(
    val id: String,
    val title: String,
    val tagline: String,
    val howTo: String,
    /** Card and lobby tint. */
    val theme: Int,
) {
    enum class Level(val label: String) { EASY("Easy"), NORMAL("Normal"), HARD("Hard") }

    /** One round's options, chosen in the lobby. [names] has one entry per player, slot order. */
    class Setup(
        val roundSeconds: Int, val names: List<String>, val level: Level, val beatOffsetMs: Int = 0,
        /** Rounds with the same seed bring the same targets. */
        val seed: Long = System.nanoTime(),
    )

    /**
     * Something on screen a player reacts to, in world units: where it is now, how it moves, and the
     * seconds until it must be dealt with. [side] is the hand it needs (-1 for either).
     */
    internal class Cue(
        val key: Any, val x: Float, val y: Float, val due: Float, val side: Int = -1,
        val vx: Float = 0f, val vy: Float = 0f, val avoid: Boolean = false,
    )

    enum class Phase { IDLE, COUNTDOWN, PLAYING, OVER }

    class PlayerScore(val slot: Int, val name: String) {
        var score = 0
        var combo = 0
        var bestCombo = 0
        var hits = 0
        var misses = 0
        internal var scoreText = "0"
        internal var scoreShown = 0
        internal var comboText = ""
        internal var comboShown = 0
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
        /** The moment the position is valid for (it may be predicted), and when the camera saw it. */
        var nanos = 0L
        var captureNanos = 0L
        var valid = false
        val trail = ArrayDeque<TrailPoint>()
    }

    class Popup(val x: Float, val y: Float, val text: String, val color: Int, val size: Float) {
        var age = 0f
    }

    lateinit var audio: Audio
    protected var rng = Random(0)
        private set

    var phase = Phase.IDLE
        private set
    protected var setup = Setup(75, listOf("P1"), Level.NORMAL)
        private set
    val roundSeconds: Int get() = setup.roundSeconds
    val playerCount: Int get() = setup.names.size
    protected val level: Level get() = setup.level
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
    /** Play is stopped (paused, or nobody in view) and [onPausedChanged] was told so. */
    private var frozen = false
    private var resumeIn = 0f
    /** Someone the round needs is out of view. */
    private var waiting = false

    /**
     * How long ago, roughly, the player saw the picture their current hand position reacts to: the
     * camera delay that prediction does not cover, plus the TV's. For judging timing fairly.
     */
    protected var inputLag = SCREEN_LAG_S
        private set

    // Screen transform for the current draw call.
    protected var ox = 0f
    protected var oy = 0f
    protected var s = 1f
    protected fun sx(x: Float) = ox + x * s
    protected fun sy(y: Float) = oy + y * s

    private var timerSecs = -1
    private var timerText = ""

    // ---- Lifecycle ----

    fun start(setup: Setup) {
        require(setup.names.size in 1..MAX_SLOTS) { "unsupported player count ${setup.names.size}" }
        this.setup = setup
        rng = Random(setup.seed)
        elapsed = 0f
        countdown = COUNTDOWN_S
        lastCount = 0
        flash = 0f
        paused = false
        frozen = false
        waiting = false
        round++
        players = setup.names.mapIndexed { i, name -> PlayerScore(i, name) }
        popups.clear()
        hands.forEach { it.trail.clear(); it.valid = false }
        // Whoever stood there last time may have moved, or be someone else.
        bodies.forEach { it.seen = false }
        hudKey = Int.MIN_VALUE
        phase = Phase.COUNTDOWN
        onRoundStart()
    }

    /** Leaves the round without results (quit to menu). */
    fun abandon() {
        if (phase == Phase.IDLE) return
        phase = Phase.IDLE
        paused = false
        frozen = false
        onRoundEnd()
    }

    fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        if (phase == Phase.PLAYING && value) freeze()
    }

    /** Stops play; it continues after a short countdown once [paused] is off and someone is in view. */
    private fun freeze() {
        resumeIn = RESUME_S
        lastCount = 0
        if (frozen) return
        frozen = true
        onPausedChanged(true)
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
                waiting = (0 until playerCount).any { !inView(it) }
                if (waiting) {
                    countdown = COUNTDOWN_S
                    lastCount = 0
                } else {
                    countdown -= dt
                    tickCount(countdown)
                    if (countdown <= 0f) {
                        phase = Phase.PLAYING
                        audio.play(Audio.Sfx.GO)
                        onPlay()
                    }
                }
            }
            Phase.PLAYING -> {
                waiting = (0 until playerCount).none { inView(it) }
                if (waiting) freeze()
                if (frozen) {
                    if (!waiting) {
                        resumeIn -= dt
                        tickCount(resumeIn)
                        if (resumeIn <= 0f) {
                            frozen = false
                            onPausedChanged(false)
                        }
                    }
                } else {
                    val before = ceilInt(timeLeft)
                    elapsed += dt
                    if (ticksAtEnd && ceilInt(timeLeft).let { it < before && it in 1..LAST_TICKS }) audio.play(Audio.Sfx.TICK)
                    onTick(dt)
                    if (isFinished()) {
                        phase = Phase.OVER
                        onRoundEnd()
                        audio.play(Audio.Sfx.FANFARE)
                    }
                }
            }
            else -> Unit
        }
        popups.removeAll { p ->
            p.age += dt
            p.age > POPUP_LIFE
        }
        flash = max(0f, flash - dt * 2.5f)
        for (h in hands) {
            while (h.trail.isNotEmpty() && now - h.trail.first().nanos > TRAIL_NANOS) h.trail.removeFirst()
        }
    }

    private fun tickCount(left: Float) {
        val n = ceilInt(left)
        if (n != lastCount && n > 0) {
            lastCount = n
            audio.play(Audio.Sfx.TICK)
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
    /** Slowest wrist speed that counts as a swipe, in screen heights per second. */
    protected open val minSwipeSpeed: Float get() = 1.1f
    /** A wrist moved faster than [minSwipeSpeed] between two pose frames while playing. */
    protected open fun onSwipe(slot: Int, side: Int, x0: Float, y0: Float, x1: Float, y1: Float, speed: Float) {}
    /** Every tracked player on every pose frame (any phase); joints are normalized, use [map] for world. */
    protected open fun onPose(slot: Int, joints: List<Joint>) {}
    /** What [slot] should react to now; the simulated players in the tests play by it. */
    internal open fun cues(slot: Int): List<Cue> = emptyList()
    protected abstract fun drawWorld(c: Canvas, art: Art)
    /** Small status under the timer, e.g. "Saves 4". */
    protected open fun hudExtra(): String? = null
    /** Rebuilds [hudExtra]'s text only when [key] changes. */
    protected fun hudText(key: Int, build: () -> String): String {
        if (key != hudKey) {
            hudKey = key
            hudCache = build()
        }
        return hudCache
    }
    private var hudKey = Int.MIN_VALUE
    private var hudCache = ""
    protected open fun handColor(slot: Int, side: Int): Int = Art.playerColor(slot)
    protected open val showTrails: Boolean get() = true
    /** The last seconds tick; not over music. */
    protected open val ticksAtEnd: Boolean get() = true
    /** One line per player for the results screen. */
    open fun resultDetail(p: PlayerScore): String = "${p.hits} hits, best combo ${p.bestCombo}"
    /** Card art for the game picker; [t] is seconds for animation. */
    abstract fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float)

    // ---- Scoring helpers ----

    protected fun score(slot: Int): PlayerScore = players[slot]

    /** Successful hit: combo +1, returns the points awarded (base x multiplier). */
    protected fun hit(slot: Int, base: Int, x: Float, y: Float, label: String? = null): Int {
        val p = score(slot)
        p.combo++
        p.hits++
        p.bestCombo = max(p.bestCombo, p.combo)
        val points = base * multiplier(p.combo)
        p.score += points
        popup(x, y, label?.let { "$it +$points" } ?: "+$points", Art.playerColor(slot))
        if (multiplier(p.combo) > multiplier(p.combo - 1)) {
            popup(x, max(y, POPUP_TOP) + 0.07f, "COMBO x${multiplier(p.combo)}", Art.ACCENT, 5f)
            audio.play(Audio.Sfx.GO)
        }
        return points
    }

    /** A target got away. Players who left the camera's view are not charged for what they cannot see. */
    protected fun miss(slot: Int, x: Float, y: Float, label: String = "MISS") {
        if (!inView(slot)) return
        val p = score(slot)
        p.combo = 0
        p.misses++
        popup(x, y, label, Art.BAD, 3.6f)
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
        // They rise as they fade: start low enough to stay clear of the clock and the line below it.
        popups.add(Popup(x, max(y, POPUP_TOP), text, color, size))
    }

    protected fun flash(color: Int) {
        flash = 1f
        flashColor = color
    }

    /** Seen recently enough to keep playing (rides out short tracking gaps). */
    protected fun inView(slot: Int): Boolean = bodies[slot].let { it.seen && nowNanos - it.lastNanos < BODY_STALE_NANOS }

    /** Where to aim things for [slot]: their body, or a standing spot in their part of the screen until seen. */
    protected fun body(slot: Int): Body {
        val b = bodies[slot]
        if (b.seen) return b
        return fallback[slot].apply {
            cx = aspect * (slot + 0.5f) / playerCount
            shoulderY = 0.42f
            shoulderW = 0.14f
            hipY = 0.75f
        }
    }

    /** Arm's reach of [slot], shortened when two players stand close so their targets do not overlap. */
    protected fun reach(slot: Int): Float {
        val own = body(slot).reach
        if (playerCount < 2) return own
        val gap = abs(body(0).cx - body(1).cx)
        return min(own, gap * 0.5f).coerceAtLeast(MIN_REACH)
    }

    private val fallback = Array(MAX_SLOTS) { Body() }

    /** Where the hand is right now: moved on along its velocity since the last pose. */
    protected fun handX(h: Hand) = h.x + h.vx * handAhead(h)
    protected fun handY(h: Hand) = h.y + h.vy * handAhead(h)
    /** Only bridges the time since the last pose; the hand stays on the player in the camera picture. */
    private fun handAhead(h: Hand) = ((nowNanos - h.nanos) / 1e9f).coerceIn(0f, MAX_EXTRAPOLATE_S)
    protected fun handLive(h: Hand) = h.valid && nowNanos - h.nanos < HAND_STALE_NANOS

    /** True if either hand of [slot] is within [r] of (x, y) now. */
    protected fun handNear(slot: Int, x: Float, y: Float, r: Float): Boolean {
        for (side in 0..1) {
            val h = hands[slot * 2 + side]
            if (!handLive(h)) continue
            val dx = handX(h) - x
            val dy = handY(h) - y
            if (dx * dx + dy * dy < r * r) return true
        }
        return false
    }

    // ---- Input ----

    private fun ingest(frame: PoseFrame) {
        val stamp = frame.timestampNanos
        val playing = phase == Phase.PLAYING && !frozen
        val latency = (stamp - frame.captureNanos) / 1e9f
        inputLag = ((nowNanos - stamp) / 1e9f + max(0f, latency - PlayerSmoother.MAX_LEAD_S) + SCREEN_LAG_S).coerceIn(0f, MAX_INPUT_LAG_S)
        for (p in frame.players) {
            val slot = p.slot
            if (slot !in 0 until playerCount || !p.fresh) continue
            updateBody(bodies[slot], p.joints, stamp)
            onPose(slot, p.joints)
            for (side in 0..1) {
                val j = p.joints[if (side == 0) PoseTopology.LEFT_HAND else PoseTopology.RIGHT_HAND]
                val hand = hands[slot * 2 + side]
                // Fast swings blur the hand for a frame or two; the next sighting continues the same swipe.
                if (j.visibility < MIN_HAND_VISIBILITY) continue
                val x = map.x(j.x)
                val y = map.y(j.y)
                if (hand.valid) {
                    val segDt = (frame.captureNanos - hand.captureNanos) / 1e9f
                    if (segDt > 0.001f && segDt <= MAX_SEG_DT) {
                        val dx = x - hand.x
                        val dy = y - hand.y
                        val len = sqrt(dx * dx + dy * dy)
                        val speed = len / segDt
                        if (playing) onHandPath(slot, side, hand.x, hand.y, x, y)
                        if (speed >= minSwipeSpeed) {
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
                hand.captureNanos = frame.captureNanos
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
        val cx = ox + aspect * s / 2f
        if (phase == Phase.COUNTDOWN) {
            art.panel(c, ox + aspect * s * 0.12f, oy + s * 0.215f, ox + aspect * s * 0.88f, oy + s * 0.39f)
            art.title(c, title, cx, oy + s * 0.29f, art.u(7f), theme)
            art.center(c, howTo, cx, oy + s * 0.36f, art.fit(howTo, aspect * s * 0.72f, art.u(3.4f), bold = false), Color.WHITE, bold = false)
            if (waiting) drawWaiting(c, art) else drawCount(c, art, countdown)
        } else if (phase == Phase.PLAYING && frozen && !paused) {
            if (waiting) drawWaiting(c, art) else drawCount(c, art, resumeIn)
        }
    }

    private fun drawCount(c: Canvas, art: Art, left: Float) {
        val pulse = 1f + (left.coerceAtLeast(0f) % 1f) * 0.4f
        art.title(c, ceilInt(left).coerceAtLeast(1).toString(), ox + aspect * s / 2f, oy + s * 0.62f, art.u(22f * pulse), Color.WHITE)
    }

    /** A standing outline where each missing player should be. */
    private fun drawWaiting(c: Canvas, art: Art) {
        val bob = 0.5f + 0.5f * kotlin.math.sin(nowNanos / 3e8).toFloat()
        for (slot in 0 until playerCount) {
            if (inView(slot)) continue
            val x = ox + aspect * s * (slot + 0.5f) / playerCount
            art.standIn(c, x, oy + s * 0.66f, art.u(34f), Art.withAlpha(Art.playerColor(slot), (110 + 110 * bob).toInt()))
            art.center(c, "${players[slot].name}: step into view", x, oy + s * 0.9f, art.u(3.6f), Color.WHITE)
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
        for (i in 0 until playerCount * 2) {
            val h = hands[i]
            if (!handLive(h)) continue
            val x = sx(handX(h))
            val y = sy(handY(h))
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
        val secs = ceilInt(timeLeft)
        if (secs != timerSecs) {
            timerSecs = secs
            timerText = secs.toString()
        }
        val low = secs <= 10
        val r = art.u(6f)
        val cy = oy + art.u(8f)
        art.fill.color = Art.PANEL
        c.drawCircle(cx, cy, r + art.u(1f), art.fill)
        art.progressRing(c, cx, cy, r, timeLeft / roundSeconds, if (low) Art.BAD else theme, art.u(1f))
        art.center(c, timerText, cx, cy + art.u(2f), art.u(5.6f), if (low) Art.BAD else Color.WHITE)
        hudExtra()?.let { art.center(c, it, cx, oy + art.u(19f), art.u(2.8f), Color.WHITE) }

        for (p in players) {
            if (p.score != p.scoreShown) {
                p.scoreShown = p.score
                p.scoreText = p.score.toString()
            }
            if (p.combo != p.comboShown) {
                p.comboShown = p.combo
                val m = multiplier(p.combo)
                p.comboText = if (p.combo < 2) "" else "${p.combo} combo" + if (m > 1) "  x$m" else ""
            }
            val color = Art.playerColor(p.slot)
            val w = art.u(34f)
            val l = if (p.slot == 0) ox + art.u(2f) else ox + aspect * s - art.u(2f) - w
            val t = oy + art.u(2f)
            art.panel(c, l, t, l + w, t + art.u(15f))
            art.fill.color = color
            c.drawRoundRect(l, t, l + art.u(1f), t + art.u(15f), art.u(0.5f), art.u(0.5f), art.fill)
            art.left(c, p.name, l + art.u(3f), t + art.u(4.4f), art.u(3f), color)
            art.left(c, p.scoreText, l + art.u(3f), t + art.u(10.4f), art.u(6f), Color.WHITE)
            if (p.comboText.isNotEmpty()) art.left(c, p.comboText, l + art.u(3f), t + art.u(13.8f), art.u(2.6f), Art.ACCENT)
            if (playerCount > 1 && phase == Phase.PLAYING && !inView(p.slot)) {
                art.right(c, "not in view", l + w - art.u(2f), t + art.u(4.4f), art.u(2.4f), Art.BAD)
            }
        }
    }

    companion object {
        const val MAX_SLOTS = MoveNetTracker.MAX_PLAYERS
        const val POPUP_LIFE = 0.9f
        const val POPUP_TOP = 0.31f
        const val TRAIL_NANOS = 250_000_000L
        private const val COUNTDOWN_S = 3f
        private const val RESUME_S = 2f
        private const val LAST_TICKS = 5
        private const val MIN_REACH = 0.14f

        private fun ceilInt(v: Float) = kotlin.math.ceil(v.toDouble()).toInt()

        private const val MAX_DT = 0.05f
        private const val MAX_SEG_DT = 0.25f
        private const val MIN_HAND_VISIBILITY = 0.2f
        private const val SCREEN_LAG_S = 0.05f
        private const val MAX_INPUT_LAG_S = 0.16f
        private const val MIN_VISIBILITY = 0.3f
        private const val BODY_SMOOTH = 0.2f
        private const val BODY_STALE_NANOS = 1_500_000_000L
        private const val HAND_STALE_NANOS = 300_000_000L
        private const val MAX_EXTRAPOLATE_S = 0.04f

        /** x1 for combos 1-8, then +1 every 8 hits, up to x4. */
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
