package dev.openmotion.console

import android.content.Context

enum class CameraFacing { FRONT, BACK }

class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var facing: CameraFacing
        get() = runCatching { CameraFacing.valueOf(prefs.getString(KEY_FACING, null) ?: "") }
            .getOrDefault(CameraFacing.FRONT)
        set(value) = prefs.edit().putString(KEY_FACING, value.name).apply()

    /** Last choice in the lobby. */
    var players: Int
        get() = prefs.getInt(KEY_PLAYERS, 1).coerceIn(1, MAX_PLAYERS)
        set(value) = prefs.edit().putInt(KEY_PLAYERS, value.coerceIn(1, MAX_PLAYERS)).apply()

    var level: MotionGame.Level
        get() = runCatching { MotionGame.Level.valueOf(prefs.getString(KEY_LEVEL, null) ?: "") }.getOrDefault(MotionGame.Level.NORMAL)
        set(value) = prefs.edit().putString(KEY_LEVEL, value.name).apply()

    var beatOffsetMs: Int
        get() = prefs.getInt(KEY_BEAT_OFFSET, 0).takeIf { it in BEAT_OFFSETS } ?: 0
        set(value) = prefs.edit().putInt(KEY_BEAT_OFFSET, value).apply()

    var showCamera: Boolean
        get() = prefs.getBoolean(KEY_SHOW_CAMERA, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_CAMERA, value).apply()

    var smoothing: Boolean
        get() = prefs.getBoolean(KEY_SMOOTHING, true)
        set(value) = prefs.edit().putBoolean(KEY_SMOOTHING, value).apply()

    var processor: Processor
        get() = runCatching { Processor.valueOf(prefs.getString(KEY_PROCESSOR, null) ?: "") }.getOrDefault(Processor.AUTO)
        set(value) = prefs.edit().putString(KEY_PROCESSOR, value.name).apply()

    var twoPlayerMode: TwoPlayerMode
        get() = runCatching { TwoPlayerMode.valueOf(prefs.getString(KEY_TWO_PLAYER, null) ?: "") }.getOrDefault(TwoPlayerMode.AUTO)
        set(value) = prefs.edit().putString(KEY_TWO_PLAYER, value.name).apply()

    /** Short camera exposure, so fast hands do not blur. */
    var sharpMotion: Boolean
        get() = prefs.getBoolean(KEY_SHARP_MOTION, true)
        set(value) = prefs.edit().putBoolean(KEY_SHARP_MOTION, value).apply()

    var showHud: Boolean
        get() = prefs.getBoolean(KEY_HUD, true)
        set(value) = prefs.edit().putBoolean(KEY_HUD, value).apply()

    var sound: Boolean
        get() = prefs.getBoolean(KEY_SOUND, true)
        set(value) = prefs.edit().putBoolean(KEY_SOUND, value).apply()

    var roundSeconds: Int
        get() = prefs.getInt(KEY_ROUND, DEFAULT_ROUND_SECONDS).takeIf { it in ROUND_CHOICES }
            ?: DEFAULT_ROUND_SECONDS
        set(value) = prefs.edit().putInt(KEY_ROUND, value).apply()

    companion object {
        val ROUND_CHOICES = listOf(60, 75, 90)
        const val DEFAULT_ROUND_SECONDS = 75
        private const val KEY_ROUND = "round_seconds"
        private const val KEY_SOUND = "sound"
        const val MAX_PLAYERS = MoveNetTracker.MAX_PLAYERS
        private const val KEY_LEVEL = "level"
        private const val KEY_BEAT_OFFSET = "beat_offset_ms"
        /** Compensates TVs that delay sound more than picture (positive) or the reverse. */
        val BEAT_OFFSETS = (-100..200 step 20).toList()
        private const val KEY_FACING = "facing"
        private const val KEY_PLAYERS = "players"
        private const val KEY_SHOW_CAMERA = "show_camera"
        private const val KEY_SMOOTHING = "smoothing"
        private const val KEY_PROCESSOR = "processor"
        private const val KEY_TWO_PLAYER = "two_player_mode"
        private const val KEY_SHARP_MOTION = "sharp_motion"
        private const val KEY_HUD = "show_hud"
    }
}
