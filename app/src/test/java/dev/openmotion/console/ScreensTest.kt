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
        override fun settingsRows() = List(12) { Shell.SettingRow("Setting $it", if (it < 9) "On" else null) {} }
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

    @Before
    fun setUp() {
        scoreboard = Scoreboard(context)
        shell = Shell(scoreboard, Profiles(context), audio, Handler(Looper.getMainLooper()), host)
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
        if (frames++ % 2 == 0) pose = PoseFrame(people.map { flail(it.first, it.second, now / 1e9) }, 640, 360, 15, 40, now, now - 40_000_000L)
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
        repeat(index) { press(Shell.Action.RIGHT) }
        press(Shell.Action.CONFIRM)
    }

    private fun playThrough(index: Int, players: Int) {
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
        assertTrue("nobody could score in ${g.id}", g.players.all { it.hits > 0 } || g.id == "shape_shift")
        shoot("${g.id}_${players}p_results")
    }

    @Test fun pulseBladesSolo() = playThrough(0, 1)
    @Test fun pulseBladesDuo() = playThrough(0, 2)
    @Test fun lanternSolo() = playThrough(1, 1)
    @Test fun lanternDuo() = playThrough(1, 2)
    @Test fun keeperSolo() = playThrough(2, 1)
    @Test fun keeperDuo() = playThrough(2, 2)
    @Test fun popPadsSolo() = playThrough(3, 1)
    @Test fun popPadsDuo() = playThrough(3, 2)
    @Test fun shapeShiftSolo() = playThrough(4, 1)
    @Test fun shapeShiftDuo() = playThrough(4, 2)

    @Test
    fun aStrangerInViewNeverJoinsAOnePlayerGame() {
        openGame(3)
        press(Shell.Action.CONFIRM)
        run(5.0)
        people = listOf(0 to 0.4f, 1 to 0.8f)
        run(5.0)
        assertEquals(1, shell.games[3].players.size)
    }

    @Test
    fun roundWaitsForEveryoneAndFreezesWhenNobodyIsInView() {
        host.players = 2
        people = listOf(0 to 0.3f)
        openGame(2)
        press(Shell.Action.CONFIRM)
        val g = shell.games[2]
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
    }
}
