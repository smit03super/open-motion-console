package dev.openmotion.console

import android.graphics.Bitmap
import android.graphics.Canvas
import dev.openmotion.console.MotionGame.Level
import dev.openmotion.console.games.FogPainters
import dev.openmotion.console.games.Keeper
import dev.openmotion.console.games.LanternSlash
import dev.openmotion.console.games.PopPads
import dev.openmotion.console.games.PulseBlades
import dev.openmotion.console.games.RooftopCourier
import dev.openmotion.console.games.ShapeShift
import dev.openmotion.console.games.Updraft
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Simulated people (see [SimPlayer]) play whole rounds of every game: do the rules pay for playing well,
 * can everybody reach everything, and does the round survive people coming and going? Every round is
 * seeded, so a failure repeats.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30])
class GamePlayTest {
    private val audio = Audio()
    private val makers: List<() -> MotionGame> = listOf(
        { PulseBlades() }, { RooftopCourier() }, { Updraft() }, { FogPainters() },
        { LanternSlash() }, { Keeper() }, { PopPads() }, { ShapeShift() },
    )

    private fun <T : MotionGame> T.heard(): T = also { it.audio = this@GamePlayTest.audio }

    @After
    fun tearDown() = audio.release()

    private class Average(rounds: List<MotionGame.PlayerScore>) {
        val score = rounds.sumOf { it.score } / rounds.size
        val hits = rounds.sumOf { it.hits } / rounds.size
        val misses = rounds.sumOf { it.misses } / rounds.size
        val share get() = hits.toFloat() / (hits + misses).coerceAtLeast(1)
    }

    /** The table this prints is the quickest view of what a change to a game's rules does. */
    @Test
    fun playingWellPaysAndNothingElseDoes() {
        for (make in makers) {
            val best = HashMap<Level, Int>()
            var id = ""
            for (level in Level.entries) {
                val by = Style.entries.associateWith { style ->
                    Average((0L..1L).flatMap { seed ->
                        val g = make().heard()
                        id = g.id
                        SimRound(g, level, listOf(style), 11 + seed).finish()
                    })
                }
                println("%-15s %-6s ".format(id, level) + by.entries.joinToString("  ") { (s, a) -> "%s %5d (%3d/%3d)".format(s.name.lowercase(), a.score, a.hits, a.misses) })
                val good = by.getValue(Style.COMPETENT)
                val name = "$id $level"
                best[level] = good.score
                assertTrue("$name can be played well", good.share > if (level == Level.HARD) 0.7f else 0.9f)
                val clumsy = by.getValue(Style.CLUMSY)
                assertTrue("$name leaves room to improve", clumsy.score < good.score * 0.8f)
                assertTrue("$name gives beginners something", clumsy.score > good.score * 0.15f && (level == Level.HARD || clumsy.share > 0.6f))
                assertTrue("$name: standing still scores", by.getValue(Style.IDLE).score <= good.score * 0.02f)
                assertTrue("$name: arms held out score", by.getValue(Style.HOLDING).score < good.score * 0.2f)
                // Easy fog wiping is waving your arms; from Normal on the moth sees to it.
                val most = if (id == "fog_painters" && level == Level.EASY) 0.8f else 0.55f
                assertTrue("$name: flailing scores", by.getValue(Style.FLAILING).score < good.score * most)
            }
            assertTrue("$id: harder levels are worth it, $best", best.getValue(Level.HARD) > best.getValue(Level.EASY) * 0.95f)
        }
    }

    /** From a child far away to an adult close up, and from a fast phone to a slow, hot one. */
    @Test
    fun everyoneReachesEverything() {
        fun check(what: String, least: Float = 0.8f, players: Int = 1, round: (MotionGame, List<Style>) -> SimRound) {
            for (make in makers) {
                val g = make().heard()
                for (p in round(g, List(players) { Style.COMPETENT }).finish()) {
                    assertTrue("${g.id}, $what, P${p.slot + 1}: ${p.hits} of ${p.hits + p.misses}", p.hits >= 9 && p.hits > (p.hits + p.misses) * least)
                }
            }
        }
        for (width in listOf(0.11f, 0.28f)) check("shoulders $width wide") { g, s -> SimRound(g, Level.NORMAL, s, 3, width = width) }
        check("far away and high in the picture") { g, s -> SimRound(g, Level.NORMAL, s, 3, width = 0.12f, shoulderY = 0.25f, legsSeen = true) }
        check("low in the picture") { g, s -> SimRound(g, Level.NORMAL, s, 3, shoulderY = 0.62f) }
        check("at the edge") { g, s -> SimRound(g, Level.NORMAL, s, 3, centers = listOf(0.15f)) }
        check("slow tracking") { g, s -> SimRound(g, Level.NORMAL, s, 3, latency = 0.13f) }
        check("hands often lost") { g, s -> SimRound(g, Level.NORMAL, s, 3, lostHands = 0.35f) }
        check("4:3, two players in turn", players = 2) { g, s -> SimRound(g, Level.NORMAL, s, 3, aspect = 4f / 3f) }
        check("two players close together", players = 2) { g, s -> SimRound(g, Level.NORMAL, s, 3, width = 0.2f, centers = listOf(0.38f, 0.62f)) }
    }

