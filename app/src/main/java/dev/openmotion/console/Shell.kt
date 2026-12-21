package dev.openmotion.console

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.os.Handler
import android.os.SystemClock
import dev.openmotion.console.games.Keeper
import dev.openmotion.console.games.LanternSlash
import dev.openmotion.console.games.PopPads
import dev.openmotion.console.games.PulseBlades
import dev.openmotion.console.games.ShapeShift
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The console UI: game picker, settings, lasting scoreboard, pause and results screens, and the
 * running game. Fully usable with a controller (d-pad, Cross, Circle, Triangle, Options), a mouse,
 * or a raised hand hovering over a button. Public methods are called from the UI thread (input)
 * and the render thread (frame), serialized by this object's monitor.
 */
class Shell(
    private val scoreboard: Scoreboard,
    private val audio: Audio,
    private val ui: Handler,
    private val host: Host,
) {
    interface Host {
        fun settingsRows(): List<SettingRow>
        fun roundSeconds(): Int
    }

    class SettingRow(val label: String, val cycles: Boolean, val action: (direction: Int) -> Unit)

    enum class Action { UP, DOWN, LEFT, RIGHT, CONFIRM, BACK, MENU, ALT }

    private enum class Screen { HOME, SETTINGS, SCORES, GAME }

    val games: List<MotionGame> = listOf(PulseBlades(), LanternSlash(), Keeper(), PopPads(), ShapeShift())
        .onEach { it.audio = audio }

    private var screen = Screen.HOME
    private var homeFocus = 0
    private var settingsFocus = 0
    private var settingsFromPause = false
    private var scoresTab = 0
    private var game: MotionGame? = null
    private var pauseOpen = false
    private var pauseFocus = 0
    private var resultsFocus = 0
    private var resultsRound = -1
    private var resultsGame: MotionGame? = null
    private var resultRanks: List<Int> = emptyList()
    private var resultEntries: List<Scoreboard.Entry> = emptyList()
    private var settingRows: List<SettingRow> = emptyList()

    /** Buttons laid out by the last drawn frame, for mouse clicks and hand hovering. */
    private class Button(val rect: RectF = RectF(), var id: Int = 0)
    private val buttons = ArrayList<Button>()
    private var buttonCount = 0

    // Hand hover (dwell to press).
    private var hoverId = NO_BUTTON
    private var hoverStartNanos = 0L
    private var hoverCooldownUntil = 0L
    private val cursorX = FloatArray(MotionGame.MAX_SLOTS * 2)
    private val cursorY = FloatArray(MotionGame.MAX_SLOTS * 2)
    private var cursorCount = 0
    private var hoverProgress = 0f

    private val dateFormat = SimpleDateFormat("MMM d", Locale.US)
    private var w = 1f
    private var h = 1f

    val inGame: Boolean @Synchronized get() = screen == Screen.GAME && game?.phase != MotionGame.Phase.OVER && !pauseOpen

    // ---- Input ----

    @Synchronized
    fun onAction(a: Action) {
        when (screen) {
            Screen.HOME -> homeAction(a)
            Screen.SETTINGS -> settingsAction(a)
            Screen.SCORES -> scoresAction(a)
            Screen.GAME -> gameAction(a)
        }
    }

    /** Mouse or touch at screen pixel (x, y). */
    @Synchronized
    fun onClick(x: Float, y: Float) {
        for (i in 0 until buttonCount) {
            val b = buttons[i]
            if (b.rect.contains(x, y)) {
                press(b.id)
                return
            }
        }
        if (screen == Screen.GAME && game?.phase == MotionGame.Phase.PLAYING && !pauseOpen) openPause()
    }

    /** Pause when the app loses focus. */
    @Synchronized
    fun onBackgrounded() {
        if (screen == Screen.GAME && game?.phase in ACTIVE && !pauseOpen) openPause()
    }

    private fun homeAction(a: Action) {
        when (a) {
            Action.LEFT -> moveHome(-1)
            Action.RIGHT -> moveHome(1)
            Action.UP -> if (homeFocus < games.size) setHomeFocus(ID_SCORES)
            Action.DOWN -> if (homeFocus >= games.size) setHomeFocus(0)
            Action.CONFIRM -> press(if (homeFocus < games.size) homeFocus else homeFocus)
            Action.ALT -> press(ID_SCORES)
            Action.MENU -> press(ID_SETTINGS)
            Action.BACK -> Unit
        }
    }

    private fun moveHome(d: Int) {
        if (homeFocus >= games.size) {
            setHomeFocus(if (homeFocus == ID_SCORES) ID_SETTINGS else ID_SCORES)
        } else {
            setHomeFocus((homeFocus + d).mod(games.size))
        }
    }

    private fun setHomeFocus(f: Int) {
        if (f != homeFocus) audio.play(Audio.Sfx.SELECT)
        homeFocus = f
    }

    private fun settingsAction(a: Action) {
        val rows = host.settingsRows()
        val count = rows.size + 1
        when (a) {
            Action.UP -> { settingsFocus = (settingsFocus - 1).mod(count); audio.play(Audio.Sfx.SELECT) }
            Action.DOWN -> { settingsFocus = (settingsFocus + 1).mod(count); audio.play(Audio.Sfx.SELECT) }
            Action.LEFT -> rows.getOrNull(settingsFocus)?.takeIf { it.cycles }?.action?.invoke(-1)
            Action.RIGHT -> rows.getOrNull(settingsFocus)?.takeIf { it.cycles }?.action?.invoke(1)
            Action.CONFIRM -> press(if (settingsFocus < rows.size) settingsFocus else ID_BACK)
            Action.BACK, Action.MENU -> press(ID_BACK)
            Action.ALT -> Unit
        }
    }

    private fun scoresAction(a: Action) {
        when (a) {
            Action.LEFT -> { scoresTab = (scoresTab - 1).mod(games.size); audio.play(Audio.Sfx.SELECT) }
            Action.RIGHT -> { scoresTab = (scoresTab + 1).mod(games.size); audio.play(Audio.Sfx.SELECT) }
            Action.BACK, Action.ALT, Action.MENU, Action.CONFIRM -> press(ID_BACK)
            else -> Unit
        }
    }

    private fun gameAction(a: Action) {
        val g = game ?: return
        when {
            g.phase == MotionGame.Phase.OVER -> when (a) {
                Action.LEFT, Action.UP -> { resultsFocus = 0; audio.play(Audio.Sfx.SELECT) }
                Action.RIGHT, Action.DOWN -> { resultsFocus = 1; audio.play(Audio.Sfx.SELECT) }
                Action.CONFIRM -> press(ID_RESULT_BASE + resultsFocus)
                Action.BACK -> press(ID_RESULT_BASE + 1)
                else -> Unit
            }
            pauseOpen -> when (a) {
                Action.UP -> { pauseFocus = (pauseFocus - 1).mod(PAUSE_ITEMS.size); audio.play(Audio.Sfx.SELECT) }
                Action.DOWN -> { pauseFocus = (pauseFocus + 1).mod(PAUSE_ITEMS.size); audio.play(Audio.Sfx.SELECT) }
                Action.CONFIRM -> press(ID_PAUSE_BASE + pauseFocus)
                Action.BACK, Action.MENU -> press(ID_PAUSE_BASE)
                else -> Unit
            }
            else -> if (a == Action.MENU || a == Action.BACK) openPause()
        }
    }

    private fun openPause() {
        pauseOpen = true
        pauseFocus = 0
        game?.setPaused(true)
        audio.play(Audio.Sfx.BACK)
    }

    private fun press(id: Int) {
        when (screen) {
            Screen.HOME -> when (id) {
                in games.indices -> startGame(games[id])
                ID_SCORES -> { scoresTab = homeFocus.coerceIn(0, games.size - 1); screen = Screen.SCORES; audio.play(Audio.Sfx.SELECT) }
                ID_SETTINGS -> openSettings(fromPause = false)
            }
            Screen.SETTINGS -> {
                val rows = host.settingsRows()
                if (id in rows.indices) {
                    settingsFocus = id
                    rows[id].action(1)
                    audio.play(Audio.Sfx.SELECT)
                } else if (id == ID_BACK) {
                    audio.play(Audio.Sfx.BACK)
                    screen = if (settingsFromPause) Screen.GAME else Screen.HOME
                }
            }
            Screen.SCORES -> when (id) {
                ID_BACK -> { screen = Screen.HOME; audio.play(Audio.Sfx.BACK) }
                in ID_TAB_BASE until ID_TAB_BASE + games.size -> scoresTab = id - ID_TAB_BASE
            }
            Screen.GAME -> {
                val g = game ?: return
                when (id) {
                    ID_PAUSE_BASE -> { pauseOpen = false; g.setPaused(false) }
                    ID_PAUSE_BASE + 1 -> { pauseOpen = false; g.abandon(); startGame(g) }
                    ID_PAUSE_BASE + 2 -> openSettings(fromPause = true)
                    ID_PAUSE_BASE + 3 -> quitToHome()
                    ID_RESULT_BASE -> startGame(g)
                    ID_RESULT_BASE + 1 -> quitToHome()
                }
            }
        }
    }

    private fun openSettings(fromPause: Boolean) {
        settingsFromPause = fromPause
        settingsFocus = 0
        screen = Screen.SETTINGS
        audio.play(Audio.Sfx.SELECT)
    }

    private fun startGame(g: MotionGame) {
        game?.takeIf { it !== g }?.abandon()
        game = g
        pauseOpen = false
        resultsFocus = 0
        g.start(host.roundSeconds())
        screen = Screen.GAME
        audio.play(Audio.Sfx.SELECT)
    }

    private fun quitToHome() {
        game?.abandon()
        game?.setPaused(false)
        pauseOpen = false
        homeFocus = games.indexOf(game).coerceAtLeast(0)
        screen = Screen.HOME
        audio.play(Audio.Sfx.BACK)
    }

    // ---- Frame ----

    /** Render thread: update the running game and draw the current screen. */
    @Synchronized
    fun frame(c: Canvas, art: Art, width: Float, height: Float, pose: PoseFrame?, map: CameraMap) {
        w = width
        h = height
        buttonCount = 0
        val now = SystemClock.elapsedRealtimeNanos()
        val g = game
        if (screen == Screen.GAME && g != null) {
            g.update(now, pose, w / h, map)
            g.draw(c, art, 0f, 0f, h)
            if (g.phase == MotionGame.Phase.OVER) {
                submitResults(g)
                drawResults(c, art, g)
            } else if (pauseOpen) {
                drawPause(c, art)
            }
        } else if (screen == Screen.GAME) {
            screen = Screen.HOME
        }
        when (screen) {
            Screen.HOME -> drawHome(c, art, now)
            Screen.SETTINGS -> drawSettings(c, art)
            Screen.SCORES -> drawScores(c, art)
            Screen.GAME -> Unit
        }
        val interactive = screen != Screen.GAME || pauseOpen || g?.phase == MotionGame.Phase.OVER
        if (interactive) updateHover(c, art, now, pose, map) else hoverId = NO_BUTTON
    }

    private fun submitResults(g: MotionGame) {
        if (resultsGame === g && resultsRound == g.round) return
        resultsGame = g
        resultsRound = g.round
        val now = System.currentTimeMillis()
        resultEntries = g.players.map { Scoreboard.Entry(it.score, now, it.slot, g.resultDetail(it)) }
        resultRanks = if (resultEntries.isEmpty()) emptyList() else scoreboard.submit(g.id, resultEntries)
    }

    private fun button(id: Int, l: Float, t: Float, r: Float, b: Float): RectF {
        if (buttonCount == buttons.size) buttons.add(Button())
        val btn = buttons[buttonCount++]
        btn.id = id
        btn.rect.set(l, t, r, b)
        return btn.rect
    }

    private fun focusedOrHovered(id: Int, focused: Boolean) = focused || hoverId == id

    // ---- Home ----

    private fun drawHome(c: Canvas, art: Art, now: Long) {
        val u = art.unit
        art.fill.color = Color.argb(120, 5, 6, 20)
        c.drawRect(0f, 0f, w, h, art.fill)
        art.left(c, "OPEN MOTION", u * 4f, u * 11f, u * 7.5f, Art.ACCENT)
        art.left(c, "Move to play. No accounts, no subscriptions.", u * 4.2f, u * 16f, u * 2.8f, Art.MUTED, bold = false)

        pill(c, art, ID_SCORES, "Scores  \u25B3", w - u * 52f, u * 5f, u * 22f, homeFocus == ID_SCORES)
        pill(c, art, ID_SETTINGS, "Settings  \u2630", w - u * 27f, u * 5f, u * 23f, homeFocus == ID_SETTINGS)

        val n = games.size
        val gapX = u * 2f
        val cw = minOf((w - u * 8f - gapX * (n - 1)) / n, u * 44f)
        val ch = minOf(cw * 1.5f, u * 62f)
        val total = cw * n + gapX * (n - 1)
        var x = (w - total) / 2f
        val top = u * 24f
        val t = now / 1e9f
        for (i in 0 until n) {
            val g = games[i]
            val focused = focusedOrHovered(i, homeFocus == i)
            val grow = if (focused) u * 1.2f else 0f
            val r = button(i, x - grow, top - grow, x + cw + grow, top + ch + grow)
            art.panel(c, r.left, r.top, r.right, r.bottom, if (focused) Art.PANEL_LIGHT else Art.PANEL)
            if (focused) art.outline(c, r.left, r.top, r.right, r.bottom, Art.ACCENT, u * 0.6f)
            g.drawIcon(c, art, r.centerX(), r.top + cw * 0.5f, cw * 0.7f, if (focused) t else 0f)
            var y = r.top + cw * 1.0f
            art.center(c, g.title, r.centerX(), y, fit(art, g.title, cw * 0.9f, u * 4f), Color.WHITE)
            y += u * 4.2f
            art.center(c, g.tagline, r.centerX(), y, fit(art, g.tagline, cw * 0.9f, u * 2.4f, bold = false), Art.MUTED, bold = false)
            val best = scoreboard.best(g.id)
            y = r.bottom - u * 3f
            art.center(c, if (best > 0) "Best $best" else "No score yet", r.centerX(), y, u * 3f, if (best > 0) Art.ACCENT else Art.MUTED)
            if (focused && hoverId == i) art.progressRing(c, r.right - u * 4f, r.top + u * 4f, u * 2.2f, hoverProgress, Art.ACCENT, u * 0.6f)
            x += cw + gapX
        }
        art.center(c, "\u2190 \u2192 choose    Cross play    \u25B3 scores    Options settings    or raise a hand and hold it on a card",
            w / 2f, h - u * 4f, fit(art, "\u2190 \u2192 choose    Cross play    \u25B3 scores    Options settings    or raise a hand and hold it on a card", w * 0.92f, u * 2.6f, bold = false),
            Art.MUTED, bold = false)
    }

    private fun pill(c: Canvas, art: Art, id: Int, label: String, x: Float, y: Float, width: Float, focused: Boolean) {
        val u = art.unit
        val on = focusedOrHovered(id, focused)
        val r = button(id, x, y, x + width, y + u * 7f)
        art.panel(c, r.left, r.top, r.right, r.bottom, if (on) Art.ACCENT else Art.PANEL, u * 3.5f)
        art.center(c, label, r.centerX(), r.centerY() + u * 1.2f, u * 3.2f, if (on) Color.BLACK else Color.WHITE)
        if (hoverId == id) art.progressRing(c, r.right - u * 3.5f, r.centerY(), u * 1.8f, hoverProgress, Color.BLACK, u * 0.5f)
    }

    private fun fit(art: Art, s: String, maxW: Float, size: Float, bold: Boolean = true): Float {
        val wNow = art.measure(s, size, bold)
        return if (wNow <= maxW) size else size * maxW / wNow
    }

    // ---- Settings ----

    private fun drawSettings(c: Canvas, art: Art) {
        val u = art.unit
        dimAll(c, art, 170)
        settingRows = host.settingsRows()
        val rows = settingRows
        val rowH = u * 6.6f
        val panelW = minOf(w * 0.6f, u * 120f)
        val panelH = rowH * (rows.size + 1) + u * 14f
        val l = (w - panelW) / 2f
        val t = ((h - panelH) / 2f).coerceAtLeast(u * 2f)
        art.panel(c, l, t, l + panelW, t + panelH)
        art.left(c, "Settings", l + u * 3f, t + u * 7f, u * 5f, Art.ACCENT)
        art.right(c, "\u2190 \u2192 change   Circle back", l + panelW - u * 3f, t + u * 6.5f, u * 2.4f, Art.MUTED, bold = false)
        var y = t + u * 10f
        for (i in 0..rows.size) {
            val id = if (i < rows.size) i else ID_BACK
            val label = if (i < rows.size) rows[i].label else "Back"
            val focused = focusedOrHovered(id, settingsFocus == i)
            val r = button(id, l + u * 2f, y, l + panelW - u * 2f, y + rowH - u * 0.8f)
            if (focused) art.panel(c, r.left, r.top, r.right, r.bottom, Art.ACCENT, u * 1.2f)
            art.left(c, label, r.left + u * 2f, r.centerY() + u * 1.2f, u * 3.4f, if (focused) Color.BLACK else Color.WHITE)
            if (i < rows.size && rows[i].cycles) art.right(c, "\u25C0 \u25B6", r.right - u * 2f, r.centerY() + u * 1.2f, u * 3f, if (focused) Color.BLACK else Art.MUTED)
            if (hoverId == id) art.progressRing(c, r.right - u * 10f, r.centerY(), u * 1.8f, hoverProgress, Color.BLACK, u * 0.5f)
            y += rowH
        }
    }

    // ---- Scores ----

    private fun drawScores(c: Canvas, art: Art) {
        val u = art.unit
        dimAll(c, art, 190)
        art.left(c, "High scores", u * 4f, u * 10f, u * 6f, Art.ACCENT)
        val back = button(ID_BACK, w - u * 26f, u * 4f, w - u * 4f, u * 11f)
        val backOn = hoverId == ID_BACK
        art.panel(c, back.left, back.top, back.right, back.bottom, if (backOn) Art.ACCENT else Art.PANEL, u * 3.5f)
        art.center(c, "Back  \u25CB", back.centerX(), back.centerY() + u * 1.2f, u * 3.2f, if (backOn) Color.BLACK else Color.WHITE)

        val tabW = (w - u * 8f) / games.size
        for (i in games.indices) {
            val l = u * 4f + i * tabW
            val r = button(ID_TAB_BASE + i, l + u * 0.5f, u * 14f, l + tabW - u * 0.5f, u * 21f)
            val on = scoresTab == i || hoverId == ID_TAB_BASE + i
            art.panel(c, r.left, r.top, r.right, r.bottom, if (scoresTab == i) Art.ACCENT else if (on) Art.PANEL_LIGHT else Art.PANEL, u * 1.5f)
            art.center(c, games[i].title, r.centerX(), r.centerY() + u * 1.2f, fit(art, games[i].title, tabW * 0.85f, u * 3.2f), if (scoresTab == i) Color.BLACK else Color.WHITE)
        }
        val g = games[scoresTab]
        val list = scoreboard.top(g.id)
        val l = u * 6f
        val r = w - u * 6f
        art.panel(c, l - u * 2f, u * 24f, r + u * 2f, h - u * 8f)
        art.left(c, "${scoreboard.plays(g.id)} rounds played", l, u * 30f, u * 2.8f, Art.MUTED, bold = false)
        if (list.isEmpty()) {
            art.center(c, "No scores yet. Go set one!", w / 2f, u * 50f, u * 4f, Art.MUTED)
        }
        var y = u * 37f
        val rowH = minOf(u * 5f, (h - u * 46f) / Scoreboard.KEEP)
        list.forEachIndexed { i, e ->
            val color = if (i == 0) Art.ACCENT else Color.WHITE
            art.left(c, "#${i + 1}", l, y, rowH * 0.7f, color)
            art.left(c, e.score.toString(), l + u * 10f, y, rowH * 0.7f, color)
            art.left(c, "P${e.player + 1}", l + u * 30f, y, rowH * 0.6f, Art.playerColor(e.player))
            art.left(c, dateFormat.format(Date(e.epochMillis)), l + u * 40f, y, rowH * 0.6f, Art.MUTED, bold = false)
            art.left(c, e.detail, l + u * 58f, y, fit(art, e.detail, r - l - u * 58f, rowH * 0.6f, bold = false), Art.MUTED, bold = false)
            y += rowH
        }
        art.center(c, "\u2190 \u2192 switch game    Circle back", w / 2f, h - u * 3f, u * 2.6f, Art.MUTED, bold = false)
    }

    // ---- Pause and results ----

    private fun drawPause(c: Canvas, art: Art) {
        val u = art.unit
        dimAll(c, art, 150)
        val panelW = u * 70f
        val rowH = u * 9f
        val panelH = rowH * PAUSE_ITEMS.size + u * 16f
        val l = (w - panelW) / 2f
        val t = (h - panelH) / 2f
        art.panel(c, l, t, l + panelW, t + panelH)
        art.center(c, "Paused", w / 2f, t + u * 9f, u * 6f, Art.ACCENT)
        var y = t + u * 13f
        for (i in PAUSE_ITEMS.indices) {
            val id = ID_PAUSE_BASE + i
            val on = focusedOrHovered(id, pauseFocus == i)
            val r = button(id, l + u * 4f, y, l + panelW - u * 4f, y + rowH - u * 1.5f)
            art.panel(c, r.left, r.top, r.right, r.bottom, if (on) Art.ACCENT else Art.PANEL_LIGHT, u * 1.5f)
            art.center(c, PAUSE_ITEMS[i], r.centerX(), r.centerY() + u * 1.3f, u * 3.6f, if (on) Color.BLACK else Color.WHITE)
            if (hoverId == id) art.progressRing(c, r.right - u * 4f, r.centerY(), u * 2f, hoverProgress, Color.BLACK, u * 0.5f)
            y += rowH
        }
    }

    private fun drawResults(c: Canvas, art: Art, g: MotionGame) {
        val u = art.unit
        dimAll(c, art, 170)
        val panelW = minOf(w * 0.86f, u * 150f)
        val panelH = u * 78f
        val l = (w - panelW) / 2f
        val t = (h - panelH) / 2f
        art.panel(c, l, t, l + panelW, t + panelH)
        art.center(c, "ROUND OVER", w / 2f, t + u * 10f, u * 7f, Art.ACCENT)
        art.center(c, g.title, w / 2f, t + u * 15f, u * 3f, Art.MUTED, bold = false)

        val leftW = panelW * 0.58f
        var y = t + u * 24f
        if (resultEntries.isEmpty()) art.left(c, "Nobody was in view this round.", l + u * 4f, y, u * 3.4f, Art.MUTED)
        val best = resultEntries.maxOfOrNull { it.score } ?: 0
        resultEntries.forEachIndexed { i, e ->
            val color = Art.playerColor(e.player)
            val crown = if (resultEntries.size > 1 && e.score == best) "  WINNER" else ""
            art.left(c, "P${e.player + 1}  ${e.score}$crown", l + u * 4f, y, u * 5f, color)
            val rank = resultRanks.getOrNull(i) ?: -1
            val badge = when {
                rank == 0 -> "NEW BEST!"
                rank > 0 -> "#${rank + 1} all time"
                else -> ""
            }
            if (badge.isNotEmpty()) art.right(c, badge, l + leftW - u * 2f, y, u * 3.2f, if (rank == 0) Art.GOOD else Art.ACCENT)
            art.left(c, e.detail, l + u * 4f, y + u * 4f, fit(art, e.detail, leftW - u * 6f, u * 2.6f, bold = false), Art.MUTED, bold = false)
            y += u * 11f
        }

        val tx = l + leftW + u * 2f
        art.left(c, "Top scores", tx, t + u * 24f, u * 3.4f, Color.WHITE)
        var ty = t + u * 29f
        scoreboard.top(g.id).take(6).forEachIndexed { i, e ->
            art.left(c, "#${i + 1}  ${e.score}", tx, ty, u * 3f, if (i == 0) Art.ACCENT else Color.WHITE)
            art.left(c, "P${e.player + 1}  ${dateFormat.format(Date(e.epochMillis))}", tx + u * 18f, ty, u * 2.6f, Art.MUTED, bold = false)
            ty += u * 4.4f
        }

        val bw = (panelW - u * 12f) / 2f
        val by = t + panelH - u * 13f
        for (i in 0..1) {
            val id = ID_RESULT_BASE + i
            val on = focusedOrHovered(id, resultsFocus == i)
            val bl = l + u * 4f + i * (bw + u * 4f)
            val r = button(id, bl, by, bl + bw, by + u * 9f)
            art.panel(c, r.left, r.top, r.right, r.bottom, if (on) Art.ACCENT else Art.PANEL_LIGHT, u * 1.5f)
            art.center(c, if (i == 0) "Play again" else "Choose game", r.centerX(), r.centerY() + u * 1.3f, u * 3.6f, if (on) Color.BLACK else Color.WHITE)
            if (hoverId == id) art.progressRing(c, r.right - u * 4f, r.centerY(), u * 2f, hoverProgress, Color.BLACK, u * 0.5f)
        }
    }

    private fun dimAll(c: Canvas, art: Art, alpha: Int) {
        art.fill.color = Color.argb(alpha, 5, 6, 20)
        c.drawRect(0f, 0f, w, h, art.fill)
    }

    // ---- Hand hover ----

    /** Raised hands act as cursors; holding one over a button for [DWELL_NANOS] presses it. */
    private fun updateHover(c: Canvas, art: Art, now: Long, pose: PoseFrame?, map: CameraMap) {
        cursorCount = 0
        pose?.players?.forEach { p ->
            val j = p.joints
            val ls = j[PoseTopology.LEFT_SHOULDER]
            val rs = j[PoseTopology.RIGHT_SHOULDER]
            val lh = j[PoseTopology.LEFT_HIP]
            val rh = j[PoseTopology.RIGHT_HIP]
            if (ls.visibility < 0.3f || rs.visibility < 0.3f) return@forEach
            val shoulderY = (ls.y + rs.y) / 2f
            val hipY = if (lh.visibility >= 0.3f && rh.visibility >= 0.3f) (lh.y + rh.y) / 2f else shoulderY + 0.25f
            val raiseLine = (shoulderY + hipY) / 2f
            for (wi in intArrayOf(PoseTopology.LEFT_WRIST, PoseTopology.RIGHT_WRIST)) {
                val wj = j[wi]
                if (wj.visibility < 0.3f || wj.y > raiseLine || cursorCount >= cursorX.size) continue
                cursorX[cursorCount] = map.x(wj.x) * h
                cursorY[cursorCount] = map.y(wj.y) * h
                cursorCount++
            }
        }
        var over = NO_BUTTON
        for (k in 0 until cursorCount) {
            for (i in 0 until buttonCount) {
                if (buttons[i].rect.contains(cursorX[k], cursorY[k])) {
                    over = buttons[i].id
                    break
                }
            }
            if (over != NO_BUTTON) break
        }
        if (now < hoverCooldownUntil) over = NO_BUTTON
        if (over != hoverId) {
            hoverId = over
            hoverStartNanos = now
            if (over != NO_BUTTON) audio.play(Audio.Sfx.SELECT)
        }
        hoverProgress = if (hoverId == NO_BUTTON) 0f else ((now - hoverStartNanos).toFloat() / DWELL_NANOS).coerceIn(0f, 1f)
        if (hoverId != NO_BUTTON && hoverProgress >= 1f) {
            val id = hoverId
            hoverId = NO_BUTTON
            hoverCooldownUntil = now + HOVER_COOLDOWN_NANOS
            // Presses run on the UI thread like any other input (settings may touch the camera).
            ui.post { synchronized(this) { press(id) } }
        }
        for (k in 0 until cursorCount) {
            art.fill.color = Art.withAlpha(Color.WHITE, 90)
            c.drawCircle(cursorX[k], cursorY[k], art.u(3.4f), art.fill)
            art.fill.color = Art.ACCENT
            c.drawCircle(cursorX[k], cursorY[k], art.u(1.6f), art.fill)
        }
    }

    private companion object {
        const val NO_BUTTON = Int.MIN_VALUE
        const val ID_SCORES = 100
        const val ID_SETTINGS = 101
        const val ID_BACK = 999
        const val ID_TAB_BASE = 200
        const val ID_PAUSE_BASE = 300
        const val ID_RESULT_BASE = 400
        const val DWELL_NANOS = 1_200_000_000L
        const val HOVER_COOLDOWN_NANOS = 800_000_000L
        val PAUSE_ITEMS = listOf("Resume", "Restart", "Settings", "Quit to games")
        val ACTIVE = setOf(MotionGame.Phase.COUNTDOWN, MotionGame.Phase.PLAYING)
    }
}
