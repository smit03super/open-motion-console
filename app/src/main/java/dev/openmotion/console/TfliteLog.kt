package dev.openmotion.console

import android.os.Process
import java.util.concurrent.TimeUnit

/**
 * TensorFlow Lite only says in the system log how it set up the GPU: through OpenCL or the slower OpenGL, and how
 * much of the model it took. Copies those lines into the shared log. An app may always read its own lines.
 */
object TfliteLog {
    private val INTERESTING = listOf("Initialized Open", "Falling back", "TfLiteGpuDelegate", "Can not open OpenCL")

    /** Call after loading the model on the GPU. Returns at once. */
    fun reportGpu() {
        Thread({
            runCatching {
                val logcat = ProcessBuilder("logcat", "-d", "-v", "raw", "--pid=${Process.myPid()}", "-s", "tflite:V")
                    .redirectErrorStream(true).start()
                val lines = logcat.inputStream.bufferedReader().useLines { all -> pick(all) }
                logcat.waitFor(1, TimeUnit.SECONDS)
                AppLog.i("GPU setup: ${lines.ifEmpty { listOf("not reported") }.joinToString(" | ")}")
            }.onFailure { AppLog.w("GPU setup unknown", it) }
        }, "tflite-log").start()
    }

    /** The latest of each kind of line. */
    internal fun pick(lines: Sequence<String>): List<String> =
        lines.mapNotNull { line -> INTERESTING.indexOfFirst { it in line }.takeIf { it >= 0 }?.let { it to line.trim() } }.toMap().values.toList()
}
