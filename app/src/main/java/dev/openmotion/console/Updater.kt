package dev.openmotion.console

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Process
import android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.content.pm.PackageInfoCompat
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/** A published build that can be downloaded. */
data class Release(val build: Long, val url: String, val size: Long, val sha256: String?) {
    companion object {
        private const val REPO = "smit03super/open-motion-console"
        const val LATEST = "https://api.github.com/repos/$REPO/releases/latest"
        private const val DOWNLOADS = "https://github.com/$REPO/releases/download/"
        private const val TAG_PREFIX = "build-"

        /** Reads GitHub's description of a release; null if it holds no build of this app. */
        fun parse(json: String): Release? {
            val root = JSONObject(json)
            val build = root.optString("tag_name").takeIf { it.startsWith(TAG_PREFIX) }?.removePrefix(TAG_PREFIX)?.toLongOrNull() ?: return null
            val assets = root.optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val url = asset.optString("browser_download_url")
                if (!url.startsWith(DOWNLOADS) || !url.endsWith(".apk")) continue
                val digest = asset.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:")
                return Release(build, url, asset.optLong("size"), digest)
            }
            return null
        }
    }
}

/**
 * Finds, downloads and installs newer builds from the project's GitHub releases. Nothing about the player or
 * the device is sent. Android asks before every install, and refuses a file not signed with this app's key.
 *
 * Works off the main thread; [state] may be read from any thread. Everything else is for the main thread.
 */
