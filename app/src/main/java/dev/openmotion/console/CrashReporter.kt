package dev.openmotion.console

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/** Saves a crash report to disk; the next launch shows it on screen so it can be shared without ADB. */
object CrashReporter {
    private const val FILE_NAME = "last_crash.txt"

    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                File(appContext.filesDir, FILE_NAME).writeText(
                    buildString {
                        appendLine(DeviceInfo.summary(appContext))
                        appendLine("Thread: ${thread.name}")
                        appendLine()
                        appendLine(stackTrace(throwable))
                        appendLine("--- Recent log ---")
                        appendLine(AppLog.dump())
                    }
                )
            } catch (_: Throwable) {
                // Never let the crash handler itself crash.
            }
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Returns the last crash report once, then deletes it. */
    fun consumeLastCrash(context: Context): String? {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) return null
        val text = runCatching { file.readText() }.getOrNull()
        file.delete()
        return text
    }

    fun stackTrace(t: Throwable): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }
}
