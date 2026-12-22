package dev.openmotion.console.games

import android.graphics.Canvas
import android.graphics.Color
import dev.openmotion.console.Art
import dev.openmotion.console.Audio
import dev.openmotion.console.Joint
import dev.openmotion.console.MotionGame
import dev.openmotion.console.PoseTopology
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Fly a paper bird: a downstroke of both arms lifts it, arms held out let it glide, leaning steers.
 * Collect chains of drifting seeds and stay out of storm clouds. Each player has their own sky.
 *
 * The bird follows big, slow movements only, so camera delay hardly shows.
 */
class Updraft : MotionGame(
    id = "updraft",
    title = "Updraft",
    tagline = "Flap to rise, lean to steer",
    howTo = "Flap both arms to climb. Hold them out to glide. Lean to steer to the seeds.",
    theme = Color.rgb(163, 230, 53),
) {
    private class Bird {
        val stance = Stance()
        /** Arm height at the last sighting (-1 down, 0 level, 1 up), what it was measured from, and when. */
        var arms = 0f
        var source = 0
        var armsNanos = 0L
        /** Across the sky -1..1, and up 0..1. */
        var x = 0f
        var y = START_Y
        var vy = 0f
        var flash = 0f
        /** Safe for a moment after a zap. */
        var shield = 0f
        var spawnIn = 0f
        var cloudIn = 0f
        var chains = 0
        /** A chain is still in the sky. */
        var busy = false

        fun reset() {
            stance.reset()
            source = 0
            armsNanos = 0L
            x = 0f
            y = START_Y
            vy = 0f
            flash = 0f
            shield = 0f
            spawnIn = 0.2f
            cloudIn = 8f
            chains = 0
            busy = false
        }
    }

    private class Chain(val slot: Int, val size: Int, val life: Float) {
        var age = 0f
        var taken = 0
    }

    private class Seed(val chain: Chain, val x: Float, val y: Float, val delay: Float) {
        var taken = false
    }

    private class Cloud(val slot: Int, val y: Float, val dir: Int, val speed: Float) {
        var x = -dir * CLOUD_START
    }

    private val birds = Array(MAX_SLOTS) { Bird() }
    private val chains = ArrayList<Chain>()
    private val seeds = ArrayList<Seed>()
    private val clouds = ArrayList<Cloud>()
    private var settling = true

    override val showTrails get() = false

    override fun onRoundStart() {
        birds.forEach { it.reset() }
        chains.clear()
        seeds.clear()
        clouds.clear()
        settling = true
    }

    override fun onPlay() { settling = false }

    override fun onPausedChanged(paused: Boolean) { settling = paused }

    override fun onPose(slot: Int, joints: List<Joint>) {
        val bird = birds[slot]
        bird.stance.update(joints, map, nowNanos, if (settling) Stance.Mode.SETTLE else Stance.Mode.HOLD)
        readArms(bird, slot, joints)
    }

    /** Average height of the arms. Elbows are tracked better than hands, so hands only fill in. */
    private fun readArms(bird: Bird, slot: Int, joints: List<Joint>) {
        var sum = 0f
        var count = 0
        var source = 0
        for (side in 0..1) {
            val shoulder = joints[PoseTopology.LEFT_SHOULDER + side]
            if (shoulder.visibility < SEEN) continue
            val elbow = joints[ELBOW + side]
            val hand = joints[PoseTopology.LEFT_HAND + side]
            val byElbow = elbow.visibility >= SEEN
            if (!byElbow && hand.visibility < SEEN) continue
            val rise = map.y(shoulder.y) - map.y(if (byElbow) elbow.y else hand.y)
            sum += (rise / if (byElbow) bird.stance.homeW * UPPER_ARM_W else body(slot).reach).coerceIn(-1.2f, 1.2f)
            count++
            source = source or ((if (byElbow) 1 else 2) shl (side * 2))
        }
        if (count == 0) return
        val height = sum / count
        val dt = (nowNanos - bird.armsNanos) / 1e9f
        val down = bird.arms - height
        // A change of joints is not a flap, and neither is slowly lowering the arms.
        if (!settling && source == bird.source && dt in 0.001f..MAX_STROKE_DT && down / dt > MIN_STROKE_SPEED) {
            bird.vy = min(max(bird.vy, 0f) + min(down, MAX_STROKE) * lift, MAX_RISE)
        }
        bird.arms = height
        bird.source = source
        bird.armsNanos = nowNanos
    }

    /** Speed gained per unit of arm travel: gentle flapping is enough on Easy. A full flap moves the arms about 1.4. */
    private val lift get() = when (level) { Level.EASY -> 0.8f; Level.NORMAL -> 0.62f; Level.HARD -> 0.5f }

    /** How far from the bird a seed is still picked up. */
    private val pickUp get() = SEED_R + BIRD_R + when (level) { Level.EASY -> 0.03f; Level.NORMAL -> 0.015f; Level.HARD -> 0f }

    private val seedPoints get() = when (level) { Level.EASY -> 20; Level.NORMAL -> 35; Level.HARD -> 50 }

    override fun onTick(dt: Float) {
        for (slot in 0 until playerCount) {
            // The sky of a player who stepped out of view stands still until they are back.
            if (!inView(slot)) continue
            val bird = birds[slot]
            fly(bird, dt)
            bird.spawnIn -= dt
            if (bird.spawnIn <= 0f && !bird.busy && timeLeft > 4f) spawnChain(slot, bird)
            if (level != Level.EASY) {
                bird.cloudIn -= dt
                if (bird.cloudIn <= 0f && timeLeft > 5f) spawnCloud(slot, bird)
            }
            collect(slot, bird)
            dodge(slot, bird)
        }
        chains.removeAll { ch ->
            if (inView(ch.slot)) ch.age += dt
            val gone = ch.age > ch.life
            if (gone) blownAway(ch)
            if (gone || ch.taken == ch.size) {
                // Finishing early brings the next chain early.
                birds[ch.slot].busy = false
                birds[ch.slot].spawnIn = NEXT_CHAIN_S
            }
            gone || ch.taken == ch.size
        }
        seeds.removeAll { it.taken || it.chain !in chains }
        clouds.removeAll { cl ->
            if (inView(cl.slot)) cl.x += cl.dir * cl.speed * dt
            cl.x * cl.dir > CLOUD_START
        }
    }

    /** Seeds left behind end the combo. */
    private fun blownAway(chain: Chain) {
        val p = score(chain.slot)
        if (p.combo >= 2) {
            popup(worldX(chain.slot, birds[chain.slot].x), worldY(birds[chain.slot].y) - 0.08f, "COMBO LOST", Art.BAD, 3f)
            audio.play(Audio.Sfx.MISS)
        }
        p.combo = 0
    }

    private fun fly(bird: Bird, dt: Float) {
        // Seen a moment ago with arms out sideways: glide.
        val gliding = nowNanos - bird.armsNanos < GLIDE_NANOS && abs(bird.arms) < GLIDE_ARMS
        bird.vy = max(bird.vy - GRAVITY * dt, if (gliding) -GLIDE_FALL else -FALL)
        bird.y += bird.vy * dt
        if (bird.y <= 0f || bird.y >= 1f) {
            bird.y = bird.y.coerceIn(0f, 1f)
            bird.vy = 0f
        }
        val target = (bird.stance.lean / FULL_LEAN).coerceIn(-1f, 1f)
        bird.x += (target - bird.x) * (dt * STEER).coerceAtMost(1f)
        bird.flash = max(0f, bird.flash - dt * 3f)
        bird.shield = max(0f, bird.shield - dt)
    }

    /** A curve of seeds that can be flown in one sweep, starting not far from the bird. */
    private fun spawnChain(slot: Int, bird: Bird) {
        val progress = (elapsed / roundSeconds).coerceIn(0f, 1f)
        val size = when (level) { Level.EASY -> 3; Level.NORMAL -> 4; Level.HARD -> 5 }
        val life = when (level) { Level.EASY -> 9f; Level.NORMAL -> 7.5f - progress; Level.HARD -> 6.5f - progress }
        val chain = Chain(slot, size, life)
        chains.add(chain)
        val spread = when (level) { Level.EASY -> 0.5f; Level.NORMAL -> 0.75f; Level.HARD -> 0.9f }
        val x0 = (rng.nextFloat() * 2f - 1f) * spread
        val x1 = (x0 + (rng.nextFloat() - 0.5f) * spread).coerceIn(-spread, spread)
        val y0 = (bird.y + (rng.nextFloat() - 0.4f) * 0.5f).coerceIn(LOWEST_SEED, 0.7f)
        // Alternate climbs and glides, so arms get a rest.
        val y1 = if (bird.chains++ % 2 == 0) min(y0 + 0.35f, HIGHEST_SEED) else max(y0 - 0.35f, LOWEST_SEED)
        for (i in 0 until size) {
            val k = i / (size - 1f)
            seeds.add(Seed(chain, x0 + (x1 - x0) * k, y0 + (y1 - y0) * k, i * 0.08f))
        }
        bird.busy = true
    }

    private fun spawnCloud(slot: Int, bird: Bird) {
        val dir = if (rng.nextBoolean()) 1 else -1
        val y = (bird.y + (rng.nextFloat() - 0.5f) * 0.4f).coerceIn(0.25f, 0.85f)
        clouds.add(Cloud(slot, y, dir, if (level == Level.HARD) 0.5f else 0.38f))
        bird.cloudIn = if (level == Level.HARD) 6f else 9f
    }

    private fun collect(slot: Int, bird: Bird) {
        val bx = worldX(slot, bird.x)
        val by = worldY(bird.y)
        for (s in seeds) {
            val chain = s.chain
            if (s.taken || chain.slot != slot || chain.age < s.delay) continue
            val x = worldX(slot, s.x)
            val y = worldY(s.y)
            if (!within(bx, by, x, y, pickUp)) continue
            s.taken = true
            chain.taken++
            if (chain.taken == chain.size) {
                hit(slot, seedPoints * 4, x, y, "CHAIN")
                audio.play(Audio.Sfx.HIT)
            } else {
                hit(slot, seedPoints, x, y)
                audio.play(Audio.Sfx.POP)
            }
        }
    }

    private fun dodge(slot: Int, bird: Bird) {
        if (bird.shield > 0f) return
        val bx = worldX(slot, bird.x)
        val by = worldY(bird.y)
        if (clouds.none { it.slot == slot && within(bx, by, worldX(slot, it.x), worldY(it.y), CLOUD_R + BIRD_R * 0.5f) }) return
        miss(slot, bx, by, "ZAP")
        bird.flash = 1f
        bird.shield = 1.5f
        bird.vy = -FALL
    }

    private fun within(x0: Float, y0: Float, x1: Float, y1: Float, r: Float) =
        (x0 - x1) * (x0 - x1) + (y0 - y1) * (y0 - y1) < r * r

    override fun resultDetail(p: PlayerScore) = "${p.hits} seeds, ${p.misses} zaps, best run ${p.bestCombo}"

    /** Where the seed nearest to [slot]'s bird is: across -1..1 and height 0..1; null while there is none. */
    fun nearestSeed(slot: Int): Pair<Float, Float>? {
        val b = birds[slot]
        return seeds.filter { it.chain.slot == slot && !it.taken }
            .minByOrNull { (it.x - b.x) * (it.x - b.x) + (it.y - b.y) * (it.y - b.y) }
            ?.let { it.x to it.y }
    }

    /** Seeds and clouds in the bird's own units: across -1..1 and height 0..1. */
    override fun cues(slot: Int): List<Cue> =
        seeds.filter { it.chain.slot == slot && !it.taken }.map { Cue(it, it.x, it.y, it.chain.life - it.chain.age) } +
            clouds.filter { it.slot == slot }.map { Cue(it, it.x, it.y, 0f, vx = it.dir * it.speed, avoid = true) }

    /** Across the sky, -1..1. */
    internal fun across(slot: Int): Float = birds[slot].x

    /** Height of [slot]'s bird, 0 (ground) to 1. */
    fun altitude(slot: Int): Float = birds[slot].y

    // ---- Drawing ----

    private val laneWidth get() = aspect / playerCount
    /** The sky stays narrow enough on a wide screen to cross with one lean. */
    private fun worldX(slot: Int, x: Float) = laneWidth * (slot + 0.5f) + x * min(laneWidth * 0.42f, 0.55f)
    private fun worldY(y: Float) = GROUND - y * (GROUND - CEILING)

    override fun drawWorld(c: Canvas, art: Art) {
        art.fill.color = Art.withAlpha(Color.rgb(12, 40, 70), 90)
        c.drawRect(sx(0f), sy(0f), sx(aspect), sy(1f), art.fill)
        for (slot in 0 until playerCount) {
            art.fill.color = Art.withAlpha(Color.rgb(50, 110, 60), 190)
            c.drawRect(sx(laneWidth * slot), sy(GROUND + BIRD_R), sx(laneWidth * (slot + 1)), sy(1f), art.fill)
        }
        if (playerCount > 1) {
            art.stroke.color = Art.withAlpha(Color.WHITE, 90)
            art.stroke.strokeWidth = art.u(0.4f)
            c.drawLine(sx(aspect / 2f), sy(0f), sx(aspect / 2f), sy(1f), art.stroke)
        }
        for (s in seeds) {
            val age = s.chain.age - s.delay
            if (age < 0f) continue
            val left = s.chain.life - s.chain.age
            val r = SEED_R * this.s * (age / 0.2f).coerceAtMost(1f)
            val x = sx(worldX(s.chain.slot, s.x))
            val y = sy(worldY(s.y) + sin(elapsed * 2f + s.x * 5f) * 0.006f)
            // Blinks before it goes.
            val alpha = if (left < 1.5f && (left * 6f).toInt() % 2 == 0) 90 else 240
            art.fill.color = Art.withAlpha(SEED, alpha / 4)
            c.drawCircle(x, y, r * 1.5f, art.fill)
            art.fill.color = Art.withAlpha(SEED, alpha)
            c.drawCircle(x, y, r * 0.8f, art.fill)
        }
        for (cl in clouds) {
            c.save()
            c.clipRect(sx(laneWidth * cl.slot), sy(0f), sx(laneWidth * (cl.slot + 1)), sy(1f))
            drawCloud(c, art, sx(worldX(cl.slot, cl.x)), sy(worldY(cl.y)), CLOUD_R * s)
            c.restore()
        }
        for (slot in 0 until playerCount) {
            val b = birds[slot]
            if (b.shield > 0f && (b.shield * 8f).toInt() % 2 == 0) continue
            val color = Art.mix(Art.playerColor(slot), Art.BAD, b.flash)
            drawBird(c, art, sx(worldX(slot, b.x)), sy(worldY(b.y)), BIRD_R * s, b.arms.coerceIn(-1f, 1f), color)
        }
    }

    private fun drawCloud(c: Canvas, art: Art, x: Float, y: Float, r: Float) {
        art.fill.color = Color.rgb(71, 77, 99)
        c.drawCircle(x - r * 0.6f, y + r * 0.1f, r * 0.55f, art.fill)
        c.drawCircle(x + r * 0.6f, y + r * 0.1f, r * 0.55f, art.fill)
        c.drawCircle(x, y - r * 0.15f, r * 0.75f, art.fill)
        art.stroke.color = Art.ACCENT
        art.stroke.strokeWidth = r * 0.12f
        c.drawLine(x + r * 0.1f, y + r * 0.35f, x - r * 0.12f, y + r * 0.7f, art.stroke)
        c.drawLine(x - r * 0.12f, y + r * 0.7f, x + r * 0.12f, y + r * 0.7f, art.stroke)
        c.drawLine(x + r * 0.12f, y + r * 0.7f, x - r * 0.08f, y + r * 1.05f, art.stroke)
    }

    /** Folded-paper bird whose wings follow the player's arms ([wings] -1 down to 1 up). */
    private fun drawBird(c: Canvas, art: Art, x: Float, y: Float, r: Float, wings: Float, color: Int) {
        for (side in -1..1 step 2) {
            art.path.reset()
            art.path.moveTo(x, y - r * 0.3f)
            art.path.lineTo(x + side * r * 1.9f, y - r * 1.3f * wings)
            art.path.lineTo(x, y + r * 0.45f)
            art.path.close()
            art.fill.color = if (side < 0) color else Art.mix(color, Color.WHITE, 0.35f)
            c.drawPath(art.path, art.fill)
        }
        art.path.reset()
        art.path.moveTo(x, y - r * 0.9f)
        art.path.lineTo(x + r * 0.32f, y + r * 0.2f)
        art.path.lineTo(x, y + r * 0.8f)
        art.path.lineTo(x - r * 0.32f, y + r * 0.2f)
        art.path.close()
        art.fill.color = Color.WHITE
        c.drawPath(art.path, art.fill)
    }

    override fun drawIcon(c: Canvas, art: Art, cx: Float, cy: Float, size: Float, t: Float) {
        art.fill.color = SEED
        for (i in 0..2) c.drawCircle(cx + size * (0.1f + 0.14f * i), cy - size * (0.12f + 0.12f * i), size * 0.045f, art.fill)
        drawBird(c, art, cx - size * 0.12f, cy + size * 0.12f - size * 0.04f * sin(t * 5f), size * 0.18f, 0.35f + 0.6f * sin(t * 5f + 1f), Color.rgb(125, 211, 252))
    }

    private companion object {
        /** Unlike either player's color, which their hands and bird have. */
        val SEED = Color.rgb(249, 130, 200)
        const val ELBOW = 13
        const val SEEN = 0.3f
        /** Upper arm length in shoulder widths. */
        const val UPPER_ARM_W = 0.85f
        const val START_Y = 0.35f
        /** Out of reach of a bird sitting on the ground or pressed against the top. */
        const val LOWEST_SEED = 0.22f
        const val HIGHEST_SEED = 0.82f
        const val NEXT_CHAIN_S = 0.5f
        const val GROUND = 0.9f
        const val CEILING = 0.26f

        // Heights are shares of the sky, per second.
        const val GRAVITY = 0.55f
        const val FALL = 0.26f
        const val GLIDE_FALL = 0.09f
        const val MAX_RISE = 0.7f
        const val MAX_STROKE = 0.6f
        const val MIN_STROKE_SPEED = 1.2f
        const val MAX_STROKE_DT = 0.2f
        const val GLIDE_ARMS = 0.45f
        const val GLIDE_NANOS = 400_000_000L

        /** Lean, in shoulder widths, that reaches the edge of the sky. */
        const val FULL_LEAN = 0.8f
        const val STEER = 6f

        const val BIRD_R = 0.045f
        const val SEED_R = 0.032f
        const val CLOUD_R = 0.075f
        const val CLOUD_START = 1.4f
    }
}
