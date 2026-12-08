package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeCalibrationPressButton

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.SystemClock
import android.view.MotionEvent
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [SettingsPublicationEnvironmentShadow::class])
class NativeSettingsCalibrationAdmissionTest {
    /** Admit a sampler bind but hold the service connection, so no audio or asynchronous result can win the race. */
    private class PendingSampler(base: Context) : ContextWrapper(base) {
        var binds = 0
        override fun getApplicationContext(): Context = this
        override fun bindService(service: Intent, connection: ServiceConnection, flags: Int): Boolean {
            assertEquals(ReverbService::class.java.name, service.component?.className)
            assertEquals(Context.BIND_AUTO_CREATE, flags)
            binds++
            return true
        }
        override fun unbindService(connection: ServiceConnection) = Unit
    }

    @Test fun declinedBeginStillSuppressesButtonClickButDoesNotCancelUnownedSample() {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        try {
            val activity = controller.get()
            val root = FrameLayout(activity)
            activity.setContentView(root)
            controller.visible().windowFocusChanged(true)
            val context = PendingSampler(activity)
            val owner = NativeSettingsOwner(context, root, activity.lifecycle, activity.lifecycleScope, true,
                isPanelActive = { true }, onThemePreview = {}, releaseInputFocus = {},
                launchDirectory = { error("Unexpected picker") }, onBack = {})
            val screen = settingsTestScreen(activity, owner)
            try {
                val snapshot = SettingsSnapshot(sampleRate = 48_000,
                    silenceGate = encodeSilenceGate(SilenceGateConfig(enabled = true)))
                val values = resolveNativeSettingsRestoredDraft(SettingsUiDraft.normalized(snapshot), listOf(InputRouteMode.AUTO))
                val hydration = runBlocking {
                    owner.draft.hydrate(readDurable = { SettingsDraftBaseline(values, null) }, restoreFields = { it })
                }
                assertEquals(SettingsDraftHydrationResult.APPLIED, hydration)
                val id = "calibration.press"
                fun published() = screen.page().items.single { it.id == id }
                val events = mutableListOf<String>()
                val button = NativeCalibrationPressButton(activity, ReverbCalibrationFaceIds.press) { event ->
                    events += event
                    screen.action(id, event)
                }
                var clicks = 0
                button.setOnClickListener { clicks++ }
                root.addView(button, 160, 72)
                button.layout(0, 0, 160, 72)
                assertTrue(button.isAttachedToWindow && button.hasWindowFocus())
                fun send(action: Int, down: Long, elapsed: Long = 0) {
                    val event = MotionEvent.obtain(down, down + elapsed, action, 20f, 20f, 0)
                    try { assertTrue("The button must consume the pointer event", button.dispatchTouchEvent(event)) }
                    finally { event.recycle() }
                }

                for (cancelPointer in listOf(false, true)) {
                    val idle = published()
                    assertEquals("idle", idle.value)
                    assertTrue(idle.enabled)
                    button.bind(idle)
                    val bindsBefore = context.binds
                    assertTrue(owner.beginHeldCalibration())
                    val other = requireNotNull(owner.calibration.heldSampleId)
                    // The screen and its attached button still expose the previously published idle action.
                    assertEquals(activity.getString(R.string.silence_calibrate), button.text.toString())
                    events.clear()
                    val down = SystemClock.uptimeMillis()
                    send(MotionEvent.ACTION_DOWN, down)
                    assertEquals(listOf("down"), events)
                    assertEquals(other, owner.calibration.heldSampleId)
                    button.bind(published())
                    if (cancelPointer) send(MotionEvent.ACTION_CANCEL, down, 16)
                    send(MotionEvent.ACTION_UP, down, 32)
                    assertEquals(0, clicks)
                    assertFalse("UP must not dispatch a fallback click", "click" in events)
                    assertEquals("The other sample must remain held", other, owner.calibration.heldSampleId)
                    assertEquals(bindsBefore + 1, context.binds)
                    owner.calibration.cancel()
                }

                // Prove this same publication path accepts a fresh gesture once the other owner releases.
                button.bind(published())
                val down = SystemClock.uptimeMillis()
                send(MotionEvent.ACTION_DOWN, down)
                val own = requireNotNull(owner.calibration.heldSampleId)
                button.bind(published())
                send(MotionEvent.ACTION_UP, down, 32)
                assertEquals(own, owner.calibration.sampleId)
                assertNull(owner.calibration.heldSampleId)
                assertEquals(0, clicks)
            } finally { screen.close() }
        } finally { controller.pause().stop().destroy() }
    }
}
