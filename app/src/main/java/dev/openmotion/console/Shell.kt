package dev.openmotion.console

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.os.Handler
import dev.openmotion.console.games.FogPainters
import dev.openmotion.console.games.Keeper
import dev.openmotion.console.games.LanternSlash
import dev.openmotion.console.games.PopPads
import dev.openmotion.console.games.PulseBlades
import dev.openmotion.console.games.RooftopCourier
import dev.openmotion.console.games.ShapeShift
import dev.openmotion.console.games.Updraft
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * The console UI: game picker, player lobby, settings, lasting scoreboard, pause and results
 * screens, and the running game. Fully usable with a controller, a mouse, or a raised hand held
 * over a button.
 *
 * Every screen registers its buttons as it draws; the d-pad moves focus to the nearest button in
 * that direction, so no screen needs its own navigation code. Public methods are called from the UI
 * thread (input) and the render thread (frame), serialized by this object's monitor.
 */
class Shell(
    private val scoreboard: Scoreboard,
    private val profiles: Profiles,
    private val audio: Audio,
    private val ui: Handler,
    private val host: Host,
    /** Seeds each round; tests pass a fixed one. */
    private val seed: () -> Long = System::nanoTime,
) {
    interface Host {
        fun settingsRows(): List<SettingRow>
        val roundSeconds: Int
        val beatOffsetMs: Int
        /** Last lobby choices, remembered between games. */
        var players: Int
        var level: MotionGame.Level
        /** How many people the camera should follow from now on. */
        fun trackPlayers(count: Int)
        /** A newer build is downloaded and waits to be installed. */
        val updateReady: Boolean get() = false
        fun installUpdate() = Unit
    }

    class SettingRow(val label: String, val value: String?, val action: (direction: Int) -> Unit)

    enum class Action { UP, DOWN, LEFT, RIGHT, CONFIRM, BACK, MENU, ALT }

    private enum class Screen { HOME, LOBBY, RENAME, SETTINGS, SCORES, GAME }

    val games: List<MotionGame> = listOf(
        PulseBlades(), RooftopCourier(), Updraft(), FogPainters(),
        LanternSlash(), Keeper(), PopPads(), ShapeShift(),
    )
        .onEach { it.audio = audio }

    private var screen = Screen.HOME
    private var screenSince = 0L
    private var focus = 0
    private var gameIndex = 0
    private var settingsFromPause = false
    private var game: MotionGame? = null
    private var pauseOpen = false
    private var renameSlot = 0
    private var renameText = ""
    private var resultsGame: MotionGame? = null
    private var resultsRound = -1
    private var resultRanks: List<Int> = emptyList()
    private var resultEntries: List<Scoreboard.Entry> = emptyList()

    /** Buttons laid out by the last drawn frame, for focus, mouse clicks and hand hovering. */
    private class Button(val rect: RectF = RectF(), var id: Int = 0)
    private val buttons = ArrayList<Button>()
    private var buttonCount = 0

    // Hand hover (dwell to press).
    private var hoverId = NO_BUTTON
    private var hoverStartNanos = 0L
    private var hoverSeenNanos = 0L
    private var hoverBlockedUntil = 0L
    private var hoverProgress = 0f
    /** Pressed by hand and not left since: holding on must not press it again. */
    private var hoverSpent = NO_BUTTON
    private val pointer = HandPointer()

    /** Eased 0..1 focus amount per game card. */
    private val cardGlow = FloatArray(games.size)
    private val dateFormat = SimpleDateFormat("MMM d", Locale.US)
    private var w = 1f
    private var h = 1f
    private var now = 0L
    private var lastFrameNanos = 0L

    /** A round is on screen without a menu over it. */
    val inGame: Boolean @Synchronized get() = screen == Screen.GAME && game?.phase in ACTIVE && !pauseOpen

    /** The round on screen for the log, e.g. "Pop Pads, Normal, 2 players", or null outside one. */
    val nowPlaying: String? @Synchronized get() = game?.takeIf { inGame }?.let(::describe)

    private fun describe(g: MotionGame) = "${g.title}, ${host.level.label}, ${g.players.size} player${if (g.players.size == 1) "" else "s"}"

    /** The performance stats belong over games and settings, not over the menus. */
    val showsStats: Boolean @Synchronized get() = inGame || screen == Screen.SETTINGS

    private val overlayOpen: Boolean get() = pauseOpen || game?.phase == MotionGame.Phase.OVER

    // ---- Input ----

    @Synchronized
    fun onAction(a: Action) {
        when (a) {
            Action.UP -> moveFocus(0, -1)
            Action.DOWN -> moveFocus(0, 1)
            Action.LEFT -> sideways(-1)
            Action.RIGHT -> sideways(1)
            Action.CONFIRM -> if (screen != Screen.GAME || overlayOpen) press(focus)
            Action.BACK -> back()
            Action.MENU -> when {
                screen == Screen.HOME -> press(ID_SETTINGS)
                screen == Screen.LOBBY -> press(ID_START)
                screen == Screen.RENAME -> press(ID_RENAME_OK)
                screen == Screen.GAME && game?.phase == MotionGame.Phase.OVER -> Unit
                else -> back()
            }
            Action.ALT -> when (screen) {
                Screen.HOME -> press(ID_SCORES)
                Screen.RENAME -> press(ID_RENAME_DELETE)
                Screen.SCORES -> back()
                else -> Unit
            }
        }
    }

    /** Mouse or touch at screen pixel (x, y). */
    @Synchronized
    fun onClick(x: Float, y: Float) {
        for (i in 0 until buttonCount) {
            if (buttons[i].rect.contains(x, y)) {
                press(buttons[i].id)
                return
            }
        }
        if (inGame) openPause()
    }

    /** Pause when the app loses focus. */
    @Synchronized
    fun onBackgrounded() {
        if (inGame) openPause()
    }

    /** Stops any running round and its music for good. */
    @Synchronized
    fun release() = leaveGame()

    private fun back() {
        when (screen) {
            Screen.HOME -> Unit
            Screen.LOBBY -> goHome()
            Screen.RENAME -> { show(Screen.LOBBY, ID_NAME + renameSlot); audio.play(Audio.Sfx.BACK) }
            Screen.SETTINGS, Screen.SCORES -> press(ID_BACK)
            Screen.GAME -> when {
                game?.phase == MotionGame.Phase.OVER -> goHome()
                pauseOpen -> press(ID_RESUME)
                else -> openPause()
            }
        }
    }

    /** Left and right change values on rows that have them, and move focus everywhere else. */
    private fun sideways(d: Int) {
        when {
            screen == Screen.SETTINGS -> host.settingsRows().getOrNull(focus)?.takeIf { it.value != null }?.let {
                it.action(d)
                audio.play(Audio.Sfx.SELECT)
            }
            screen == Screen.SCORES -> {
                gameIndex = (gameIndex + d).mod(games.size)
                audio.play(Audio.Sfx.SELECT)
            }
            else -> moveFocus(d, 0)
        }
    }

    /** Moves focus to the closest button in direction (dx, dy), preferring ones straight ahead. */
    private fun moveFocus(dx: Int, dy: Int) {
        if (buttonCount == 0) return
        var from: Button? = null
        for (i in 0 until buttonCount) if (buttons[i].id == focus) from = buttons[i]
        if (from == null) {
            focus = buttons[0].id
            return
        }
        var best: Button? = null
        var bestCost = Float.MAX_VALUE
        for (i in 0 until buttonCount) {
            val b = buttons[i]
            val x = b.rect.centerX() - from.rect.centerX()
            val y = b.rect.centerY() - from.rect.centerY()
            val ahead = x * dx + y * dy
            if (ahead < h * 0.01f) continue
            val aside = if (dx != 0) abs(y) else abs(x)
            // Left and right stay in the row.
            if (dx != 0 && aside > (b.rect.height() + from.rect.height()) / 2f) continue
            val cost = ahead + aside * 0.5f
            if (cost < bestCost) {
                bestCost = cost
                best = b
            }
        }
        if (best != null) {
            focus = best.id
            audio.play(Audio.Sfx.SELECT)
        }
    }

    private fun show(s: Screen, focus: Int) {
        screen = s
        this.focus = focus
        screenSince = now
        hoverSpent = NO_BUTTON
        blockHover()
    }

    private fun blockHover() {
        hoverId = NO_BUTTON
        hoverBlockedUntil = now + HOVER_COOLDOWN_NANOS
    }

    private fun openPause() {
        hoverSpent = NO_BUTTON
        pauseOpen = true
        focus = ID_RESUME
        blockHover()
        game?.setPaused(true)
        audio.play(Audio.Sfx.BACK)
    }

    private fun press(id: Int) {
        when (screen) {
            Screen.HOME -> when (id) {
                in games.indices -> openLobby(id)
                ID_SCORES -> {
                    if (focus in games.indices) gameIndex = focus
                    show(Screen.SCORES, ID_BACK)
                    audio.play(Audio.Sfx.SELECT)
                }
                ID_SETTINGS -> openSettings(fromPause = false)
                ID_UPDATE -> { host.installUpdate(); audio.play(Audio.Sfx.SELECT) }
            }
            Screen.LOBBY -> lobbyPress(id)
            Screen.RENAME -> renamePress(id)
            Screen.SETTINGS -> {
                val rows = host.settingsRows()
                if (id in rows.indices) {
                    focus = id
                    rows[id].action(1)
                    audio.play(Audio.Sfx.SELECT)
                } else if (id == ID_BACK) {
                    audio.play(Audio.Sfx.BACK)
                    if (settingsFromPause) show(Screen.GAME, ID_RESUME) else show(Screen.HOME, ID_SETTINGS)
                }
            }
            Screen.SCORES -> when (id) {
                ID_BACK -> { show(Screen.HOME, gameIndex); audio.play(Audio.Sfx.BACK) }
                in ID_TAB until ID_TAB + games.size -> { gameIndex = id - ID_TAB; audio.play(Audio.Sfx.SELECT) }
            }
            Screen.GAME -> {
                val g = game ?: return
                when (id) {
                    ID_RESUME -> { pauseOpen = false; g.setPaused(false); audio.play(Audio.Sfx.SELECT) }
                    ID_RESTART -> startGame()
                    ID_LOBBY -> openLobby(games.indexOf(g))
                    ID_PAUSE_SETTINGS -> openSettings(fromPause = true)
                    ID_QUIT -> goHome()
                }
            }
        }
    }

    private fun lobbyPress(id: Int) {
        when (id) {
            ID_COUNT + 1, ID_COUNT + 2 -> {
                focus = id
                host.players = id - ID_COUNT
                host.trackPlayers(host.players)
            }
            in ID_LEVEL until ID_LEVEL + LEVELS.size -> { focus = id; host.level = LEVELS[id - ID_LEVEL] }
            in ID_PREV until ID_PREV + MotionGame.MAX_SLOTS -> { focus = id; profiles.cycle(id - ID_PREV, -1) }
            in ID_NEXT until ID_NEXT + MotionGame.MAX_SLOTS -> { focus = id; profiles.cycle(id - ID_NEXT, 1) }
            in ID_NAME until ID_NAME + MotionGame.MAX_SLOTS -> {
                renameSlot = id - ID_NAME
                renameText = ""
                show(Screen.RENAME, ID_LETTER)
            }
            ID_START -> { startGame(); return }
            ID_BACK -> { goHome(); return }
            else -> return
        }
        audio.play(Audio.Sfx.SELECT)
    }

    private fun renamePress(id: Int) {
        when (id) {
            in ID_LETTER until ID_LETTER + 26 -> {
                focus = id
                // First letter capital, the rest small.
                val c = 'A' + (id - ID_LETTER)
                if (renameText.length < Profiles.MAX_NAME) renameText += if (renameText.isEmpty()) c else c.lowercaseChar()
            }
            ID_RENAME_DELETE -> renameText = renameText.dropLast(1)
            ID_RENAME_OK -> {
                if (renameText.isNotEmpty()) profiles.rename(renameSlot, renameText)
                show(Screen.LOBBY, ID_NAME + renameSlot)
            }
            else -> return
        }
        audio.play(Audio.Sfx.SELECT)
    }

    private fun openSettings(fromPause: Boolean) {
        settingsFromPause = fromPause
        show(Screen.SETTINGS, 0)
        audio.play(Audio.Sfx.SELECT)
    }

    private fun openLobby(index: Int) {
        leaveGame()
        gameIndex = index
        host.trackPlayers(host.players)
        show(Screen.LOBBY, ID_START)
        audio.play(Audio.Sfx.SELECT)
    }

    private fun startGame() {
        leaveGame()
        val g = games[gameIndex]
        val count = host.players
        host.trackPlayers(count)
        g.start(MotionGame.Setup(host.roundSeconds, List(count) { profiles.name(it) }, host.level, host.beatOffsetMs, seed()))
        game = g
        show(Screen.GAME, ID_RESTART)
        audio.play(Audio.Sfx.SELECT)
    }

    private fun leaveGame() {
        game?.abandon()
        game = null
        pauseOpen = false
    }

    /** Menus follow one person: whoever is in view can point, at full tracking speed. */
    private fun goHome() {
        leaveGame()
        host.trackPlayers(1)
        show(Screen.HOME, gameIndex)
        audio.play(Audio.Sfx.BACK)
    }

    // ---- Frame ----

    /** Render thread: update the running game and draw the current screen at time [now]. */
    @Synchronized
    fun frame(c: Canvas, art: Art, width: Float, height: Float, now: Long, pose: PoseFrame?, map: CameraMap) {
        w = width
        h = height
        this.now = now
        val dt = ((now - lastFrameNanos) / 1e9f).coerceIn(0f, 0.05f)
        lastFrameNanos = now
        buttonCount = 0
        when (screen) {
            Screen.HOME -> drawHome(c, art, dt)
            Screen.LOBBY -> drawLobby(c, art, pose)
            Screen.RENAME -> drawRename(c, art)
            Screen.SETTINGS -> drawSettings(c, art)
            Screen.SCORES -> drawScores(c, art)
            Screen.GAME -> game?.let { g ->
                g.update(now, pose, w / h, map)
                if (g.phase != MotionGame.Phase.OVER) g.draw(c, art, 0f, 0f, h)
                if (g.phase == MotionGame.Phase.OVER) {
                    submitResults(g)
                    drawResults(c, art, g)
                } else if (pauseOpen) {
                    drawPause(c, art)
                }
            }
        }
        if (screen != Screen.GAME || overlayOpen) updateHover(c, art, pose, map) else hoverId = NO_BUTTON

        // Each new screen fades in from dark.
        val age = (now - screenSince) / 1e9f
        if (screen != Screen.GAME && age < FADE_S) {
            art.fill.color = Color.argb((200 * (1f - age / FADE_S)).toInt().coerceIn(0, 255), 5, 6, 20)
            c.drawRect(0f, 0f, w, h, art.fill)
        }
    }

    private fun submitResults(g: MotionGame) {
        if (resultsGame === g && resultsRound == g.round) return
        resultsGame = g
        resultsRound = g.round
        focus = ID_RESTART
        hoverSpent = NO_BUTTON
        blockHover()
        val time = System.currentTimeMillis()
        resultEntries = g.players.map { Scoreboard.Entry(it.score, time, it.slot, "${host.level.label}: ${g.resultDetail(it)}", it.name) }
        AppLog.i("Round over: ${describe(g)}, score ${resultEntries.joinToString(" and ") { it.score.toString() }}")
        // A round nobody scored in is not a high score.
        val scored = resultEntries.filter { it.score > 0 }
        val ranks = if (scored.isEmpty()) emptyList() else scoreboard.submit(g.id, scored)
        resultRanks = resultEntries.map { e -> scored.indexOfFirst { it === e }.let { if (it < 0) -1 else ranks[it] } }
    }

    // ---- Shared widgets ----

    private fun button(id: Int, l: Float, t: Float, r: Float, b: Float): RectF {
        if (buttonCount == buttons.size) buttons.add(Button())
        val btn = buttons[buttonCount++]
        btn.id = id
        btn.rect.set(l, t, r, b)
        return btn.rect
    }

    private fun lit(id: Int) = focus == id || hoverId == id

    /** A text button. [chosen] marks the current value among options; focus adds the outline. */
    private fun textButton(c: Canvas, art: Art, id: Int, label: String, l: Float, t: Float, r: Float, b: Float, chosen: Boolean = false, primary: Boolean = false) {
        val u = art.unit
        val rect = button(id, l, t, r, b)
        val on = lit(id)
        val filled = chosen || primary || on
        val radius = minOf(u * 2f, rect.height() / 2f)
        art.panel(c, rect.left, rect.top, rect.right, rect.bottom, if (chosen || primary) Art.ACCENT else if (on) Art.FOCUS else Art.PANEL_LIGHT, radius)
        if (on) art.outline(c, rect.left - u * 0.6f, rect.top - u * 0.6f, rect.right + u * 0.6f, rect.bottom + u * 0.6f, Color.WHITE, u * 0.5f, radius + u * 0.6f)
        val size = art.fit(label, rect.width() - u * 3f, minOf(u * 3.6f, rect.height() * 0.45f))
        art.center(c, label, rect.centerX(), rect.centerY() + size * 0.36f, size, if (filled && (chosen || primary)) INK else Color.WHITE)
        dwell(c, art, id, rect.right - u * 1.2f, rect.top + u * 1.2f)
    }

    /** Progress of a hand held over button [id]. */
    private fun dwell(c: Canvas, art: Art, id: Int, x: Float, y: Float) {
        if (hoverId != id) return
        val u = art.unit
        art.fill.color = INK
        c.drawCircle(x, y, u * 2.6f, art.fill)
        art.progressRing(c, x, y, u * 1.9f, hoverProgress, Art.GOOD, u * 0.8f)
    }

    private fun backdrop(c: Canvas, art: Art, tint: Int, alpha: Int) {
        art.gradient(c, 0f, 0f, w, h, Art.withAlpha(NIGHT, alpha), Art.withAlpha(Art.mix(NIGHT, tint, 0.28f), alpha), 0f)
    }

    private fun hint(c: Canvas, art: Art, text: String) {
        val u = art.unit
        art.center(c, text, w / 2f, h - u * 3.5f, art.fit(text, w * 0.92f, u * 2.6f, bold = false), Art.MUTED, bold = false)
    }

    // ---- Home ----

    private fun drawHome(c: Canvas, art: Art, dt: Float) {
        val u = art.unit
        val current = games[(if (focus in games.indices) focus else gameIndex)]
        backdrop(c, art, current.theme, 225)
        art.left(c, "OPEN MOTION", u * 5f, u * 12f, u * 7f, Color.WHITE)
        art.left(c, "Pick a game", u * 5.2f, u * 17.5f, u * 3.2f, Art.MUTED, bold = false)
        if (host.updateReady) textButton(c, art, ID_UPDATE, "Update ready", w - u * 84f, u * 6f, w - u * 58f, u * 14f, primary = true)
        textButton(c, art, ID_SCORES, "Scores  \u25B3", w - u * 55f, u * 6f, w - u * 32f, u * 14f)
        textButton(c, art, ID_SETTINGS, "Settings  \u2630", w - u * 29f, u * 6f, w - u * 5f, u * 14f)

        val gap = u * 3f
        val top = u * 23f
        val rows = (games.size + HOME_COLUMNS - 1) / HOME_COLUMNS
        val cw = minOf((w - u * 10f - gap * (HOME_COLUMNS - 1)) / HOME_COLUMNS, u * 48f)
        val ch = (h - top - u * 8f - gap * (rows - 1)) / rows
        val left = (w - cw * HOME_COLUMNS - gap * (HOME_COLUMNS - 1)) / 2f
        val iconSize = minOf(ch * 0.55f, cw * 0.6f)
        for (i in games.indices) {
            val g = games[i]
            cardGlow[i] += ((if (lit(i)) 1f else 0f) - cardGlow[i]) * (dt * 14f).coerceAtMost(1f)
            val k = cardGlow[i]
            val x = left + (i % HOME_COLUMNS) * (cw + gap)
            val y = top + (i / HOME_COLUMNS) * (ch + gap)
            val r = button(i, x, y, x + cw, y + ch)
            val grow = u * 1.2f * k
            val l = r.left - grow
            val t = r.top - grow
            val rt = r.right + grow
            val b = r.bottom + grow
            art.gradient(c, l, t, rt, b, Art.mix(NIGHT, g.theme, 0.55f), Art.mix(NIGHT, g.theme, 0.12f), u * 3f)
            if (k > 0.02f) art.outline(c, l, t, rt, b, Art.withAlpha(Color.WHITE, (255 * k).toInt()), u * 0.6f, u * 3f)
            g.drawIcon(c, art, r.centerX(), r.top + u * 1.5f + iconSize * 0.5f, iconSize, if (lit(i)) now % ICON_LOOP_NANOS / 1e9f else 0f)
            art.center(c, g.title, r.centerX(), r.bottom - u * 10.2f, art.fit(g.title, cw * 0.86f, u * 4f), Color.WHITE)
            art.center(c, g.tagline, r.centerX(), r.bottom - u * 6.6f, art.fit(g.tagline, cw * 0.9f, u * 2.4f, bold = false), Art.SOFT, bold = false)
            val best = scoreboard.top(g.id).firstOrNull()
            val line = if (best != null) "${best.name}  ${best.score}" else "No score yet"
            art.center(c, line, r.centerX(), r.bottom - u * 2.2f, art.fit(line, cw * 0.86f, u * 2.7f), if (best != null) Art.ACCENT else Art.MUTED)
            dwell(c, art, i, rt - u * 4f, t + u * 4f)
        }
        hint(c, art, "D-pad to choose    \u2715 select    or raise a hand and hold the pointer on a button")
    }

    // ---- Lobby ----

    private fun drawLobby(c: Canvas, art: Art, pose: PoseFrame?) {
        val u = art.unit
        val g = games[gameIndex]
        val count = host.players
        backdrop(c, art, g.theme, 215)
        textButton(c, art, ID_BACK, "\u25CB  Back", u * 5f, u * 5f, u * 24f, u * 12f)
        art.title(c, g.title, w / 2f, u * 12f, u * 7f, g.theme)
        art.center(c, g.howTo, w / 2f, u * 17.5f, art.fit(g.howTo, w * 0.8f, u * 3f, bold = false), Color.WHITE, bold = false)

        val mid = w / 2f
        val half = u * 31f
        textButton(c, art, ID_COUNT + 1, "1 Player", mid - half, u * 22f, mid - u, u * 30f, chosen = count == 1)
        textButton(c, art, ID_COUNT + 2, "2 Players", mid + u, u * 22f, mid + half, u * 30f, chosen = count == 2)

        // One card per player, on the side of the screen they should stand on.
        val cw = u * 62f
        for (slot in 0 until count) {
            val cx = if (count == 1) mid else mid + (slot - 0.5f) * (cw + u * 5f)
            drawPlayerCard(c, art, slot, cx, u * 33.5f, cw, pose?.players?.any { it.slot == slot } == true, count)
        }

        val lw = u * 19.5f
        for (i in LEVELS.indices) {
            val l = mid - half + i * (lw + u * 1.75f)
            textButton(c, art, ID_LEVEL + i, LEVELS[i].label, l, u * 68f, l + lw, u * 75f, chosen = host.level == LEVELS[i])
        }
        textButton(c, art, ID_START, "START", mid - half, u * 79f, mid + half, u * 90f, primary = true)
        hint(c, art, "\u2715 select    \u25CB back    select a name to change it")
    }

    private fun drawPlayerCard(c: Canvas, art: Art, slot: Int, cx: Float, top: Float, cw: Float, seen: Boolean, count: Int) {
        val u = art.unit
        val color = Art.playerColor(slot)
        val l = cx - cw / 2f
        val r = cx + cw / 2f
        val b = top + u * 31f
        art.gradient(c, l, top, r, b, Art.mix(NIGHT, color, 0.35f), Art.mix(NIGHT, color, 0.1f), u * 3f)
        art.outline(c, l, top, r, b, if (seen) Art.GOOD else Art.withAlpha(color, 120), u * 0.5f, u * 3f)
        art.standIn(c, l + u * 9f, top + u * 15.5f, u * 22f, if (seen) Art.GOOD else Art.withAlpha(color, 150))
        val tx = l + u * 19f
        art.left(c, "PLAYER ${slot + 1}", tx, top + u * 6.5f, u * 2.8f, color)
        val y = top + u * 9f
        textButton(c, art, ID_PREV + slot, "\u25C0", tx, y, tx + u * 7f, y + u * 9f)
        textButton(c, art, ID_NAME + slot, profiles.name(slot), tx + u * 8.5f, y, r - u * 11.5f, y + u * 9f)
        textButton(c, art, ID_NEXT + slot, "\u25B6", r - u * 10f, y, r - u * 3f, y + u * 9f)
        val status = when {
            seen -> "Camera sees you"
            count == 1 -> "Step into view"
            slot == 0 -> "Stand on the left"
            else -> "Stand on the right"
        }
        art.left(c, status, tx, top + u * 25f, u * 3.2f, if (seen) Art.GOOD else Color.WHITE)
    }

    private fun drawRename(c: Canvas, art: Art) {
        val u = art.unit
        backdrop(c, art, Art.playerColor(renameSlot), 235)
        art.title(c, "Who is playing?", w / 2f, u * 13f, u * 6f, Color.WHITE)
        val shown = renameText.ifEmpty { profiles.name(renameSlot) }
        art.panel(c, w / 2f - u * 35f, u * 18f, w / 2f + u * 35f, u * 30f)
        art.center(c, shown, w / 2f, u * 26.6f, u * 7f, if (renameText.isEmpty()) Art.MUTED else Art.playerColor(renameSlot))
        val cell = u * 12f
        val left = w / 2f - cell * COLUMNS / 2f
        val top = u * 35f
        for (i in 0 until 28) {
            val x = left + (i % COLUMNS) * cell
            val y = top + (i / COLUMNS) * cell
            val id = if (i < 26) ID_LETTER + i else if (i == 26) ID_RENAME_DELETE else ID_RENAME_OK
            textButton(c, art, id, RENAME_KEYS[i], x + u * 0.8f, y + u * 0.8f, x + cell - u * 0.8f, y + cell - u * 0.8f, primary = i == 27)
        }
        hint(c, art, "\u2715 type    \u25B3 delete    Options save    \u25CB cancel")
    }

    // ---- Settings ----

    private fun drawSettings(c: Canvas, art: Art) {
        val u = art.unit
        backdrop(c, art, Art.FOCUS, 225)
        val rows = host.settingsRows()
        val left = w / 2f - minOf(w * 0.36f, u * 64f)
        val right = w - left
        art.left(c, "Settings", left, u * 10f, u * 6f, Color.WHITE)
        val rowH = minOf(u * 6.6f, (h - u * 27f) / (rows.size + 1))
        var y = u * 14f
        for (i in 0..rows.size) {
            val row = rows.getOrNull(i)
            val id = if (row != null) i else ID_BACK
            val r = button(id, left, y, right, y + rowH - u * 0.7f)
            val on = lit(id)
            art.panel(c, r.left, r.top, r.right, r.bottom, if (on) Art.FOCUS else Art.PANEL, u * 1.4f)
            if (on) art.outline(c, r.left, r.top, r.right, r.bottom, Color.WHITE, u * 0.4f, u * 1.4f)
            val base = r.centerY() + u * 1.15f
            art.left(c, row?.label ?: "Back", r.left + u * 2.5f, base, u * 3.1f, Color.WHITE)
            row?.value?.let { art.right(c, if (on) "\u25C0  $it  \u25B6" else it, r.right - u * 2.5f, base, u * 3.1f, if (on) Color.WHITE else Art.ACCENT) }
            dwell(c, art, id, r.centerX(), r.centerY())
            y += rowH
        }
    }

    // ---- Scores ----

    private fun drawScores(c: Canvas, art: Art) {
        val u = art.unit
        val g = games[gameIndex]
        backdrop(c, art, g.theme, 230)
        art.left(c, "High scores", u * 5f, u * 11f, u * 6f, Color.WHITE)
        textButton(c, art, ID_BACK, "\u25CB  Back", w - u * 25f, u * 5f, w - u * 5f, u * 12f)
        val tabW = (w - u * 10f) / HOME_COLUMNS
        for (i in games.indices) {
            val l = u * 5f + (i % HOME_COLUMNS) * tabW
            val t = u * 14.5f + (i / HOME_COLUMNS) * u * 6.6f
            textButton(c, art, ID_TAB + i, games[i].title, l + u * 0.6f, t, l + tabW - u * 0.6f, t + u * 5.8f, chosen = i == gameIndex)
        }
        val l = u * 9f
        val r = w - u * 9f
        val bottom = h - u * 8f
        art.panel(c, u * 5f, u * 29f, w - u * 5f, bottom)
        val list = scoreboard.top(g.id)
        if (list.isEmpty()) {
            art.center(c, "No scores yet. Go set one!", w / 2f, u * 58f, u * 4.4f, Color.WHITE)
        } else {
            val plays = scoreboard.plays(g.id)
            art.left(c, if (plays == 1) "1 round played" else "$plays rounds played", l, u * 33.5f, u * 2.8f, Art.MUTED, bold = false)
        }
        val rowH = minOf(u * 5.4f, (bottom - u * 38f) / Scoreboard.KEEP)
        var y = u * 36f + rowH
        list.forEachIndexed { i, e ->
            val color = if (i == 0) Art.ACCENT else Color.WHITE
            art.left(c, "${i + 1}", l, y, rowH * 0.68f, color)
            art.left(c, e.name, l + u * 8f, y, rowH * 0.68f, color)
            art.right(c, e.score.toString(), l + u * 52f, y, rowH * 0.72f, color)
            art.left(c, dateFormat.format(Date(e.epochMillis)), l + u * 60f, y, rowH * 0.58f, Art.MUTED, bold = false)
            val dx = l + u * 76f
            art.left(c, e.detail, dx, y, art.fit(e.detail, r - dx, rowH * 0.58f, bold = false), Art.MUTED, bold = false)
            y += rowH
        }
        hint(c, art, "\u25C0 \u25B6 switch game    \u25CB back")
    }

    // ---- Pause and results ----

    private fun drawPause(c: Canvas, art: Art) {
        val u = art.unit
        backdrop(c, art, game?.theme ?: Art.FOCUS, 200)
        art.title(c, "Paused", w / 2f, u * 22f, u * 8f, Color.WHITE)
        for (i in PAUSE_ITEMS.indices) {
            val y = u * 29f + i * u * 11.5f
            textButton(c, art, PAUSE_ITEMS[i].first, PAUSE_ITEMS[i].second, w / 2f - u * 32f, y, w / 2f + u * 32f, y + u * 9.5f, primary = i == 0)
        }
    }

    private fun drawResults(c: Canvas, art: Art, g: MotionGame) {
        val u = art.unit
        backdrop(c, art, g.theme, 215)
        val top = resultEntries.maxOfOrNull { it.score } ?: 0
        val leaders = resultEntries.filter { it.score == top }
        val headline = when {
            resultEntries.size < 2 -> "Round over"
            leaders.size > 1 -> "It's a draw!"
            else -> "${leaders[0].name} wins!"
        }
        art.title(c, headline, w / 2f, u * 15f, u * 8f, if (leaders.size == 1 && resultEntries.size > 1) Art.playerColor(leaders[0].player) else Color.WHITE)
        art.center(c, "${g.title}  \u2022  ${host.level.label}", w / 2f, u * 20.5f, u * 3f, Art.MUTED, bold = false)

        val l = w / 2f - minOf(w * 0.44f, u * 78f)
        val r = w - l
        val split = l + (r - l) * 0.6f
        val cardH = u * 21f
        resultEntries.forEachIndexed { i, e ->
            val t = u * 25f + i * (cardH + u * 2.5f)
            val color = Art.playerColor(e.player)
            art.gradient(c, l, t, split, t + cardH, Art.mix(NIGHT, color, 0.4f), Art.mix(NIGHT, color, 0.12f), u * 3f)
            art.left(c, e.name, l + u * 4f, t + u * 6f, u * 3.8f, color)
            art.left(c, e.score.toString(), l + u * 4f, t + u * 14.5f, u * 8f, Color.WHITE)
            art.left(c, e.detail, l + u * 4f, t + u * 18.6f, art.fit(e.detail, split - l - u * 8f, u * 2.7f, bold = false), Art.SOFT, bold = false)
            val rank = resultRanks.getOrElse(i) { -1 }
            if (rank >= 0) art.right(c, if (rank == 0) "NEW BEST!" else "#${rank + 1} all time", split - u * 4f, t + u * 6f, u * 3.4f, if (rank == 0) Art.GOOD else Art.ACCENT)
        }

        val sl = split + u * 3f
        art.panel(c, sl, u * 25f, r, u * 69.5f, radius = u * 3f)
        art.left(c, "Top scores", sl + u * 3f, u * 31f, u * 3.4f, Color.WHITE)
        val list = scoreboard.top(g.id)
        for (i in 0 until minOf(list.size, 7)) {
            val e = list[i]
            val y = u * 37f + i * u * 5f
            val color = if (i == 0) Art.ACCENT else Color.WHITE
            art.left(c, "${i + 1}  ${e.name}", sl + u * 3f, y, u * 3f, color)
            art.right(c, e.score.toString(), r - u * 3f, y, u * 3f, color)
        }

        val bw = (r - l - u * 6f) / 3f
        for (i in RESULT_ITEMS.indices) {
            val bl = l + i * (bw + u * 3f)
            textButton(c, art, RESULT_ITEMS[i].first, RESULT_ITEMS[i].second, bl, u * 77f, bl + bw, u * 88f, primary = i == 0)
        }
    }

    // ---- Hand hover ----

    /** Raised hands point (see [HandPointer]); holding one on a button for [DWELL_NANOS] presses it. */
    private fun updateHover(c: Canvas, art: Art, pose: PoseFrame?, map: CameraMap) {
        pointer.update(pose, map, now)
        var target = NO_BUTTON
        for (slot in 0 until MotionGame.MAX_SLOTS) {
            if (target == NO_BUTTON && pointer.active(slot)) target = buttonAt(pointer.x(slot) * w, pointer.y(slot) * h)
        }
        if (target != hoverSpent) hoverSpent = NO_BUTTON
        val over = if (now < hoverBlockedUntil || target == hoverSpent) NO_BUTTON else target
        if (over == hoverId) {
            hoverSeenNanos = now
        } else if (over != NO_BUTTON || now - hoverSeenNanos > HOVER_GRACE_NANOS) {
            // A brief slip off the button does not restart the hold.
            hoverId = over
            hoverStartNanos = now
            hoverSeenNanos = now
            if (over != NO_BUTTON) audio.play(Audio.Sfx.SELECT)
        }
        hoverProgress = if (hoverId == NO_BUTTON) 0f else ((now - hoverStartNanos).toFloat() / DWELL_NANOS).coerceIn(0f, 1f)
        if (hoverProgress >= 1f) {
            val id = hoverId
            val from = screen
            blockHover()
            hoverSpent = id
            // Presses run on the UI thread like any other input (settings may touch the camera).
            ui.post { synchronized(this) { if (screen == from) press(id) } }
        }
        for (slot in 0 until MotionGame.MAX_SLOTS) {
            if (!pointer.active(slot)) continue
            val x = pointer.x(slot) * w
            val y = pointer.y(slot) * h
            art.fill.color = Art.withAlpha(INK, 170)
            c.drawCircle(x, y, art.u(3.6f), art.fill)
            art.progressRing(c, x, y, art.u(3f), hoverProgress, Art.GOOD, art.u(0.9f))
            art.fill.color = Art.playerColor(slot)
            c.drawCircle(x, y, art.u(1.5f), art.fill)
        }
    }

    /** The button under a hand, or the nearest one just beside it. The one already held is stickier. */
    private fun buttonAt(x: Float, y: Float): Int {
        var best = NO_BUTTON
        var bestDistance = h * SNAP
        for (i in 0 until buttonCount) {
            val b = buttons[i]
            val dx = maxOf(b.rect.left - x, x - b.rect.right, 0f)
            val dy = maxOf(b.rect.top - y, y - b.rect.bottom, 0f)
            val distance = maxOf(dx, dy) - if (b.id == hoverId) h * STICKY else 0f
            if (distance < bestDistance) {
                bestDistance = distance
                best = b.id
            }
        }
        return best
    }

    /** For tests: the middle of every button on screen, by id, and the one a hand is on. */
    @Synchronized
    internal fun buttonCenters(): Map<Int, Pair<Float, Float>> =
        (0 until buttonCount).associate { buttons[it].id to (buttons[it].rect.centerX() to buttons[it].rect.centerY()) }

    internal val hovered: Int? @Synchronized get() = hoverId.takeIf { it != NO_BUTTON }

    private companion object {
        const val NO_BUTTON = Int.MIN_VALUE
        const val ID_SCORES = 100
        const val ID_SETTINGS = 101
        const val ID_BACK = 102
        const val ID_START = 103
        const val ID_UPDATE = 104
        const val ID_COUNT = 110
        const val ID_LEVEL = 120
        const val ID_PREV = 130
        const val ID_NAME = 140
        const val ID_NEXT = 150
        const val ID_TAB = 200
        const val ID_RESUME = 300
        const val ID_RESTART = 301
        const val ID_LOBBY = 302
        const val ID_PAUSE_SETTINGS = 303
        const val ID_QUIT = 304
        const val ID_LETTER = 400
        const val ID_RENAME_DELETE = 426
        const val ID_RENAME_OK = 427
        const val COLUMNS = 7
        const val DWELL_NANOS = 1_200_000_000L
        const val HOVER_COOLDOWN_NANOS = 900_000_000L
        const val HOVER_GRACE_NANOS = 180_000_000L
        const val FADE_S = 0.2f
        /** Icon time restarts every 10 minutes, so it stays precise as a Float. */
        const val ICON_LOOP_NANOS = 600_000_000_000L
        /** How far beside a button a hand still counts, and how much more it takes to leave one; shares of the height. */
        const val SNAP = 0.02f
        const val STICKY = 0.01f
        const val HOME_COLUMNS = 4
        val NIGHT = Color.rgb(9, 11, 30)
        val INK = Color.rgb(16, 18, 40)
        val LEVELS = MotionGame.Level.values()
        val RENAME_KEYS = List(26) { ('A' + it).toString() } + "Del" + "OK"
        val PAUSE_ITEMS = listOf(
            ID_RESUME to "Resume", ID_RESTART to "Restart", ID_LOBBY to "Change players",
            ID_PAUSE_SETTINGS to "Settings", ID_QUIT to "Quit to games",
        )
        val RESULT_ITEMS = listOf(ID_RESTART to "Play again", ID_LOBBY to "Change players", ID_QUIT to "Choose game")
        val ACTIVE = setOf(MotionGame.Phase.COUNTDOWN, MotionGame.Phase.PLAYING)
    }
}
