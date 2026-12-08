package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter

import android.Manifest.permission.RECORD_AUDIO
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import app.smallthingz.reverb.ReverbService.BufferSlot
import app.smallthingz.reverb.nativeui.CatalogApplicationShadow
import app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ReverbApplication::class, shadows = [CatalogApplicationShadow::class, ServiceStateOsShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbApplication"])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeHomeDisabledBufferSettingsTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun await(label: String, ready: () -> Boolean) {
        repeat(200) {
            if (ready()) return
            shadowOf(Looper.getMainLooper()).idleFor(16, TimeUnit.MILLISECONDS)
        }
        assertTrue(label, ready())
    }

    private fun commandCount(recorder: ReverbService): Long = ReflectionHelpers.getField(recorder, "nextCaptureTap")

    private fun withHome(slot: BufferSlot,
                         exercise: (ActivityController<MainActivity>, ReverbService, NativeMeasuredBlob) -> Unit) {
        withHomeCaptureStores(temporary.newFolder()) { recorder, _ ->
            val app: Application = RuntimeEnvironment.getApplication()
            val application = shadowOf(app)
            val granted = app.checkSelfPermission(RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val intent = Intent(app, ReverbService::class.java)
            val preferences = getRecorderPreferences(app)
            val onboarding = preferences.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
            val events = AppFeedbackCenter.events.value.map { it.id }.toSet()
            ReflectionHelpers.setField(recorder, "oneShotBufferEnabled", slot != BufferSlot.ONE_SHOT)
            ReflectionHelpers.setField(recorder, "loopingBufferEnabled", slot != BufferSlot.LOOPING)
            application.setComponentNameAndServiceForBindServiceForIntent(intent,
                ComponentName(app, ReverbService::class.java), recorder.onBind(intent))
            try {
                application.grantPermissions(RECORD_AUDIO)
                assertTrue(preferences.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
                val controller = Robolectric.buildActivity(MainActivity::class.java)
                try {
                    val saved = Bundle().apply {
                        putStringArrayList(NATIVE_ROUTES, arrayListOf("home"))
                        putBundle(NATIVE_SCREEN_STATES, Bundle().apply {
                            putBundle("home", Bundle().apply { putByte("buffer", slot.storageCode) })
                            putBundle("settings", Bundle().apply { putIntArray("settings_position", intArrayOf(4, 71)) })
                        })
                    }
                    controller.create(saved).start().resume().visible().windowFocusChanged(true)
                    val activity = controller.get()
                    val binding = ReflectionHelpers.callInstanceMethod<NativeBlobBinding>(activity, "getBlobBinding")
                    val capture = if (slot == BufferSlot.ONE_SHOT) "home.capture.one" else "home.capture.loop"
                    val off = activity.getString(R.string.buffer_disabled)
                    val settings = activity.getString(R.string.open_settings)
                    fun mounted() = ReflectionHelpers.getField<NativeMeasuredBlob?>(binding, "view")
                    await("Published disabled $capture on its measured Home face") {
                        val page = activity.nativeScreenPage()
                        page?.items?.any { it.id == capture && it.enabled && it.value == settings } == true &&
                            page.items.any { it.id == "home.primary" && it.label == off } &&
                            mounted()?.let { it.isAttachedToWindow && it.isShown && it.hasWindowFocus() &&
                                it.windowVisibility == View.VISIBLE && it.width > 0 && it.height > 0 } == true
                    }
                    val blob = requireNotNull(mounted())
                    assertSame(activity.window.decorView, blob.rootView)
                    assertEquals(slot, binding.renderedBuffer)
                    assertTrue(blob.isFocusable && blob.isClickable)
                    assertTrue(blob.createAccessibilityNodeInfo().actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                    assertEquals("$off, $settings", blob.contentDescription.toString())
                    exercise(controller, recorder, blob)
                } finally {
                    controller.close()
                }
            } finally {
                application.setComponentNameAndServiceForBindServiceForIntent(intent, null, null)
                if (!granted) application.denyPermissions(RECORD_AUDIO)
                assertTrue(preferences.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, onboarding).commit())
                AppFeedbackCenter.events.value.filter { it.id !in events }.forEach { AppFeedbackCenter.acknowledge(it.id) }
            }
        }
    }

    private fun verifyTarget(slot: BufferSlot) = runBlocking {
        processSettingsCommitBarrier.runAcceptedSave {
            withHome(slot) { controller, recorder, blob ->
                val activity = controller.get()
                val before = commandCount(recorder)
                if (slot == BufferSlot.ONE_SHOT) {
                    val label = requireNotNull(activity.window.decorView.findViewWithTag<TextView>("home.primary"))
                    assertEquals(activity.getString(R.string.buffer_disabled), label.text.toString())
                    assertTrue(label.isShown && label.width > 0 && label.height > 0)
                    assertFalse(label.isClickable)
                    val location = IntArray(2)
                    label.getLocationInWindow(location)
                    val x = location[0] + label.width * .5f
                    val y = location[1] + label.height * .5f
                    blob.getLocationInWindow(location)
                    assertTrue(x >= location[0] && x < location[0] + blob.width)
                    assertTrue(y >= location[1] && y < location[1] + blob.height)
                    val down = SystemClock.uptimeMillis()
                    for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
                        try { assertTrue(activity.dispatchTouchEvent(event)) } finally { event.recycle() }
                    }
                } else {
                    assertTrue(blob.requestFocusFromTouch())
                    assertSame(blob, activity.currentFocus)
                    for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                        assertTrue(activity.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_DPAD_CENTER)))
                    }
                }
                await("Settled Settings launched from $slot") { activity.nativeScreenRoute() == "settings" }
                assertFalse(requireNotNull(activity.nativeScreenPage()).editorsReady)
                assertFalse(blob.isAttachedToWindow)
                assertFalse(blob.performClick())
                val saved = Bundle()
                controller.pause().saveInstanceState(saved)
                assertEquals(listOf("home", "settings"), saved.getStringArrayList(NATIVE_ROUTES))
                val settings = requireNotNull(saved.getBundle(NATIVE_SCREEN_STATES)?.getBundle("settings"))
                assertEquals(slot.storageCode.toInt(), settings.getInt("buffer_target", -1))
                assertArrayEquals(intArrayOf(4, 71), settings.getIntArray("settings_position"))
                assertEquals(before, commandCount(recorder))
            }
        }
    }

    @Test fun tappingTheRenderedOffReadoutOpensSettingsWithTheOneShotRetentionTarget() = verifyTarget(BufferSlot.ONE_SHOT)

    @Test fun disabledLoopingKeyboardClickOpensSettingsWithItsRetentionTarget() = verifyTarget(BufferSlot.LOOPING)

    @Test fun configurationLossAfterPresentationKeepsReviewOnHomeAndUsesRecorderRetryAdmission() =
        withHome(BufferSlot.ONE_SHOT) { controller, recorder, blob ->
            val activity = controller.get()
            val before = commandCount(recorder)
            ReflectionHelpers.setField(recorder, "captureStoresReady", false)
            ReflectionHelpers.setField(recorder, "captureInitializationPending", false)
            ReflectionHelpers.setField(recorder, "captureStoresAdmitted", true)
            ReflectionHelpers.setField(recorder, "persistenceFailureBlocked", false)
            assertTrue(recorder.isCaptureConfigurationUnavailable())
            assertFalse(recorder.canRetryCaptureConfiguration())
            // The last rendered hint still offers Settings. Recheck the actual service at activation.
            assertTrue(blob.performClick())
            assertEquals("home", activity.nativeScreenRoute())
            assertEquals(before, commandCount(recorder))
            await("Configuration review on the same buffer") {
                activity.nativeScreenPage()?.items?.any { it.id == "home.capture.one" && it.enabled &&
                    it.value == activity.getString(R.string.background_review) } == true
            }
            ReflectionHelpers.setField(recorder, "persistenceFailureBlocked", true)
            assertTrue(recorder.canRetryCaptureConfiguration())
            // Observe real request admission without starting capture IO in this UI test.
            val handler = ReflectionHelpers.getField<Handler>(recorder, "audioHandler")
            ReflectionHelpers.setField(recorder, "audioHandler", object : Handler(Looper.getMainLooper()) {
                override fun sendMessageAtTime(msg: Message, uptimeMillis: Long) = false
            })
            try {
                assertTrue(blob.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(before + 1, commandCount(recorder))
                assertEquals("home", activity.nativeScreenRoute())
            } finally {
                ReflectionHelpers.setField(recorder, "audioHandler", handler)
            }
        }
}
