package dev.openmotion.console

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.util.Locale

/**
 * Writes a line of measurements to the shared log every few seconds of play, so a log from the device shows
 * how a round ran and how it changed as the phone warmed up.
 */
class PlayLog(private val context: Context) {
    private var frames = 0
    private var inferenceSum = 0L
    private var inferenceMax = 0L
    private var latencySum = 0L
    private var last = 0L

    /** Tracking thread, once per tracked frame. */
    @Synchronized
    fun onPose(pose: PoseFrame) {
        frames++
        inferenceSum += pose.inferenceMs
        inferenceMax = maxOf(inferenceMax, pose.inferenceMs)
        latencySum += pose.latencyMs
    }

    /** Call often; [game] is what is being played, or null. Returns the line when one is due. */
    @Synchronized
    fun poll(now: Long, game: String?, drawFps: Float, cameraFps: Float, drawMs: Long, processor: String, shutter: String): String? {
        if (game == null || last == 0L) {
            restart(if (game == null) 0L else now)
            return null
        }
        if (now - last < EVERY_NANOS) return null
        val n = frames.coerceAtLeast(1)
        val line = String.format(
            Locale.US,
            "Play %s | draw %.0f, camera %.0f, tracking %.0f fps | model %.0f ms (max %d) | camera-to-pose %.0f, pose-to-draw %d ms | %s | shutter %s | battery %s | free RAM %d MB",
            game, drawFps, cameraFps, frames * 1e9 / (now - last), inferenceSum.toDouble() / n, inferenceMax,
            latencySum.toDouble() / n, drawMs, processor, shutter, DeviceHealth.batteryLabel(context), DeviceHealth.freeRamMb(context),
        )
        restart(now)
        return line
    }

    private fun restart(now: Long) {
        last = now
        frames = 0
        inferenceSum = 0L
        inferenceMax = 0L
        latencySum = 0L
    }

    private companion object {
        const val EVERY_NANOS = 5_000_000_000L
    }
}

object DeviceHealth {
    /** Battery temperature, e.g. "38.5 C": the only heat reading every Android version offers. */
    fun batteryLabel(context: Context): String {
        val status: Intent? = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tenths = status?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        return if (tenths == 0) "?" else String.format(Locale.US, "%.1f C", tenths / 10f)
    }

    fun freeRamMb(context: Context): Long {
        val info = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(info)
        return info.availMem shr 20
    }
}