    /** A window dragged narrow on DeX used to end in an exception on every frame. */
    @Test
    fun anyWindowShapeWorks() {
        val art = Art().apply { setScreenHeight(200f) }
        for (make in makers) for (aspect in listOf(0.45f, 0.7f, 2.4f)) for (players in 1..2) {
            val g = make().heard()
            val c = Canvas(Bitmap.createBitmap((200 * aspect).toInt(), 200, Bitmap.Config.ARGB_8888))
            val r = SimRound(g, Level.HARD, List(players) { Style.FLAILING }, 5, aspect = aspect, width = 0.12f)
            while (g.elapsed < 20f) {
                r.run(0.5f)
                g.draw(c, art, 0f, 0f, 200f)
            }
        }
    }

    @Test
    fun aSecondRoundIsLikeTheFirst() {
        for (make in makers) {
            val style = listOf(Style.CLUMSY)
            val fresh = SimRound(make().heard(), Level.HARD, style, 21, start = 2_000_000_000_000L).finish()[0]
            val used = make().heard()
            SimRound(used, Level.EASY, listOf(Style.FLAILING, Style.CLUMSY), 4).until(20f)
            used.abandon()
            val again = SimRound(used, Level.HARD, style, 21, start = 2_000_000_000_000L).finish()[0]
            assertEquals("${used.id} hits", fresh.hits, again.hits)
            assertEquals("${used.id} score", fresh.score, again.score)
        }
    }

    @Test
    fun leavingCostsNothingAndComingBackWorks() {
        for (make in makers) {
            val g = make().heard()
            val r = SimRound(g, Level.NORMAL, List(2) { Style.COMPETENT }, 8)
            r.until(15f)
            r.hidden += 1
            r.until(17f)
            val away = g.players[1]
            val before = Triple(away.hits, away.misses, away.score)
            val other = g.players[0].hits
            r.until(32f)
            assertEquals(g.id, before, Triple(away.hits, away.misses, away.score))
            assertTrue("${g.id}: the other plays on", g.players[0].hits > other)
            r.hidden -= 1
            r.finish()
            assertTrue("${g.id}: back in the game", away.hits > before.first + 3)
        }
    }

    @Test
    fun pausingCostsNothing() {
        for (make in makers) {
            val g = make().heard()
            val r = SimRound(g, Level.NORMAL, listOf(Style.COMPETENT), 6)
            r.until(20f)
            val p = g.players[0]
            val before = listOf(p.hits, p.misses, p.score, g.elapsed)
            g.setPaused(true)
            r.run(6f)
            assertEquals(g.id, before, listOf(p.hits, p.misses, p.score, g.elapsed))
            g.setPaused(false)
            r.finish()
            assertTrue("${g.id}: ${p.hits} of ${p.hits + p.misses} after a pause", p.hits > before[0].toInt() + 5 && p.hits > (p.hits + p.misses) * 0.9f)
        }
    }

    /** What the player sees is late and the camera sees them late: neither is their fault. */
    @Test
    fun aHandThereWhenTheBallLandsOnScreenSaves() {
        val g = Keeper().heard()
        val r = SimRound(g, Level.HARD, listOf(Style.IDLE), 2, latency = 0.13f, act = { body, _ ->
            val ball = g.cues(0).filter { it.due + SimPlayer.SCREEN_LAG < 0.03f }.minByOrNull { it.due }
            for (side in 0..1) body.rest(side)
            if (ball != null) body.jumpTo(if (ball.x < body.cx) 0 else 1, ball.x, ball.y)
        })
        r.until(45f)
        val p = g.players[0]
        assertTrue("${p.hits} saves, ${p.misses} goals", p.hits > 9 * p.misses)
    }

    /** Arms never hang quite straight down; that must not pass for a pose. */
    @Test
    fun hangingArmsAreNoPose() {
        for (seed in 0L..5L) {
            val g = ShapeShift().heard()
            val p = SimRound(g, Level.EASY, listOf(Style.IDLE), seed, seconds = 90, act = { body, _ ->
                body.pose(0, 252f, 256f)
                body.pose(1, 288f, 284f)
            }).finish()[0]
            assertEquals(0, p.hits)
        }
    }

    @Test
    fun aTrapCostsPointsOnceThereWasTimeToSeeIt() {
        val g = PopPads().heard()
        var touch: MotionGame.Cue? = null
        val r = SimRound(g, Level.HARD, listOf(Style.IDLE), 3, act = { body, t ->
            for (side in 0..1) body.rest(side)
            // Trembles on the trap, or on every ordinary pad to earn something first.
            (touch ?: g.cues(0).firstOrNull { !it.avoid })?.let { body.jumpTo(if (it.x < body.cx) 0 else 1, it.x + if ((t * 15).toInt() % 2 == 0) 0.01f else -0.01f, it.y) }
        })
        r.until(8f)
        r.untilTrue { g.cues(0).none { it.avoid } }
        // One low enough for the arm to lie on.
        fun easy(c: MotionGame.Cue) = c.avoid && kotlin.math.abs(c.y - 0.42f) < 0.1f
        r.untilTrue { g.cues(0).any(::easy) }
        touch = g.cues(0).first { easy(it) }
        val before = g.players[0].score
        assertTrue("earned $before", before > 100)
        r.run(0.4f)
        val held = g.players[0].score
        assertTrue("a hand already on its way is forgiven", held >= before && g.cues(0).any { it.key === touch!!.key })
        r.run(0.6f)
        assertTrue("$held, then ${g.players[0].score}", g.players[0].score < held)
        assertEquals(0, g.players[0].combo)
    }
}