class Updater(private val activity: Activity) {
    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        /** Found, but not fetched because the connection is metered. */
        data class Available(val release: Release) : State
        data class Downloading(val build: Long, val percent: Int) : State
        data class Ready(val build: Long, val file: File) : State
        data class Installing(val build: Long, val file: File) : State
        data class Failed(val reason: String) : State
    }

    private val context = activity.applicationContext
    private val current = TrackerTuning.appVersion(context)
    private val downloads = UpdateFiles(File(context.cacheDir, "updates"), ::open)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "updater")
    }

    @Volatile var state: State = State.Idle
        private set

    /** For the settings row. */
    val label: String
        get() = when (val s = state) {
            State.Idle -> "Check now"
            State.Checking -> "Checking..."
            State.UpToDate -> "Up to date (build $current)"
            is State.Available -> "Download build ${s.release.build}"
            is State.Downloading -> "Downloading build ${s.build}: ${s.percent}%"
            is State.Ready -> "Install build ${s.build}"
            is State.Installing -> "Installing build ${s.build}..."
            is State.Failed -> s.reason
        }

    val ready: Boolean get() = state is State.Ready

    private var listening = false
    private val results = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = onInstallResult(intent)
    }

    /** Looks for a newer build and downloads it, unless that would use mobile data. */
    fun check() {
        if (state is State.Checking || state is State.Downloading || state is State.Installing) return
        // Built by hand, not by CI: every release looks newer than it.
        if (current <= 1L) {
            state = State.Failed("Development build")
            return
        }
        state = State.Checking
        run("Could not check for updates") {
            val release = Release.parse(fetchText(Release.LATEST))
            when {
                release == null || release.build <= current -> {
                    downloads.clear()
                    state = State.UpToDate
                }
                context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false -> state = State.Available(release)
                else -> download(release)
            }
        }
    }

    /** The settings row and the home button: whatever comes next. */
    fun advance() {
        when (val s = state) {
            is State.Ready -> install(s)
            is State.Available -> {
                state = State.Downloading(s.release.build, 0)
                run("Download failed") { download(s.release) }
            }
            else -> check()
        }
    }

    fun release() {
        if (listening) context.unregisterReceiver(results)
        listening = false
        worker.shutdownNow()
    }

    private fun run(failure: String, task: () -> Unit) = worker.execute {
        try {
            task()
        } catch (t: Exception) {
            // Being offline is normal for a console; say so in settings and nowhere else.
            AppLog.w(failure, t)
            state = State.Failed(if (t is UpdateRefused) t.message.orEmpty() else "$failure. Try again")
        }
    }

    // ---- Download ----

    private fun download(release: Release) {
        val file = downloads.get(release) { state = State.Downloading(release.build, it) }
        checkPackage(file, release)
        AppLog.i("Update to build ${release.build} downloaded")
        state = State.Ready(release.build, file)
    }

    /** Android checks this again when installing, but only says that it failed. */
    @Suppress("DEPRECATION")
    private fun checkPackage(file: File, release: Release) {
        val pm = context.packageManager
        val new = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNATURES) ?: throw IOException("not an app")
        if (new.packageName != context.packageName || PackageInfoCompat.getLongVersionCode(new) != release.build) throw IOException("not this app's build ${release.build}")
        if (signers(new) != signers(pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES))) {
            throw UpdateRefused("Build ${release.build} has a new key: reinstall by hand")
        }
    }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> = info.signatures.orEmpty().map { it.toCharsString() }.toSet()

    private class UpdateRefused(message: String) : Exception(message)

    /** Closing the stream ends the connection. */
    private fun open(url: String): InputStream {
        val http = URL(url).openConnection() as HttpURLConnection
        http.connectTimeout = TIMEOUT_MS
        http.readTimeout = TIMEOUT_MS
        // The system's default names the device model.
        http.setRequestProperty("User-Agent", "OpenMotion-Updater")
        val code = http.responseCode
        if (code != HttpURLConnection.HTTP_OK) {
            http.disconnect()
            throw IOException("HTTP $code")
        }
        return http.inputStream
    }

    private fun fetchText(url: String): String = open(url).bufferedReader().use { it.readText() }

    // ---- Install ----

    private fun install(update: State.Ready) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            AppLog.i("Asking for permission to install updates")
            runCatching { activity.startActivity(Intent(ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))) }
                .onFailure { state = State.Failed("Allow installs in Android's settings") }
            return
        }
        // Only now, not at startup: nothing here may keep the app from opening.
        if (!listening) {
            try {
                ContextCompat.registerReceiver(context, results, IntentFilter(ACTION_RESULT), ContextCompat.RECEIVER_NOT_EXPORTED)
                listening = true
            } catch (e: RuntimeException) {
                AppLog.e("Cannot hear back from the installer", e)
                state = State.Failed("Android could not start the update")
                return
            }
        }
        state = State.Installing(update.build, update.file)
        UpdateRestart.expect(context, activity)
        run("Install failed") {
            val installer = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(context.packageName)
                setSize(update.file.length())
                if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
            val id = installer.createSession(params)
            try {
                installer.openSession(id).use { session ->
                    session.openWrite("app", 0, update.file.length()).use { out ->
                        update.file.inputStream().use { it.copyTo(out) }
                        session.fsync(out)
                    }
                    // The installer adds its answer to this intent, so it must be mutable; it names our package only.
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    val answer = PendingIntent.getBroadcast(context, id, Intent(ACTION_RESULT).setPackage(context.packageName), flags)
                    session.commit(answer.intentSender)
                }
            } catch (t: Exception) {
                runCatching { installer.abandonSession(id) }
                throw t
            }
        }
    }

    private fun onInstallResult(intent: Intent) {
        val installing = state as? State.Installing
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                // From the activity, so the question appears on the screen the game is on.
                val question = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_INTENT, Intent::class.java)
                val shown = question != null && runCatching { activity.startActivity(question) }.isSuccess
                if (!shown) state = State.Failed("Android could not ask to install")
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_FAILURE_ABORTED -> if (installing != null) state = State.Ready(installing.build, installing.file)
            else -> {
                AppLog.w("Update refused: $status ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                state = State.Failed("Android refused the update. Try again")
            }
        }
    }

    private companion object {
        const val ACTION_RESULT = "dev.openmotion.console.UPDATE_RESULT"
        const val TIMEOUT_MS = 15_000
    }
}
