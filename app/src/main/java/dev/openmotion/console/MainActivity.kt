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
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Camera -> pose tracking -> skeleton overlay and the Lantern Slash game, with a performance HUD
 * and a settings menu driven by touch, mouse or a gamepad (PS controller: Options opens the menu,
 * Cross starts the game or selects).
 */
class MainActivity : ComponentActivity() {

    private lateinit var settings: Settings
    private lateinit var view: ConsoleView
    private lateinit var camera: CameraController

    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    /** Created, used and closed only on the camera analysis thread (GPU delegates need that). */
    private var tracker: MoveNetTracker? = null
    @Volatile private var trackerConfig: TrackerConfig? = null
    @Volatile private var failedConfig: TrackerConfig? = null
    @Volatile private var processorLabel = "-"
    private var trackerGeneration = 0
    @Volatile private var lastPose: PoseFrame? = null
    private val cameraFps = RateCounter()
    private val trackingFps = RateCounter()

    private var menuOpen = false
    private var menuIndex = 0
    private var lastHatX = 0f
    private var lastHatY = 0f

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startPipeline() else view.statusMessage = "Camera permission is needed. Allow it in Settings > Apps > Open Motion."
        }

    private val hudUpdater = object : Runnable {
        override fun run() {
            updateHud()
            ui.postDelayed(this, 250)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings = Settings(this)
        view = ConsoleView(this).apply {
            showCamera = settings.showCamera
            showHud = settings.showHud
            statusMessage = "Starting camera..."
        }
        setContentView(view)
        hideSystemBars()

        camera = CameraController(this) { frame -> onCameraFrame(frame) }
        AppLog.i(DeviceInfo.summary(this))

        CrashReporter.consumeLastCrash(this)?.let { showReport("The last session crashed", it) }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startPipeline()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
        ui.post(hudUpdater)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        camera.post { tracker?.close(); tracker = null }
        camera.release()
        worker.shutdown()
        super.onDestroy()
    }

    // ---- Pipeline ----

    private fun startPipeline() {
        rebuildTracker()
        startCamera()
    }

    private fun startCamera() {
        camera.start(settings.facing) { t ->
            view.statusMessage = "Camera failed to start"
            showReport("Camera failed to start", CrashReporter.stackTrace(t))
        }
    }

    /** Picks the model for the current settings; the camera thread swaps trackers on its next frame. */
    private fun rebuildTracker() {
        val players = settings.players
        val model = when {
            players > 1 -> PoseModel.MULTI
            settings.accurateModel -> PoseModel.THUNDER
            else -> PoseModel.LIGHTNING
        }
        failedConfig = null
        lastPose = null
        view.pose = null
        view.statusMessage = "Loading pose model..."
        trackerConfig = TrackerConfig(model, settings.processor, settings.smoothing, players, ++trackerGeneration)
    }

    /** Analysis thread: track the frame, then publish the camera image and pose together. */
    private fun onCameraFrame(frame: CameraController.CameraFrame) {
        cameraFps.tick()
        val config = trackerConfig ?: return
        if (config == failedConfig) return
        try {
            var t = tracker
            if (t == null || t.config != config) {
                t?.close()
                t = MoveNetTracker(applicationContext, config)
                tracker = t
            }
            val pose = t.process(frame.rgba, frame.captureNanos, frame.mirror)
            if (processorLabel != t.processorLabel) {
                processorLabel = t.processorLabel
                AppLog.i("Tracker ${config.model.label} on $processorLabel")
            }
            if (view.showCamera) {
                view.cameraMirrored = frame.mirror
                view.cameraFrame = frame.bitmap()
            }
            if (view.statusMessage == "Loading pose model...") view.statusMessage = null
            onPose(pose)
        } catch (t: Throwable) {
            AppLog.e("Pose tracker failed", t)
            failedConfig = config
            tracker?.close()
            tracker = null
            view.statusMessage = "Pose model failed to load"
            ui.post { showReport("Pose model failed", CrashReporter.stackTrace(t)) }
        }
    }

    private fun onPose(frame: PoseFrame) {
        trackingFps.tick()
        lastPose = frame
        view.pose = frame
    }

    private fun updateHud() {
        val f = lastPose
        val cam = camera.active
        val model = trackerConfig?.model?.label ?: "-"
        view.hudLines = listOf(
            String.format(
                Locale.US, "Render %.0f fps | Camera %.0f fps | Tracking %.0f fps",
                view.renderFps(), cameraFps.rate(), trackingFps.rate(),
            ),
            if (f != null) {
                "Prep ${f.prepMs} ms | Inference ${f.inferenceMs} ms | Camera-to-pose ${f.latencyMs} ms | Pose-to-draw ${view.poseToDrawMs} ms"
            } else {
                "Inference -"
            },
            "$model | $processorLabel | Players ${f?.players?.size ?: 0}/${settings.players} | Smoothing ${onOff(settings.smoothing)}",
            cam?.toString() ?: "Camera -",
            "Start: Cross / click | Menu: Options / Start button",
        )
    }

    // ---- Menu ----

    private class MenuEntry(val label: () -> String, val cycles: Boolean = false, val action: (direction: Int) -> Unit)

    private val menuEntries: List<MenuEntry> = listOf(
        MenuEntry({ "Camera: ${if (settings.facing == CameraFacing.FRONT) "Front" else "Back (widest)"}" }) {
            settings.facing = if (settings.facing == CameraFacing.FRONT) CameraFacing.BACK else CameraFacing.FRONT
            startCamera()
        },
        MenuEntry({ "Players: ${settings.players}" }, cycles = true) { d ->
            settings.players = (settings.players - 1 + d).mod(Settings.MAX_PLAYERS) + 1
            rebuildTracker()
        },
        MenuEntry({ "Model: ${if (settings.accurateModel) "Accurate (Thunder)" else "Fast (Lightning)"}" }) {
            settings.accurateModel = !settings.accurateModel
            rebuildTracker()
        },
        MenuEntry({ "Processor: ${settings.processor.name.lowercase().replaceFirstChar { it.uppercase() }}" }, cycles = true) { d ->
            val all = Processor.values()
            settings.processor = all[(settings.processor.ordinal + d).mod(all.size)]
            rebuildTracker()
        },
        MenuEntry({ "Smoothing: ${onOff(settings.smoothing)}" }) {
            settings.smoothing = !settings.smoothing
            rebuildTracker()
        },
        MenuEntry({ "Camera feed: ${onOff(settings.showCamera)}" }) {
            settings.showCamera = !settings.showCamera
            view.showCamera = settings.showCamera
        },
        MenuEntry({ "Stats overlay: ${onOff(settings.showHud)}" }) {
            settings.showHud = !settings.showHud
            view.showHud = settings.showHud
        },
        MenuEntry({ "Round length: ${settings.roundSeconds} s" }, cycles = true) { d ->
            val choices = Settings.ROUND_CHOICES
            settings.roundSeconds = choices[(choices.indexOf(settings.roundSeconds) + d).mod(choices.size)]
        },
        MenuEntry({ "Start / restart game" }) {
            closeMenu()
            startGame()
        },
        MenuEntry({ "Re-measure tracker speed" }) {
            TrackerTuning.clear(this)
            rebuildTracker()
        },
        MenuEntry({ "Share logs" }) { shareText("Open Motion logs", DeviceInfo.summary(this) + "\n\n" + AppLog.dump()) },
        MenuEntry({ "Close menu" }) { closeMenu() },
    )

    private fun menuItems(): List<String> = menuEntries.map { it.label() }

    private fun openMenu() {
        menuOpen = true
        view.game.setPaused(true)
        refreshMenu()
    }

    private fun closeMenu() {
        menuOpen = false
        view.menu = null
        view.game.setPaused(false)
    }

    private fun startGame() = view.game.start(settings.roundSeconds)

    /** Starts a round unless one is running. Returns false if a round is in progress. */
    private fun startGameIfIdle(): Boolean {
        if (view.game.phase == SliceGame.Phase.PLAYING) return false
        startGame()
        return true
    }

    private fun refreshMenu() {
        if (menuOpen) view.menu = ConsoleView.MenuState("Open Motion settings", menuItems(), menuIndex)
    }

    private fun moveSelection(delta: Int) {
        menuIndex = (menuIndex + delta).mod(menuItems().size)
        refreshMenu()
    }

    /** [direction] lets left/right cycle values both ways. */
    private fun activate(index: Int, direction: Int = 1) {
        menuEntries[index].action(direction)
        refreshMenu()
    }

    // ---- Input ----

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_BUTTON_START, KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_BUTTON_MODE, KeyEvent.KEYCODE_BUTTON_SELECT -> {
                if (menuOpen) closeMenu() else openMenu()
                return true
            }
        }
        if (!menuOpen) {
            if (isConfirm(keyCode)) {
                startGameIfIdle()
                return true
            }
            return super.onKeyDown(keyCode, event)
        }
        when {
            keyCode == KeyEvent.KEYCODE_DPAD_UP -> moveSelection(-1)
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN -> moveSelection(1)
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT && menuEntries[menuIndex].cycles -> activate(menuIndex, -1)
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && menuEntries[menuIndex].cycles -> activate(menuIndex, 1)
            isConfirm(keyCode) -> activate(menuIndex)
            keyCode == KeyEvent.KEYCODE_BUTTON_B || keyCode == KeyEvent.KEYCODE_BACK -> closeMenu()
            else -> return super.onKeyDown(keyCode, event)
        }
        return true
    }

    private fun isConfirm(keyCode: Int) =
        keyCode == KeyEvent.KEYCODE_BUTTON_A || keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER

    /** Some controllers report the d-pad as hat axes instead of key events. */
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_JOYSTICK) && event.action == MotionEvent.ACTION_MOVE) {
            val hx = event.getAxisValue(MotionEvent.AXIS_HAT_X)
            val hy = event.getAxisValue(MotionEvent.AXIS_HAT_Y)
            if (menuOpen) {
                if (hy < -0.5f && lastHatY >= -0.5f) moveSelection(-1)
                if (hy > 0.5f && lastHatY <= 0.5f) moveSelection(1)
                if (menuEntries[menuIndex].cycles && hx < -0.5f && lastHatX >= -0.5f) activate(menuIndex, -1)
                if (menuEntries[menuIndex].cycles && hx > 0.5f && lastHatX <= 0.5f) activate(menuIndex, 1)
            }
            lastHatX = hx
            lastHatY = hy
            return true
        }
        return super.onGenericMotionEvent(event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            if (!menuOpen) {
                if (!startGameIfIdle()) openMenu()
            } else {
                val hit = view.menuHit(event.x, event.y)
                if (hit >= 0) {
                    menuIndex = hit
                    activate(hit)
                } else {
                    closeMenu()
                }
            }
        }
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

    private fun onOff(b: Boolean) = if (b) "On" else "Off"
}
