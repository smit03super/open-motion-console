package dev.openmotion.console

import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Logcat plus an in-memory ring buffer, so logs can be shared from the device without ADB. */
object AppLog {
    private const val TAG = "OpenMotion"
    private const val MAX_LINES = 800

    private val lines = ArrayDeque<String>(MAX_LINES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** While starting up, every line also goes to disk, where it survives a crash inside a driver. */
    private var mirror: File? = null

    @Synchronized
    fun startMirror(file: File) {
        mirror = file
        runCatching { file.writeText("") }
    }

    @Synchronized
    fun stopMirror() {
        mirror = null
    }

    fun i(msg: String) = add('I', msg, null)
    fun w(msg: String, t: Throwable? = null) = add('W', msg, t)
    fun e(msg: String, t: Throwable? = null) = add('E', msg, t)

    @Synchronized
    private fun add(level: Char, msg: String, t: Throwable?) {
        when (level) {
            'E' -> Log.e(TAG, msg, t)
            'W' -> Log.w(TAG, msg, t)
            else -> Log.i(TAG, msg)
        }
        val line = buildString {
            append(timeFormat.format(Date())).append(' ').append(level).append(' ').append(msg)
            if (t != null) append(" | ").append(t.javaClass.simpleName).append(": ").append(t.message)
        }
        if (lines.size >= MAX_LINES) lines.removeFirst()
        lines.addLast(line)
        mirror?.let { f -> runCatching { f.appendText(line + "\n") } }
    }

    @Synchronized
    fun dump(): String = lines.joinToString("\n")
}
