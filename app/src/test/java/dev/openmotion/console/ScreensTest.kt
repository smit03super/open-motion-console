package dev.openmotion.console

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import dev.openmotion.console.games.FogPainters
import dev.openmotion.console.games.PulseBlades
import dev.openmotion.console.games.RooftopCourier
import dev.openmotion.console.games.Updraft
import java.io.File
import java.time.Duration
import org.robolectric.shadows.ShadowSystemClock

/**
 * Drives the whole UI with controller actions and simulated bodies, drawing every frame with real
 * Skia. Screenshots land in build/screens for a person to look at.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30], qualifiers = "w960dp-h540dp-land-xhdpi")
class ScreensTest {
    private class FakeHost : Shell.Host {
        override val roundSeconds = 60
        override val beatOffsetMs = 0
        override var players = 1
        override var level = MotionGame.Level.NORMAL
        var tracked = 1
        override fun trackPlayers(count: Int) { tracked = count }
        override fun settingsRows() = List(15) { Shell.SettingRow("Setting $it", if (it < 11) "On" else null) { settingPresses++ } }
        var settingPresses = 0
        override var updateReady = false
        var installs = 0
        override fun installUpdate() { installs++ }
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val host = FakeHost()
    private val audio = Audio()
    private lateinit var scoreboard: Scoreboard
    private lateinit var shell: Shell
    private val bitmap = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val art = Art().apply { setScreenHeight(H.toFloat()) }
    private val map = CameraMap(0f, 0f, W.toFloat() / H, 1f)
    private var frames = 0
    private var pose: PoseFrame? = null
    /** Players the fake camera reports, as (slot, body center x). */
    private var people = listOf(0 to 0.5f)
    /** Replaces the flailing body: joints for (slot, body center x, seconds). */
    private var actor: ((Int, Float, Double) -> PlayerPose)? = null

    @Before
    fun setUp() {
        scoreboard = Scoreboard(context)
        shell = Shell(scoreboard, Profiles(context), audio, Handler(Looper.getMainLooper()), host, seed = { 7L })
    }

    @After
    fun tearDown() {
        shell.release()
        audio.release()
    }

    /** Hands sweep quickly around the body, crossing most targets sooner or later. */
    private fun flail(slot: Int, cx: Float, t: Double): PlayerPose {
        val j = MutableList(PoseTopology.COUNT) { Joint(cx, 0.6f, 0f) }
        fun set(i: Int, x: Float, y: Float) { j[i] = Joint(x, y, 0.9f) }
        set(0, cx, 0.3f)
        set(11, cx - 0.04f, 0.42f); set(12, cx + 0.04f, 0.42f)
        set(23, cx - 0.03f, 0.65f); set(24, cx + 0.03f, 0.65f)
        set(25, cx - 0.03f, 0.8f); set(26, cx + 0.03f, 0.8f)
        set(27, cx - 0.03f, 0.95f); set(28, cx + 0.03f, 0.95f)
        val r = 0.1 + 0.05 * Math.sin(t * 1.7)
        for (side in 0..1) {
            val sign = if (side == 0) -1 else 1
            val x = cx + sign * (0.03 + r * Math.abs(Math.cos(t * 5 + side)))
            val y = 0.42 - 0.25 * Math.sin(t * 7 + side)
            set(15 + side, x.toFloat(), y.toFloat())
            set(19 + side, x.toFloat(), y.toFloat())
        }
        return PlayerPose(slot, j)
    }

    private fun run(seconds: Double) {
        repeat((seconds * FPS).toInt()) { step(draw = false) }
        step(draw = true)
    }

    private fun step(draw: Boolean) {
        ShadowSystemClock.advanceBy(Duration.ofNanos(1_000_000_000L / FPS))
        val now = SystemClock.elapsedRealtimeNanos()
        if (frames++ % 2 == 0) pose = PoseFrame(people.map { (actor ?: ::flail)(it.first, it.second, now / 1e9) }, 640, 360, 15, 40, now, now - 40_000_000L)
        // Drawing at 1080p in software is slow: run the logic on a clipped canvas between screenshots.
        canvas.save()
        if (draw) canvas.drawColor(Color.rgb(70, 72, 80)) else canvas.clipRect(0, 0, 1, 1)
        shell.frame(canvas, art, W.toFloat(), H.toFloat(), now, pose, map)
        canvas.restore()
    }

    private fun shoot(name: String) {
        step(draw = true)
        val dir = File("build/screens").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun press(vararg a: Shell.Action) = a.forEach { shell.onAction(it); step(draw = false) }

    private fun openGame(index: Int) {
        run(0.1)
        repeat(index / 4) { press(Shell.Action.DOWN) }
        repeat(index % 4) { press(Shell.Action.RIGHT) }
        press(Shell.Action.CONFIRM)
    }

    private fun indexOf(id: String) = shell.games.indexOfFirst { it.id == id }.also { require(it >= 0) { id } }

    /** Someone standing still, with chosen offsets and arms, in the flailing body's proportions. */
    private fun stand(
        slot: Int, cx: Float, lean: Float = 0f, drop: Float = 0f,
        elbows: Float = -1f, leftHand: Pair<Float, Float>? = null, rightHand: Pair<Float, Float>? = null,
    ): PlayerPose {
        val j = MutableList(PoseTopology.COUNT) { Joint(cx, 0.6f, 0f) }
        fun set(i: Int, x: Float, y: Float) { j[i] = Joint(x, y, 0.9f) }
        val x = cx + lean * SHOULDERS
        val y = 0.42f + drop * SHOULDERS * ASPECT
        set(11, x - SHOULDERS / 2f, y); set(12, x + SHOULDERS / 2f, y)
        set(23, cx - 0.03f, 0.65f); set(24, cx + 0.03f, 0.65f)
        for (side in 0..1) {
            val sign = if (side == 0) -1 else 1
            val upper = SHOULDERS * 0.85f
            val ey = y - elbows * upper * ASPECT
            val ex = x + sign * (SHOULDERS / 2f + upper * kotlin.math.sqrt(1f - elbows * elbows))
            set(13 + side, ex, ey)
            val hand = if (side == 0) leftHand else rightHand
            set(19 + side, hand?.first ?: ex, hand?.second ?: (ey - elbows * upper * ASPECT))
        }
        return PlayerPose(slot, j)
    }

    private fun startGame(id: String, level: MotionGame.Level, players: Int = 1): MotionGame {
        host.level = level
        host.players = players
        people = if (players == 1) listOf(0 to 0.5f) else listOf(0 to 0.27f, 1 to 0.73f)
        openGame(indexOf(id))
        press(Shell.Action.CONFIRM)
        return shell.games[indexOf(id)]
    }

    private fun playOut(g: MotionGame) {
        var left = 90 * FPS
        while (g.phase != MotionGame.Phase.OVER && left-- > 0) step(draw = false)
        assertEquals(MotionGame.Phase.OVER, g.phase)
    }

    private fun finish(g: MotionGame) {
        playOut(g)
        g.players.forEach { println("${g.id} bot P${it.slot + 1}: ${it.score}, ${it.hits} hits, ${it.misses} misses") }
    }

    private fun playThrough(id: String, players: Int) {
        val index = indexOf(id)
        host.players = players
        people = if (players == 1) listOf(0 to 0.5f) else listOf(0 to 0.27f, 1 to 0.73f)
        val g = shell.games[index]
        openGame(index)
        shoot("lobby_${players}p")
        press(Shell.Action.CONFIRM)
        assertEquals(players, host.tracked)
        assertEquals(MotionGame.Phase.COUNTDOWN, g.phase)
        shoot("${g.id}_${players}p_count")
        run(3.5)
        assertEquals(MotionGame.Phase.PLAYING, g.phase)
        run(22.0)
        shoot("${g.id}_${players}p")
        run(45.0)
        assertEquals(MotionGame.Phase.OVER, g.phase)
        assertEquals(players, g.players.size)
        g.players.forEach { p -> println("${g.id} ${players}p P${p.slot + 1}: ${p.score}, ${p.hits} hits, ${p.misses} misses") }
        // Arms swinging along one line cannot reach a whole window, but what they wipe has to count.
        val scored = if (g.id == "fog_painters") g.players.all { it.score > 0 } else g.players.all { it.hits > 0 }
        assertTrue("nobody could score in ${g.id}", scored || g.id in NEEDS_AIM)
        shoot("${g.id}_${players}p_results")
    }

    @Test fun pulseBladesSolo() = playThrough("pulse_blades", 1)
    @Test fun pulseBladesDuo() = playThrough("pulse_blades", 2)
    @Test fun lanternSolo() = playThrough("lantern_slash", 1)
    @Test fun lanternDuo() = playThrough("lantern_slash", 2)
    @Test fun keeperSolo() = playThrough("keeper", 1)
    @Test fun keeperDuo() = playThrough("keeper", 2)
    @Test fun popPadsSolo() = playThrough("pop_pads", 1)
    @Test fun popPadsDuo() = playThrough("pop_pads", 2)
    @Test fun shapeShiftSolo() = playThrough("shape_shift", 1)
    @Test fun shapeShiftDuo() = playThrough("shape_shift", 2)
    @Test fun courierSolo() = playThrough("rooftop_courier", 1)
    @Test fun courierDuo() = playThrough("rooftop_courier", 2)
    @Test fun fogSolo() = playThrough("fog_painters", 1)
    @Test fun fogDuo() = playThrough("fog_painters", 2)
    @Test fun updraftSolo() = playThrough("updraft", 1)
    @Test fun updraftDuo() = playThrough("updraft", 2)

    /** Starts moving [early] seconds ahead and takes 0.4 s to get there; player 2 never moves. */
    private fun courierRun(level: MotionGame.Level, size: Float, early: Float): List<MotionGame.PlayerScore> {
        var amount = 0f
        actor = { slot, cx, _ ->
            if (slot == 1) stand(slot, cx) else {
                val next = (shell.games[indexOf("rooftop_courier")] as RooftopCourier).nextDodge()?.takeIf { it.second < early }
                amount = (amount + if (next != null) 0.08f else -0.08f).coerceIn(0f, 1f)
                when (next?.first ?: lastDodge) {
                    RooftopCourier.Dodge.LEFT -> stand(slot, cx, lean = -size * amount)
                    RooftopCourier.Dodge.RIGHT -> stand(slot, cx, lean = size * amount)
                    RooftopCourier.Dodge.DUCK -> stand(slot, cx, drop = size * amount)
                    null -> stand(slot, cx)
                }.also { if (next != null) lastDodge = next.first }
            }
        }
        val g = startGame("rooftop_courier", level, players = 2)
        run(14.0)
        shoot("courier_bot")
        finish(g)
        return g.players
    }
    private var lastDodge: RooftopCourier.Dodge? = null

    @Test
    fun courierRewardsDodgingAndNothingElse() {
        val (mover, still) = courierRun(MotionGame.Level.NORMAL, size = 0.8f, early = 0.8f)
        assertTrue(mover.hits > 15 && mover.misses == 0)
        assertEquals("standing still never clears anything", 0, still.hits)
        assertTrue(still.misses > 15)
    }

    @Test
    fun courierIgnoresSmallSwaysAndSurvivesPausing() {
        val (sway, _) = courierRun(MotionGame.Level.NORMAL, size = 0.25f, early = 0.8f)
        assertEquals(0, sway.hits)
        press(Shell.Action.CONFIRM)
        actor = { slot, cx, _ -> stand(slot, cx) }
        run(6.0)
        press(Shell.Action.MENU)
        // They come back to a different spot; standing there is the new normal, not a lean.
        people = listOf(0 to 0.2f, 1 to 0.8f)
        press(Shell.Action.CONFIRM)
        run(10.0)
        assertTrue(shell.games[indexOf("rooftop_courier")].players.all { it.hits == 0 })
    }

    @Test
    fun wipingClearsTheWindowAndStandingStillDoesNot() {
        actor = { slot, cx, t ->
            if (slot == 1) stand(slot, cx) else {
                // Sweeps across while working down and back up.
                val x = cx + (0.13 * Math.sin(t * 5)).toFloat()
                val y = (0.42 - 0.05 + 0.2 * Math.sin(t * 0.9)).toFloat()
                stand(slot, cx, elbows = 0f, leftHand = x to y, rightHand = x to y + 0.05f)
            }
        }
        val g = startGame("fog_painters", MotionGame.Level.NORMAL, players = 2)
        run(3.2)
        run(3.0)
        shoot("fog_bot")
        finish(g)
        assertTrue("pictures ${g.players[0].hits}", g.players[0].hits >= 4)
        assertEquals(0, g.players[1].hits)
        assertTrue((g as FogPainters).clearedShare(1) < 0.6f)
    }

    @Test
    fun flappingClimbsAndArmsOutGlides() {
        var style = "still"
        actor = { slot, cx, t ->
            when (style) {
                "flap" -> stand(slot, cx, elbows = (0.8 * Math.sin(t * 7)).toFloat())
                "glide" -> stand(slot, cx, elbows = 0f)
                // Lowers and lifts the arms slowly: not a flap.
                "slow" -> stand(slot, cx, elbows = (0.8 * Math.sin(t * 1.0)).toFloat())
                else -> stand(slot, cx)
            }
        }
        val g = startGame("updraft", MotionGame.Level.EASY) as Updraft
        run(3.2)
        run(2.0)
        println("updraft fall: ${g.elapsed} s, ${g.altitude(0)}")
        run(1.0)
        assertEquals("falls to the ground without flapping", 0f, g.altitude(0), 0.01f)
        style = "slow"
        run(3.0)
        assertTrue(g.altitude(0) < 0.1f)
        style = "flap"
        run(3.0)
        val top = g.altitude(0)
        assertTrue("climbed to $top", top > 0.6f)
        shoot("updraft_bot")
        style = "glide"
        run(1.5)
        assertTrue("gliding from $top to ${g.altitude(0)}", g.altitude(0) > top - 0.3f)
        style = "still"
        run(6.0)
        assertEquals(0f, g.altitude(0), 0.01f)
    }

    /** Flaps when the next seed is higher, glides or drops otherwise, and leans toward it; no robot timing. */
    @Test
    fun aFlyerWhoSteersCollectsMostSeeds() {
        for (level in MotionGame.Level.entries) {
            var lean = 0f
            actor = { slot, cx, t ->
                val sky = shell.games[indexOf("updraft")] as Updraft
                val (x, y) = sky.nearestSeed(slot) ?: (0f to sky.altitude(slot))
                val dy = y - sky.altitude(slot)
                lean += (x * 0.8f - lean).coerceIn(-0.06f, 0.06f)
                val elbows = when { dy > 0.03f -> 0.8 * Math.sin(t * 6); dy > -0.15f -> 0.0; else -> -1.0 }
                stand(slot, cx, lean = lean, elbows = elbows.toFloat())
            }
            // After a round, the menu comes back with the same game selected.
            val g = if (level == MotionGame.Level.EASY) startGame("updraft", level) else {
                host.level = level
                press(Shell.Action.BACK, Shell.Action.CONFIRM, Shell.Action.CONFIRM)
                shell.games[indexOf("updraft")]
            }
            finish(g)
            assertTrue("$level: ${g.players[0].hits}", g.players[0].hits >= 15)
        }
    }

    /** Points a raised right hand at a screen position, by hand the way a player would. */
    private fun pointAt(px: Float, py: Float) {
        // The body's size as the pointer sees it: here the torso is the larger measure.
        val size = 0.23f * 0.65f
        val x = (px / W - 0.5f) * 2f * HandPointer.SIDE * size
        val y = py / H * (HandPointer.UP + HandPointer.DOWN) * size - HandPointer.UP * size
        actor = { slot, cx, _ -> stand(slot, cx, rightHand = cx + x / ASPECT to 0.42f + y) }
    }

    /** Aims at every button on this screen in turn, without holding long enough to press. */
    private fun assertEveryButtonReachable(name: String) {
        run(1.2)
        val all = shell.buttonCenters()
        assertTrue(name, all.isNotEmpty())
        for ((id, at) in all) {
            pointAt(at.first, at.second)
            run(0.7)
            assertEquals("$name button $id", id, shell.hovered)
        }
        actor = { slot, cx, _ -> stand(slot, cx) }
        run(0.6)
        assertEquals("$name: hanging hands point at nothing", null, shell.hovered)
    }

    private fun holdOn(button: Int) {
        val at = shell.buttonCenters().getValue(button)
        pointAt(at.first, at.second)
        repeat((2.6 * FPS).toInt()) {
            step(draw = false)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        actor = { slot, cx, _ -> stand(slot, cx) }
        run(0.5)
    }

    @Test
    fun everyButtonCanBePressedByHand() {
        actor = { slot, cx, _ -> stand(slot, cx) }
        assertEveryButtonReachable("home")
        press(Shell.Action.ALT)
        assertEveryButtonReachable("scores")
        press(Shell.Action.BACK, Shell.Action.MENU)
        assertEveryButtonReachable("settings")
        press(Shell.Action.BACK)
        run(1.0)
        holdOn(2)
        assertEveryButtonReachable("lobby")
        shoot("hand_lobby")
        holdOn(103)
        val g = shell.games[2]
        assertEquals(MotionGame.Phase.COUNTDOWN, g.phase)
        run(4.0)
        press(Shell.Action.MENU)
        assertEveryButtonReachable("pause")
        run(1.0)
        holdOn(300)
        assertFalse(g.paused)
        playOut(g)
        assertEveryButtonReachable("results")
        run(1.0)
        holdOn(304)
        assertEquals(MotionGame.Phase.IDLE, g.phase)
    }

    @Test
    fun aWaitingUpdateGetsAHomeButton() {
        actor = { slot, cx, _ -> stand(slot, cx) }
        run(0.5)
        assertFalse(104 in shell.buttonCenters())
        host.updateReady = true
        assertEveryButtonReachable("home with update")
        shoot("home_update")
        holdOn(104)
        assertEquals(1, host.installs)
    }

    @Test
    fun holdingOnPressesOnlyOnce() {
        actor = { slot, cx, _ -> stand(slot, cx) }
        press(Shell.Action.MENU)
        run(1.0)
        host.settingPresses = 0
        val at = shell.buttonCenters().getValue(3)
        pointAt(at.first, at.second)
        repeat(8 * FPS) {
            step(draw = false)
            org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle()
        }
        assertEquals(1, host.settingPresses)
    }

    /**
     * A person, not a robot: swings late or early, misses the middle, is seen 80 ms late at 30 fps, and
     * their hand blurs out of sight in a quarter of the frames.
     */
    private fun humanCutShare(level: MotionGame.Level): Float {
        host.level = level
        people = emptyList()
        val g = shell.games[0] as PulseBlades
        g.silent = true
        openGame(0)
        press(Shell.Action.CONFIRM)
        val rnd = java.util.Random(7)
        class Swing(val at: Double, val x: Float, val y: Float, val up: Boolean)
        val swings = arrayOfNulls<Swing>(2)
        val seen = ArrayDeque<PoseFrame>()
        val smoother = PlayerSmoother(1)
        var tick = 0
        while (g.phase != MotionGame.Phase.OVER) {
            ShadowSystemClock.advanceBy(Duration.ofNanos(1_000_000_000L / FPS))
            val now = SystemClock.elapsedRealtimeNanos()
            val t = now / 1e9
            if (tick++ % 2 == 0) {
                val j = flail(0, 0.5f, 0.0).joints.toMutableList()
                for (side in 0..1) {
                    val old = swings[side]
                    val next = g.nextBlock(0, side)
                    if ((old == null || t > old.at + 0.2) && next != null && next.first in 0f..0.5f) {
                        // Reacts to a picture the TV shows 50 ms late.
                        swings[side] = Swing(
                            t + next.first + 0.05 + rnd.nextGaussian() * 0.09,
                            next.second + rnd.nextGaussian().toFloat() * 0.035f, next.third + rnd.nextGaussian().toFloat() * 0.035f, rnd.nextBoolean(),
                        )
                    }
                    val s = swings[side]
                    val k = if (s == null) 0.0 else ((t - s.at) / 0.09).coerceIn(-1.0, 1.0)
                    val x = s?.x ?: (W.toFloat() / H * (0.45f + 0.1f * side))
                    val y = (s?.y ?: 0.6f) + (if (s?.up == true) -0.17 else 0.17) * k
                    val visible = Math.abs(k) == 1.0 || rnd.nextFloat() > 0.25f
                    j[19 + side] = Joint(x / (W.toFloat() / H), y.toFloat(), if (visible) 0.8f else 0.05f)
                }
                val ready = now + 80_000_000L
                seen.addLast(PoseFrame(listOf(smoother.update(0, j, now, ready)), 640, 360, 15, 80, ready, now))
            }
            while (seen.isNotEmpty() && seen.first().timestampNanos <= now) pose = seen.removeFirst()
            canvas.save()
            canvas.clipRect(0, 0, 1, 1)
            shell.frame(canvas, art, W.toFloat(), H.toFloat(), now, pose, map)
            canvas.restore()
        }
        val p = g.players[0]
        println("human ${level.label}: ${p.hits} cuts, ${p.misses} misses")
        return p.hits.toFloat() / (p.hits + p.misses)
    }

    @Test
    fun anOrdinaryPersonCutsMostBlocks() {
        assertTrue(humanCutShare(MotionGame.Level.EASY) > 0.9f)
        shell.onAction(Shell.Action.BACK)
        assertTrue(humanCutShare(MotionGame.Level.NORMAL) > 0.85f)
        shell.onAction(Shell.Action.BACK)
        humanCutShare(MotionGame.Level.HARD)
    }

    @Test
    fun aStrangerInViewNeverJoinsAOnePlayerGame() {
        openGame(indexOf("pop_pads"))
        press(Shell.Action.CONFIRM)
        run(5.0)
        people = listOf(0 to 0.4f, 1 to 0.8f)
        run(5.0)
        assertEquals(1, shell.games[indexOf("pop_pads")].players.size)
    }

    @Test
    fun roundWaitsForEveryoneAndFreezesWhenNobodyIsInView() {
        host.players = 2
        people = listOf(0 to 0.3f)
        openGame(indexOf("keeper"))
        press(Shell.Action.CONFIRM)
        val g = shell.games[indexOf("keeper")]
        run(6.0)
        assertEquals(MotionGame.Phase.COUNTDOWN, g.phase)
        shoot("waiting")
        people = listOf(0 to 0.3f, 1 to 0.7f)
        run(4.0)
        assertEquals(MotionGame.Phase.PLAYING, g.phase)
        people = emptyList()
        run(2.0)
        val stopped = g.elapsed
        run(3.0)
        assertEquals(stopped, g.elapsed, 0f)
        people = listOf(1 to 0.7f)
        run(3.0)
        assertTrue(g.elapsed > stopped)
    }

    @Test
    fun menusWorkWithOnlyADpad() {
        run(0.3)
        shoot("home")
        press(Shell.Action.UP, Shell.Action.CONFIRM)
        run(0.5)
        shoot("scores_or_settings")
        press(Shell.Action.BACK)
        press(Shell.Action.MENU)
        run(0.5)
        shoot("settings")
        press(Shell.Action.BACK, Shell.Action.DOWN)
        press(Shell.Action.CONFIRM)
        // Up from START: difficulty, then the player row, then 1/2 players.
        press(Shell.Action.UP, Shell.Action.RIGHT, Shell.Action.CONFIRM)
        assertEquals(MotionGame.Level.HARD, host.level)
        press(Shell.Action.UP, Shell.Action.UP, Shell.Action.RIGHT, Shell.Action.CONFIRM)
        assertEquals(2, host.players)
        run(0.5)
        press(Shell.Action.DOWN)
        shoot("lobby_focus")
        press(Shell.Action.LEFT, Shell.Action.RIGHT)
    }

    @Test
    fun renamedPlayerShowsOnTheScoreboard() {
        val profiles = Profiles(context)
        profiles.rename(0, "Zoe")
        assertEquals("Zoe", Profiles(context).name(0))
        profiles.cycle(0, 1)
        assertFalse(profiles.name(0) == profiles.name(1))
        scoreboard.submit("keeper", listOf(Scoreboard.Entry(500, 1L, 0, "x", "Zoe")))
        assertEquals("Zoe", Scoreboard(context).top("keeper").first { it.score == 500 }.name)
    }

    @Test
    fun pauseAndResume() {
        openGame(0)
        press(Shell.Action.CONFIRM)
        run(5.0)
        val g = shell.games[0]
        press(Shell.Action.MENU)
        shoot("pause")
        val at = g.elapsed
        run(2.0)
        assertEquals(at, g.elapsed, 0f)
        press(Shell.Action.CONFIRM)
        run(3.0)
        assertTrue(g.elapsed > at)
        press(Shell.Action.MENU, Shell.Action.DOWN, Shell.Action.DOWN, Shell.Action.DOWN, Shell.Action.DOWN, Shell.Action.CONFIRM)
        assertEquals(1, host.tracked)
        assertEquals(MotionGame.Phase.IDLE, g.phase)
    }

    private companion object {
        const val W = 1920
        const val H = 1080
        const val FPS = 60
        const val ASPECT = W.toFloat() / H
        /** Shoulder width of the simulated body, as a share of the picture's width. */
        const val SHOULDERS = 0.08f
        /** Flailing arms alone cannot score here; these have players of their own below. */
        val NEEDS_AIM = setOf("shape_shift", "rooftop_courier", "updraft")
    }
}
