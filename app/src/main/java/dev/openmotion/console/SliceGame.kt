package dev.openmotion.console

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * "Lantern Slash": lanterns arc up from below; sweep your wrists through them to slice.
 * Thunder orbs cost points. Pure game logic: no Android types, so it is cheap to test.
 *
 * World space: height is 1.0 (y grows downward), width is the camera aspect ratio, so pose
 * coordinates (0..1) map in by scaling x with the aspect. Everything here is guarded by this
 * object's monitor: the render thread calls [update] and draws inside `synchronized(game)`,
 * the UI thread calls [start], [setPaused], etc.
 */
class SliceGame(private val rng: Random = Random.Default) {

    enum class Phase { READY, PLAYING, OVER }
    enum class Kind { LANTERN, THUNDER }

    class Target(
        val kind: Kind,
        val radius: Float,
        val variant: Int,
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        val spin: Float,
    ) {
        var angle = 0f
    }

    /** One side of a sliced lantern. [angle] is the cut direction in radians. */
    class Half(
        val radius: Float,
        val variant: Int,
        val side: Int,
        var x: Float,
        var y: Float,
        var vx: Float,
        var vy: Float,
        var angle: Float,
        val spin: Float,
    ) {
        var age = 0f
    }

    class Popup(val x: Float, val y: Float, val text: String, val slot: Int) {
        var age = 0f
    }

    /** Maps normalized pose coordinates (0..1) into world units: world = off + pose * scale. */
    class CameraMap(var offX: Float, var offY: Float, var scaleX: Float, var scaleY: Float) {
        fun set(offX: Float, offY: Float, scaleX: Float, scaleY: Float) {
            this.offX = offX
            this.offY = offY
            this.scaleX = scaleX
            this.scaleY = scaleY
        }
    }

    class TrailPoint(val x: Float, val y: Float, val nanos: Long)

    class PlayerState(val slot: Int) {
        var score = 0
        var combo = 0
        var bestCombo = 0
        var slices = 0
        internal var lastSliceNanos = 0L
    }

    private class Hand {
        var x = 0f
        var y = 0f
        var nanos = 0L
        var valid = false
        val trail = ArrayDeque<TrailPoint>()
    }

    var phase = Phase.READY
        private set
    var timeLeft = 0f
        private set
    var roundSeconds = DEFAULT_ROUND_SECONDS
        private set
    var flash = 0f
        private set
    /** Time of the latest [update], same clock as the pose frame timestamps. */
    var nowNanos = 0L
        private set
    var aspect = 4f / 3f
        private set
    var paused = false
        private set
    /** Increments every [start]; lets the renderer cache per-round text. */
    var round = 0
        private set

    val targets = ArrayList<Target>()
    val halves = ArrayList<Half>()
    val popups = ArrayList<Popup>()
    /** Indexed by player slot; [playerList] is the same states in slot order, rebuilt only on join. */
    private val playerStates = arrayOfNulls<PlayerState>(MAX_SLOTS)
    private var playerList: List<PlayerState> = emptyList()
    /** Indexed by slot * 2 + side (0 = left wrist, 1 = right wrist). */
    private val hands = Array(MAX_SLOTS * 2) { Hand() }

    private val cameraMap = CameraMap(0f, 0f, 4f / 3f, 1f)
    private var lastUpdateNanos = 0L
    private var lastFrame: PoseFrame? = null
    private var spawnTimer = 0f

    /** Players seen this round, ordered by slot. */
    fun players(): List<PlayerState> = playerList

    @Synchronized
    fun start(roundSeconds: Int) {
        this.roundSeconds = roundSeconds
        timeLeft = roundSeconds.toFloat()
        phase = Phase.PLAYING
        round++
        paused = false
        flash = 0f
        spawnTimer = FIRST_SPAWN_DELAY
        targets.clear()
        halves.clear()
        popups.clear()
        playerStates.fill(null)
        playerList = emptyList()
        lastFrame?.players?.forEach { playerState(it.slot) }
    }

    @Synchronized
    fun setPaused(value: Boolean) {
        paused = value
    }

    @Synchronized
    fun update(nowNanos: Long, frame: PoseFrame?, aspect: Float, map: CameraMap) {
        val dt = if (lastUpdateNanos == 0L) 0f else ((nowNanos - lastUpdateNanos) / 1e9f).coerceIn(0f, MAX_DT)
        lastUpdateNanos = nowNanos
        this.nowNanos = nowNanos
        this.aspect = aspect.coerceIn(0.5f, 3f)
        cameraMap.set(map.offX, map.offY, map.scaleX, map.scaleY)
        if (paused) return

        if (frame != null && frame !== lastFrame) {
            lastFrame = frame
            ingest(frame)
        }

        if (phase == Phase.PLAYING) {
            timeLeft -= dt
            if (timeLeft <= 0f) finish() else spawn(dt)
        }
        stepPhysics(dt)
        for (h in hands) {
            while (h.trail.isNotEmpty() && nowNanos - h.trail.first().nanos > TRAIL_NANOS) h.trail.removeFirst()
        }
    }

