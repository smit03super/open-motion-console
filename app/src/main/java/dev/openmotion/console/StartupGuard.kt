package dev.openmotion.console

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File

/** How much the app leaves out to get running. Each failed start moves one step down. */
enum class StartMode(val label: String) {
    NORMAL("Normal"),
    /** No graphics-chip tracking: its driver is the likeliest thing to take the whole app down. */
    NO_GPU("Safe: tracking on the CPU"),
    /** Also the plainest camera setup and the original model format. */
    BASIC("Safe: basic camera and tracking"),
    /** Menus only, so the report can be shared. */
    NO_CAMERA("Safe: camera off"),
}

/**
 * Stops crash loops at launch. A crash inside a driver kills the process before any handler runs, so
 * the only evidence is a start that was never finished: a flag is set before the camera and tracker
 * start and cleared once tracking has run for a few seconds, or the app is left normally. If the flag
 * is still set at the next launch, the app starts in a safer [StartMode] and stays there until the
 * next app version or [reset].
 */
class StartupGuard(private val context: Context, private val version: Long = TrackerTuning.appVersion(context)) {
    private val prefs = context.getSharedPreferences("startup", Context.MODE_PRIVATE)
    private val logFile = File(context.filesDir, "startup.log")
    private var goodFrames = 0
    @Volatile private var armed = false

    /** What the last start was doing when it died, or null if it was fine. */
    val lastFailure: String?

    var mode: StartMode
        private set

    init {
        val sameVersion = prefs.getLong(KEY_VERSION, -1L) == version
        val failed = sameVersion && prefs.getBoolean(KEY_STARTING, false)
        val saved = if (sameVersion) prefs.getInt(KEY_MODE, 0) else 0
        mode = StartMode.values()[(saved + if (failed) 1 else 0).coerceIn(0, StartMode.values().lastIndex)]
        lastFailure = if (failed) runCatching { logFile.readText() }.getOrDefault("(no startup log)") + exitReason() else null
        save(starting = false)
    }

    /** Call right before the camera and tracker start. */
    fun begin() {
        goodFrames = 0
        AppLog.startMirror(logFile)
        AppLog.i("Starting, mode: ${mode.label}")
        save(starting = true)
        armed = true
    }

    /** Call per tracked frame; the start counts as good after [GOOD_FRAMES]. */
    fun onFrameTracked() {
        if (armed && ++goodFrames >= GOOD_FRAMES) finish()
    }

    /** The start worked, or the app is being left normally. */
    fun finish() {
        if (!armed) return
        armed = false
        AppLog.stopMirror()
        save(starting = false)
    }

    /** Try a normal start again. */
    fun reset() {
        mode = StartMode.NORMAL
        save(starting = false)
    }

    /** Written through to disk at once: the next instruction may be the one that crashes. */
    @SuppressLint("ApplySharedPref")
    private fun save(starting: Boolean) {
        prefs.edit().putLong(KEY_VERSION, version).putInt(KEY_MODE, mode.ordinal).putBoolean(KEY_STARTING, starting).commit()
    }

    /** Android 11+ remembers why the process ended. */
    private fun exitReason(): String {
        if (Build.VERSION.SDK_INT < 30) return ""
        val exit = runCatching {
            context.getSystemService(ActivityManager::class.java)?.getHistoricalProcessExitReasons(null, 0, 1)?.firstOrNull()
        }.getOrNull() ?: return ""
        return "\nAndroid says: reason ${exit.reason}, status ${exit.status}, ${exit.description ?: "no description"}"
    }

    private companion object {
        const val KEY_VERSION = "version"
        const val KEY_MODE = "mode"
        const val KEY_STARTING = "starting"
        /** About five seconds of tracking in menus. */
        const val GOOD_FRAMES = 75
    }
}
