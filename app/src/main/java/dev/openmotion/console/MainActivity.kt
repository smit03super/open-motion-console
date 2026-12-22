package dev.openmotion.console

import android.Manifest
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.doOnLayout
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale

/**
 * Console host: camera preview (GPU-composited) under a transparent overlay that draws the UI shell
 * and games. Pose tracking runs on the camera analysis thread. Input: PS/Xbox controller, mouse,
 * keyboard, touch, or a raised hand (dwell on a button).
 */
class MainActivity : ComponentActivity(), Shell.Host {

    private lateinit var settings: Settings
    private lateinit var guard: StartupGuard
    private lateinit var preview: PreviewView
    private lateinit var view: ConsoleView
    private lateinit var camera: CameraController
    private lateinit var audio: Audio
    private lateinit var shell: Shell
    private lateinit var scoreboard: Scoreboard
    private lateinit var updater: Updater

    private val ui = Handler(Looper.getMainLooper())
    /** Created, used and closed only on the camera analysis thread (GPU delegates need that). */
    private var tracker: MoveNetTracker? = null
    @Volatile private var trackerConfig: TrackerConfig? = null
    @Volatile private var failedConfig: TrackerConfig? = null
    @Volatile private var processorLabel = "-"
    /** Analysis thread: the previous camera frame was not tracked. */
    private var skipped = false
    private var trackerGeneration = 0
    /** People to follow right now: one in menus, the lobby's choice in games. */
    @Volatile private var trackedPlayers = 1
    @Volatile private var lastPose: PoseFrame? = null
    private val cameraFps = RateCounter()
    private val trackingFps = RateCounter()
    private val playLog by lazy { PlayLog(applicationContext) }