    /** Visits every wrist trail that still has something to draw. */
    fun forEachTrail(block: (slot: Int, points: List<TrailPoint>) -> Unit) {
        for (i in hands.indices) if (hands[i].trail.size >= 2) block(i / 2, hands[i].trail)
    }

    private fun playerState(slot: Int): PlayerState =
        playerStates[slot] ?: PlayerState(slot).also {
            playerStates[slot] = it
            playerList = playerStates.filterNotNull()
        }

    private fun finish() {
        timeLeft = 0f
        phase = Phase.OVER
        targets.clear()
    }

    // ---- Input: wrist segments between pose frames ----

    private fun ingest(frame: PoseFrame) {
        val stamp = frame.timestampNanos
        for (p in frame.players) {
            if (p.slot !in 0 until MAX_SLOTS) continue
            if (phase == Phase.PLAYING) playerState(p.slot)
            for (side in 0..1) {
                val joint = p.joints[if (side == 0) PoseTopology.LEFT_WRIST else PoseTopology.RIGHT_WRIST]
                val hand = hands[p.slot * 2 + side]
                if (joint.visibility < MIN_VISIBILITY) {
                    hand.valid = false
                    continue
                }
                val x = cameraMap.offX + joint.x * cameraMap.scaleX
                val y = cameraMap.offY + joint.y * cameraMap.scaleY
                if (hand.valid) {
                    val segDt = (stamp - hand.nanos) / 1e9f
                    if (segDt > MIN_SEG_DT && segDt <= MAX_SEG_DT) {
                        val len = length(x - hand.x, y - hand.y)
                        if (len / segDt >= MIN_SWIPE_SPEED) {
                            if (hand.trail.isEmpty() || stamp - hand.trail.last().nanos > TRAIL_NANOS / 2) {
                                hand.trail.addLast(TrailPoint(hand.x, hand.y, hand.nanos))
                            }
                            hand.trail.addLast(TrailPoint(x, y, stamp))
                            if (phase == Phase.PLAYING) slice(p.slot, hand.x, hand.y, x, y)
                        }
                    }
                }
                hand.x = x
                hand.y = y
                hand.nanos = stamp
                hand.valid = true
            }
        }
    }

    private fun slice(slot: Int, x0: Float, y0: Float, x1: Float, y1: Float) {
        val ps = playerState(slot)
        val dx = x1 - x0
        val dy = y1 - y0
        val len = max(length(dx, dy), 1e-4f)
        var multi = 0
        val it = targets.iterator()
        while (it.hasNext()) {
            val t = it.next()
            if (distToSegment(t.x, t.y, x0, y0, x1, y1) > t.radius + HIT_PAD) continue
            it.remove()
            when (t.kind) {
                Kind.LANTERN -> {
                    if (nowNanos - ps.lastSliceNanos > COMBO_WINDOW_NANOS) ps.combo = 0
                    ps.combo++
                    ps.bestCombo = max(ps.bestCombo, ps.combo)
                    ps.lastSliceNanos = nowNanos
                    ps.slices++
                    val points = BASE_POINTS * multiplier(ps.combo)
                    ps.score += points
                    popups.add(Popup(t.x, t.y, "+$points", slot))
                    val nx = -dy / len
                    val ny = dx / len
                    val cut = kotlin.math.atan2(dy, dx)
                    for (side in 0..1) {
                        val s = if (side == 0) 1f else -1f
                        halves.add(
                            Half(
                                t.radius, t.variant, side, t.x, t.y,
                                t.vx * 0.5f + nx * s * SPLIT_SPEED,
                                t.vy * 0.5f + ny * s * SPLIT_SPEED,
                                cut, t.spin * s,
                            )
                        )
                    }
                    multi++
                }
                Kind.THUNDER -> {
                    ps.score = max(0, ps.score - THUNDER_PENALTY)
                    ps.combo = 0
                    flash = 1f
                    popups.add(Popup(t.x, t.y, "-$THUNDER_PENALTY", slot))
                }
            }
        }
        if (multi >= 2) {
            val bonus = MULTI_BONUS * multi
            ps.score += bonus
            popups.add(Popup(x1, y1 - 0.08f, "${multi}x slice +$bonus", slot))
        }
    }

    // ---- Spawning and physics ----

