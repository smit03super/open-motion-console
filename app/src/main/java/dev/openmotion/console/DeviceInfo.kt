package dev.openmotion.console

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.util.Locale

object DeviceInfo {
    private const val GIB = 1024.0 * 1024.0 * 1024.0

    fun totalRamGb(context: Context): Double {
        val am = context.getSystemService(ActivityManager::class.java) ?: return 0.0
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem / GIB
    }

    /** Conservative default: 4 GB devices (e.g. Tab S6 Lite) start with 1 player. */
    fun defaultPlayerCount(context: Context): Int = if (totalRamGb(context) >= 7.5) 2 else 1

    fun summary(context: Context): String {
        val version = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "?"
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}" else Build.HARDWARE
        return String.format(
            Locale.US,
            "Open Motion %s | %s %s (%s) | Android %s (API %d) | SoC %s | RAM %.1f GB",
            version, Build.MANUFACTURER, Build.MODEL, Build.DEVICE,
            Build.VERSION.RELEASE, Build.VERSION.SDK_INT, soc, totalRamGb(context),
        )
    }
}
