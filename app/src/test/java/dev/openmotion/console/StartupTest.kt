package dev.openmotion.console

import android.Manifest
import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w960dp-h540dp-land-mdpi")
class StartupTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private fun crashedStart(version: Long = 1) = StartupGuard(context, version).also {
        it.begin()
        AppLog.i("Loading model on GPU")
    }

    @Test
    fun everyFailedStartStepsDownAndSaysWhatItWasDoing() {
        assertNull(StartupGuard(context, 1).lastFailure)
        assertEquals(StartMode.NORMAL, crashedStart().mode)
        val second = crashedStart()
        assertEquals(StartMode.NO_GPU, second.mode)
        assertTrue(second.lastFailure!!.contains("Loading model on GPU"))
        assertEquals(StartMode.BASIC, crashedStart().mode)
        assertEquals(StartMode.NO_CAMERA, crashedStart().mode)
        assertEquals(StartMode.NO_CAMERA, crashedStart().mode)
    }

    @Test
    fun aModeThatWorksIsKeptUntilResetOrUpdate() {
        crashedStart()
        val safe = StartupGuard(context, 1)
        safe.begin()
        repeat(100) { safe.onFrameTracked() }
        val next = StartupGuard(context, 1)
        assertEquals(StartMode.NO_GPU, next.mode)
        assertNull(next.lastFailure)
        assertEquals("a new version starts fresh", StartMode.NORMAL, StartupGuard(context, 2).mode)
        crashedStart(2)
        StartupGuard(context, 2).reset()
        assertEquals(StartMode.NORMAL, StartupGuard(context, 2).mode)
    }

    @Test
    fun leavingEarlyIsNotACrash() {
        val guard = StartupGuard(context, 1)
        guard.begin()
        repeat(3) { guard.onFrameTracked() }
        guard.finish()
        val next = StartupGuard(context, 1)
        assertEquals(StartMode.NORMAL, next.mode)
        assertNull(next.lastFailure)
    }

    @Test
    fun theAppLaunchesTakesInputAndCloses() {
        shadowOf(ApplicationProvider.getApplicationContext<ConsoleApp>()).grantPermissions(Manifest.permission.CAMERA)
        ActivityScenario.launch(MainActivity::class.java).use { app ->
            shadowOf(Looper.getMainLooper()).idle()
            app.onActivity { a ->
                assertFalse(a.isFinishing)
                for (key in listOf(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_BUTTON_A, KeyEvent.KEYCODE_BUTTON_B)) {
                    a.onKeyDown(key, KeyEvent(KeyEvent.ACTION_DOWN, key))
                }
            }
            app.recreate()
            app.moveToState(Lifecycle.State.CREATED)
            app.moveToState(Lifecycle.State.RESUMED)
        }
        assertNull(StartupGuard(context).lastFailure)
    }

    @Test
    fun afterACrashTheReportIsShownAndTheAppStillOpens() {
        val version = TrackerTuning.appVersion(context)
        repeat(3) { crashedStart(version) }
        shadowOf(ApplicationProvider.getApplicationContext<ConsoleApp>()).grantPermissions(Manifest.permission.CAMERA)
        ActivityScenario.launch(MainActivity::class.java).use { app ->
            shadowOf(Looper.getMainLooper()).idle()
            app.onActivity { a ->
                assertTrue(ShadowDialog.getLatestDialog().isShowing)
                assertTrue(a.settingsRows().any { it.value == StartMode.NO_CAMERA.label })
            }
        }
    }
}