    private fun spawn(dt: Float) {
        spawnTimer -= dt
        if (spawnTimer > 0f) return
        val progress = (1f - timeLeft / roundSeconds).coerceIn(0f, 1f)
        val crowd = 1f + 0.5f * (max(playerList.size, 1) - 1)
        spawnTimer = lerp(SPAWN_INTERVAL_START, SPAWN_INTERVAL_END, progress) / crowd
        val count = 1 + rng.nextInt(1 + (progress * 2.5f).toInt())
        val thunderChance = THUNDER_BASE + THUNDER_RAMP * progress
        for (i in 0 until count) {
            val thunder = i > 0 && rng.nextFloat() < thunderChance
            launch(if (thunder) Kind.THUNDER else Kind.LANTERN)
        }
    }

    private fun launch(kind: Kind) {
        val radius = if (kind == Kind.LANTERN) LANTERN_RADIUS else THUNDER_RADIUS
        val x0 = rng.nextFloat() * 0.76f * aspect + 0.12f * aspect
        val y0 = 1f + radius
        val apex = 0.18f + rng.nextFloat() * 0.32f
        val vy = -sqrt(2f * GRAVITY * (y0 - apex))
        val flight = -vy / GRAVITY
        val xApex = rng.nextFloat() * 0.7f * aspect + 0.15f * aspect
        val vx = (xApex - x0) / flight
        val spin = (rng.nextFloat() - 0.5f) * 3f
        targets.add(Target(kind, radius, rng.nextInt(LANTERN_VARIANTS), x0, y0, vx, vy, spin))
    }

    private fun stepPhysics(dt: Float) {
        val it = targets.iterator()
        while (it.hasNext()) {
            val t = it.next()
            t.vy += GRAVITY * dt
            t.x += t.vx * dt
            t.y += t.vy * dt
            t.angle += t.spin * dt
            if ((t.vy > 0f && t.y > 1f + t.radius + 0.05f) || t.x < -0.3f || t.x > aspect + 0.3f) it.remove()
        }
        val hi = halves.iterator()
        while (hi.hasNext()) {
            val h = hi.next()
            h.vy += GRAVITY * dt
            h.x += h.vx * dt
            h.y += h.vy * dt
            h.angle += h.spin * dt
            h.age += dt
            if (h.y > 1.3f || h.age > HALF_LIFE) hi.remove()
        }
        val pi = popups.iterator()
        while (pi.hasNext()) {
            val p = pi.next()
            p.age += dt
            if (p.age > POPUP_LIFE) pi.remove()
        }
        flash = max(0f, flash - dt * 2.5f)
    }

    companion object {
        const val DEFAULT_ROUND_SECONDS = 75
        const val POPUP_LIFE = 0.9f
        const val TRAIL_NANOS = 250_000_000L
        const val LANTERN_VARIANTS = 3

        /** Score multiplier: x1 for combos 1-4, then +1 every 4 slices, capped at x5. */
        fun multiplier(combo: Int): Int = 1 + min(max(combo - 1, 0) / 4, 4)

        private const val BASE_POINTS = 10
        private const val MULTI_BONUS = 10
        private const val THUNDER_PENALTY = 25
        private const val GRAVITY = 1.5f
        private const val LANTERN_RADIUS = 0.065f
        private const val THUNDER_RADIUS = 0.058f
        private const val HIT_PAD = 0.02f
        private const val SPLIT_SPEED = 0.45f
        private const val HALF_LIFE = 1.4f
        private const val MAX_DT = 0.05f
        private const val FIRST_SPAWN_DELAY = 0.8f
        private const val SPAWN_INTERVAL_START = 1.15f
        private const val SPAWN_INTERVAL_END = 0.5f
        private const val THUNDER_BASE = 0.07f
        private const val THUNDER_RAMP = 0.10f
        private const val COMBO_WINDOW_NANOS = 1_500_000_000L
        private const val MIN_VISIBILITY = 0.3f
        /** Slower wrist motion than this (world heights per second) is not a swipe. */
        private const val MIN_SWIPE_SPEED = 1.2f
        private const val MIN_SEG_DT = 0.001f
        private const val MAX_SEG_DT = 0.2f

        /** Plain sqrt: Math.hypot's overflow guarding is slow and unnecessary at these magnitudes. */
        private fun length(dx: Float, dy: Float) = sqrt(dx * dx + dy * dy)

        /** Player slots the game tracks; slots above this are ignored. */
        private const val MAX_SLOTS = 8

        private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

        /** Distance from point (px, py) to the segment (x0, y0)-(x1, y1). */
        fun distToSegment(px: Float, py: Float, x0: Float, y0: Float, x1: Float, y1: Float): Float {
            val dx = x1 - x0
            val dy = y1 - y0
            val len2 = dx * dx + dy * dy
            val t = if (len2 < 1e-9f) 0f else (((px - x0) * dx + (py - y0) * dy) / len2).coerceIn(0f, 1f)
            return length(px - (x0 + t * dx), py - (y0 + t * dy))
        }
    }
}