    private var lastAxisX = 0f
    private var lastAxisY = 0f
    private var resetArmed = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startPipeline() else view.statusMessage = "Camera permission is needed. Allow it in Settings > Apps > Open Motion."
        }

    private val hudUpdater = object : Runnable {
        override fun run() {
            updateHud()
            playLog.poll(
                SystemClock.elapsedRealtimeNanos(), shell.nowPlaying, view.renderFps(), cameraFps.rate(), view.poseToDrawMs,
                processorLabel, camera.exposureLabel,
            )?.let(AppLog::i)
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings = Settings(this)
        guard = StartupGuard(this)
        audio = Audio().apply { enabled = settings.sound }
        scoreboard = Scoreboard(this)
        updater = Updater(this)
        shell = Shell(scoreboard, Profiles(this), audio, ui, this)

        preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            visibility = if (settings.showCamera) View.VISIBLE else View.INVISIBLE
        }
        view = ConsoleView(this).apply {
            showHud = settings.showHud
            statusMessage = "Starting camera..."
            shell = this@MainActivity.shell
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(android.graphics.Color.BLACK)
            addView(preview, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        })
        hideSystemBars()
        // DeX windows can be resized; keep the tracker's crop equal to what the screen shows.
        preview.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (boundSize != 0L && sizeKey() != boundSize) preview.post { bindCamera() }
        }

        camera = CameraController(this) { frame -> onCameraFrame(frame) }
        AppLog.i(DeviceInfo.summary(this))

        val crash = CrashReporter.consumeLastCrash(this)
        val failure = guard.lastFailure
        if (failure != null) {
            AppLog.w("The last start did not finish; now ${guard.mode.label}")
            showReport("The last start crashed. Now: ${guard.mode.label}", listOfNotNull(DeviceInfo.summary(this), crash, failure).joinToString("\n\n"))
        } else if (crash != null) {
            showReport("The last session crashed", crash)
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startPipeline()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
        ui.post(hudUpdater)
        // In every start mode: a newer build may be the fix for whatever made this one start safely.
        updater.check()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onPause() {
        guard.finish()
        shell.onBackgrounded()
        super.onPause()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        view.release()
        shell.release()
        updater.release()
        camera.post { tracker?.close(); tracker = null }
        camera.release()
        audio.release()
        super.onDestroy()
    }

    // ---- Pipeline ----

    private fun startPipeline() {
        if (guard.mode == StartMode.NO_CAMERA) {
            view.statusMessage = "Camera is off after repeated crashes. Share the report, or use Settings > Start mode."
            return
        }
        guard.begin()
        rebuildTracker()
        startCamera()
    }

    /** Preview size the camera was last bound for; a new window size needs a new viewport. */
    private var boundSize = 0L

    private fun startCamera() {
        if (guard.mode == StartMode.NO_CAMERA) return
        // The viewport comes from the preview's laid-out size, so bind once it has one.
        preview.doOnLayout { bindCamera() }
    }

    private fun bindCamera() {
        boundSize = sizeKey()
        val surface = if (settings.showCamera) preview.surfaceProvider else null
        camera.start(
            settings.facing,
            surface,
            sharpMotion = settings.sharpMotion && guard.mode < StartMode.BASIC,
            plain = guard.mode >= StartMode.BASIC,
            viewPort = { preview.viewPort },
            onBound = { desc ->
                // PreviewView already mirrors the front camera; mirror the back one too so both act like a mirror.
                preview.scaleX = if (desc.facing == CameraFacing.BACK) -1f else 1f
            },
            onError = { t ->
                view.statusMessage = "Camera failed to start"
                showReport("Camera failed to start", CrashReporter.stackTrace(t))
            },
        )
    }

    private fun sizeKey(): Long = (preview.width.toLong() shl 32) or preview.height.toLong()

    /** Applies the current tracking settings; the camera thread swaps trackers on its next frame. */
    private fun rebuildTracker(remeasure: Boolean = false) {
        if (guard.mode == StartMode.NO_CAMERA) return
        if (remeasure) trackerGeneration++
        failedConfig = null
        lastPose = null
        view.pose = null
        view.statusMessage = LOADING
        trackerConfig = TrackerConfig(
            model = PoseModel.LIGHTNING,
            processor = if (guard.mode >= StartMode.NO_GPU) Processor.CPU else settings.twoPlayerMode.processor(settings.processor),
            smoothing = settings.smoothing,
            allowInt8 = guard.mode < StartMode.BASIC,
            twoPlayerMode = settings.twoPlayerMode,
            generation = trackerGeneration,
        )
        AppLog.i("Settings: ${settingsSummary()}")
    }

    /** Analysis thread: track the frame and publish the pose. */
    private fun onCameraFrame(frame: CameraController.CameraFrame) {
        cameraFps.tick()
        val config = trackerConfig ?: return
        if (config == failedConfig) return
        // Menus only need a pointer: half the tracking there keeps the phone cooler, so games run faster for longer.
        skipped = !view.playing && !skipped
        if (skipped) return
        try {
            var t = tracker
            if (t == null || (t.config != config && !t.reconfigure(config))) {
                t?.close()
                t = MoveNetTracker(applicationContext, config)
                tracker = t
            }
            t.players = trackedPlayers
            val pose = t.process(frame.rgba, frame.captureNanos, frame.mirror, frame.visible)
            if (processorLabel != t.processorLabel) {
                processorLabel = t.processorLabel
                AppLog.i("Tracker ${config.model.label} on $processorLabel")
            }
            if (view.statusMessage == LOADING) view.statusMessage = null
            view.imageWidth = pose.imageWidth
            view.imageHeight = pose.imageHeight
            trackingFps.tick()
            guard.onFrameTracked()
            lastPose = pose
            playLog.onPose(pose)
            view.pose = pose
        } catch (t: Throwable) {
            AppLog.e("Pose tracker failed", t)
            failedConfig = config
            tracker?.close()
            tracker = null
            view.statusMessage = "Pose model failed to load"
            ui.post { showReport("Pose model failed", CrashReporter.stackTrace(t)) }
        }
    }

    private fun updateHud() {
        val f = lastPose
        val model = trackerConfig?.model?.label ?: "-"
        val fps = camera.fpsRange?.let { " (asked ${it.lower}-${it.upper})" } ?: ""
        view.hudLines = listOf(
            String.format(
                Locale.US, "Render %.0f | Camera %.0f%s | Tracking %.0f fps",
                view.renderFps(), cameraFps.rate(), fps, trackingFps.rate(),
            ),
            if (f != null) {
                "Inference ${f.inferenceMs} | Camera-to-pose ${f.latencyMs} | Pose-to-draw ${view.poseToDrawMs} ms | Shutter ${camera.exposureLabel} | Drawn ${view.drawHeight}p"
            } else {
                "Inference -"
            },
            "$model | $processorLabel | Players ${f?.players?.size ?: 0}/$trackedPlayers | ${camera.active ?: "Camera -"}",
        )
    }

    // ---- Settings (Shell.Host) ----

    override val roundSeconds: Int get() = settings.roundSeconds
    override val beatOffsetMs: Int get() = settings.beatOffsetMs
    // Not "by settings::players": that reads settings while the activity is being constructed, before onCreate sets it.
    override var players: Int
        get() = settings.players
        set(value) { settings.players = value }
    override var level: MotionGame.Level
        get() = settings.level
        set(value) { settings.level = value }

    override fun trackPlayers(count: Int) {
        trackedPlayers = count
    }

    override val updateReady: Boolean get() = updater.ready

    override fun installUpdate() {
        ui.post { updater.advance() }
    }

    override fun settingsRows(): List<Shell.SettingRow> = listOf(
        Shell.SettingRow("Camera", if (settings.facing == CameraFacing.FRONT) "Front" else "Back") {
            settings.facing = if (settings.facing == CameraFacing.FRONT) CameraFacing.BACK else CameraFacing.FRONT
            startCamera()
        },
        Shell.SettingRow("Round length", "${settings.roundSeconds} s") { d ->
            settings.roundSeconds = Settings.ROUND_CHOICES.step(settings.roundSeconds, d)
        },
        Shell.SettingRow("Sound", onOff(settings.sound)) {
            settings.sound = !settings.sound
            audio.enabled = settings.sound
        },
        Shell.SettingRow("Beat sync (raise if blocks come before the beat)", "${settings.beatOffsetMs} ms") { d ->
            settings.beatOffsetMs = Settings.BEAT_OFFSETS.step(settings.beatOffsetMs, d)
        },
        Shell.SettingRow("Sharp motion (turn off if the picture is too dark)", onOff(settings.sharpMotion)) {
            settings.sharpMotion = !settings.sharpMotion
            startCamera()
        },
        Shell.SettingRow("Processor", settings.processor.name.lowercase().replaceFirstChar { it.uppercase() }) { d ->
            settings.processor = Processor.values().asList().step(settings.processor, d)
            rebuildTracker()
        },
        Shell.SettingRow("Two-player tracking", settings.twoPlayerMode.label) { d ->
            settings.twoPlayerMode = TwoPlayerMode.values().asList().step(settings.twoPlayerMode, d)
            rebuildTracker()
        },
        Shell.SettingRow("Smoothing", onOff(settings.smoothing)) {
            settings.smoothing = !settings.smoothing
            rebuildTracker()
        },
        Shell.SettingRow("Camera image", onOff(settings.showCamera)) {
            settings.showCamera = !settings.showCamera
            preview.visibility = if (settings.showCamera) View.VISIBLE else View.INVISIBLE
            startCamera()
        },
        Shell.SettingRow("Stats overlay", onOff(settings.showHud)) {
            settings.showHud = !settings.showHud
            view.showHud = settings.showHud
        },
        Shell.SettingRow("Re-measure tracker speed", null) {
            TrackerTuning.clear(this)
            rebuildTracker(remeasure = true)
        },
        Shell.SettingRow(if (resetArmed) "Reset all scores: press again to confirm" else "Reset all scores", null) {
            if (resetArmed) {
                scoreboard.clear()
                resetArmed = false
            } else {
                resetArmed = true
                ui.postDelayed({ resetArmed = false }, 4000)
            }
        },
        Shell.SettingRow("Start mode (select to retry a normal start)", guard.mode.label) {
            if (guard.mode != StartMode.NORMAL) {
                guard.reset()
                startPipeline()
            }
        },
        Shell.SettingRow("App update", updater.label) { installUpdate() },
        Shell.SettingRow("Share logs", null) {
            shareText("Open Motion logs", "${DeviceInfo.summary(this)}\nSettings: ${settingsSummary()}\n\n${AppLog.dump()}")
        },
    )

    /** The entry [d] steps after [current], wrapping around. */
    private fun <T> List<T>.step(current: T, d: Int): T = this[(indexOf(current) + d).mod(size)]

    // ---- Input ----

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val action = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_W -> Shell.Action.UP
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_S -> Shell.Action.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_A -> Shell.Action.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_D -> Shell.Action.RIGHT
            KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE -> Shell.Action.CONFIRM
            KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> Shell.Action.BACK
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_BUTTON_MODE,
            KeyEvent.KEYCODE_BUTTON_SELECT -> Shell.Action.MENU
            KeyEvent.KEYCODE_BUTTON_Y, KeyEvent.KEYCODE_BUTTON_X, KeyEvent.KEYCODE_TAB -> Shell.Action.ALT
            else -> return super.onKeyDown(keyCode, event)
        }
        shell.onAction(action)
        return true
    }

    /** D-pad as hat axes, and the left stick, both act like d-pad presses. */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_JOYSTICK) && event.action == MotionEvent.ACTION_MOVE) {
            val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            val x = if (kotlin.math.abs(hx) > 0.5f) hx else event.getAxisValue(MotionEvent.AXIS_X)
            val y = if (kotlin.math.abs(hy) > 0.5f) hy else event.getAxisValue(MotionEvent.AXIS_Y)
            if (y < -AXIS_ON && lastAxisY >= -AXIS_ON) shell.onAction(Shell.Action.UP)
            if (y > AXIS_ON && lastAxisY <= AXIS_ON) shell.onAction(Shell.Action.DOWN)
            if (x < -AXIS_ON && lastAxisX >= -AXIS_ON) shell.onAction(Shell.Action.LEFT)
            if (x > AXIS_ON && lastAxisX <= AXIS_ON) shell.onAction(Shell.Action.RIGHT)
            lastAxisX = x
            lastAxisY = y
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) shell.onClick(view.toDrawing(event.x), view.toDrawing(event.y))
        return true
    }

    // ---- Helpers ----

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun showReport(title: String, text: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(text)
            .setPositiveButton("Share") { _, _ -> shareText(title, text) }
            .setNeutralButton("Copy") { _, _ -> copyText(title, text) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun copyText(label: String, text: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun shareText(label: String, text: String) {
        copyText(label, text)
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        runCatching { startActivity(Intent.createChooser(send, label)) }
            .onFailure { AppLog.w("No app to share logs with; copied to clipboard instead", it) }
    }

    private fun settingsSummary() =
        "processor ${settings.processor.name.lowercase()}, two players ${settings.twoPlayerMode.label}, " +
            "sharp motion ${onOff(settings.sharpMotion)}, smoothing ${onOff(settings.smoothing)}, ${settings.facing.name.lowercase()} camera"

    private fun onOff(b: Boolean) = if (b) "On" else "Off"

    private companion object {
        const val AXIS_ON = 0.6f
        const val LOADING = "Loading pose model..."
    }
}
