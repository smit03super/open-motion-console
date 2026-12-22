package dev.openmotion.console

import android.app.Activity
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.Display

/**
 * Opens the app again after it updated itself, on the screen it was on. Android 10 and later do not let an app
 * open itself from the background; there the player opens it.
 */
class UpdateRestart : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED || Build.VERSION.SDK_INT >= 29) return
        val prefs = prefs(context)
        val asked = prefs.getLong(KEY_ASKED, 0L)
        val display = prefs.getInt(KEY_DISPLAY, Display.DEFAULT_DISPLAY)
        prefs.edit().clear().apply()
        // Installed by hand: the installer offers to open it.
        if (System.currentTimeMillis() - asked !in 0..RECENT_MS) return
        val launch = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(launch, ActivityOptions.makeBasic().setLaunchDisplayId(display).toBundle()) }
            .recoverCatching { context.startActivity(launch) }
            .onFailure { AppLog.w("Could not reopen after the update", it) }
    }

    companion object {
        private const val KEY_ASKED = "asked"
        private const val KEY_DISPLAY = "display"
        private const val RECENT_MS = 10 * 60 * 1000L

        private fun prefs(context: Context) = context.getSharedPreferences("update", Context.MODE_PRIVATE)

        /** Call when an install starts; written at once because the install ends this process. */
        @Suppress("DEPRECATION")
        fun expect(context: Context, activity: Activity) {
            prefs(context).edit()
                .putLong(KEY_ASKED, System.currentTimeMillis())
                .putInt(KEY_DISPLAY, activity.windowManager.defaultDisplay.displayId)
                .commit()
        }
    }
}
