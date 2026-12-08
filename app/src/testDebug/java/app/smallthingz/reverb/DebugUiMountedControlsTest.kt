package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import android.animation.ValueAnimator
import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import androidx.activity.ComponentDialog
import androidx.lifecycle.lifecycleScope
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowViewRootImpl
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = ReverbApplication::class,
    shadows = [SettingsPublicationEnvironmentShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class DebugUiMountedControlsTest {
    @Test fun hiddenHomeGearRetiresItsObservationAndRestoredGearReceivesAccessibleClick() =
        withMountedHome { activity, controls ->
            val settings = DebugUiControl.SETTINGS
            val gear = checkNotNull(activity.window.decorView.findViewWithTag<Button>(settings.nativeId))
            val ancestor = gear.parent as View
            val exposure = ancestor.importantForAccessibility
            val delegate = gear.accessibilityDelegate
            val clicks = ClickCounter(delegate)
            gear.accessibilityDelegate = clicks
            try {
                val home = controls.snapshot()
                assertEquals(DebugUiStatus.READY, home.statusOf(settings))
                ancestor.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                assertTrue(gear.isAttachedToWindow && gear.isShown && gear.isEnabled && gear.isLaidOut)
                val stale = controls.command(settings, home)
                assertEquals(DebugUiStatus.STALE_OBSERVATION, stale.status)
                val hidden = stale.snapshot
                assertNotEquals(home.generation, hidden.generation)
                assertEquals(DebugUiStatus.SURFACE_BLOCKED, hidden.statusOf(settings))
                assertEquals(DebugUiStatus.SURFACE_BLOCKED, controls.command(settings, hidden).status)
                assertEquals("home", activity.nativeScreenRoute())
                assertEquals(0, clicks.count)

                ancestor.importantForAccessibility = exposure
                val restored = controls.snapshot()
                assertEquals(DebugUiStatus.READY, restored.statusOf(settings))
                assertEquals(DebugUiStatus.STALE_OBSERVATION, controls.command(settings, hidden).status)
                assertEquals(DebugUiStatus.STALE_OBSERVATION, controls.command(settings, home).status)
                assertEquals(0, clicks.count)
                val opened = controls.command(settings, restored)
                assertEquals(DebugUiStatus.DISPATCHED, opened.status)
                assertEquals(1, clicks.count)
                assertEquals("settings", opened.snapshot.route)
            } finally {
                ancestor.importantForAccessibility = exposure
                gear.accessibilityDelegate = delegate
            }
        }

    @Test fun openingReportsSettingsAndRefusesSameTurnBackUntilTheMountedWindowSettles() =
        withMountedHome { activity, controls ->
            val back = DebugUiControl.BACK
            val opened = controls.command(DebugUiControl.SETTINGS, controls.snapshot())
            assertEquals(DebugUiStatus.DISPATCHED, opened.status)
            val pending = opened.snapshot
            assertEquals("settings", pending.route)
            assertTrue(opened.toJson().getJSONObject("navigation").getBoolean("settings"))
            assertTrue("Expected pending Settings layout or motion, got $pending",
                pending.status == DebugUiStatus.MOVING || pending.status == DebugUiStatus.NOT_LAID_OUT)
            assertEquals(pending.status, pending.statusOf(back))
            assertFalse(pending.controls.any { it.status == DebugUiStatus.READY })

            // No main-loop or frame advancement between the two debug commands.
            val refused = controls.command(back, pending)
            assertEquals(pending.status, refused.status)
            assertEquals("settings", refused.snapshot.route)

            val settled = controls.awaitReady("settings", back)
            assertEquals("settings", activity.nativeScreenRoute())
            val backButton = checkNotNull(activity.window.decorView.findViewWithTag<Button>(back.nativeId))
            assertTrue(backButton.isAttachedToWindow && backButton.isShown && backButton.isLaidOut)
            assertEquals(DebugUiStatus.DISPATCHED, controls.command(back, settled).status)
            controls.awaitReady("home", DebugUiControl.SETTINGS)
            assertEquals("home", activity.nativeScreenRoute())
        }

    @Test fun debugBackClicksTheFocusedAboutDialogHandleAndReturnsHome() =
        withMountedHome { activity, controls ->
            val homeDecor = activity.window.decorView
            val brand = checkNotNull(homeDecor.findViewWithTag<Button>("nav:about"))
            assertTrue(brand.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            val dialog = requireNotNull(ShadowDialog.getLatestDialog() as? ComponentDialog)
            assertTrue(dialog.isShowing)
            val dialogDecor = requireNotNull(dialog.window).decorView
            val handle = requireNotNull(dialog.findViewById<View>(R.id.about_handle))
            assertNotSame(homeDecor, dialogDecor)
            assertSame(dialogDecor, handle.rootView)

            val main = shadowOf(Looper.getMainLooper())
            main.idleFor(Duration.ofMillis(16))
            homeDecor.deliverWindowFocus(false)
            dialogDecor.deliverWindowFocus(true)
            val back = DebugUiControl.BACK
            val previous = handle.accessibilityDelegate
            val clicks = ClickCounter(previous)
            handle.accessibilityDelegate = clicks
            try {
                val about = controls.awaitReady("about", back)
                assertTrue(handle.hasWindowFocus() && handle.isShown && handle.isLaidOut)
                assertFalse(homeDecor.hasWindowFocus())
                assertEquals(listOf(back.id), about.controls.filter { it.status == DebugUiStatus.READY }.map { it.id })
                assertEquals(DebugUiStatus.DISPATCHED, controls.command(back, about).status)
                assertEquals(1, clicks.count)
                main.idle()
                assertFalse(dialog.isShowing)
            } finally {
                handle.accessibilityDelegate = previous
            }

            homeDecor.deliverWindowFocus(true)
            controls.awaitReady("home", DebugUiControl.SETTINGS)
            assertEquals("home", activity.nativeScreenRoute())
        }

    @Test fun partialSetupFailureUnregistersBeforeNextBoundsHost() {
        checkPartialStartupFailure(afterAttachment = false) { _, controls, ready ->
            val result = dispatchDebugUiCommand(controls, Intent(DebugUiCommandReceiver.SNAPSHOT))
            assertEquals(DebugUiStatus.READY, result.status)
            assertEquals(ready, result.snapshot)
            assertEquals(DebugUiStatus.READY, result.snapshot.statusOf(DebugUiControl.SETTINGS))
        }
    }

    @Test fun partialSetupFailureReleasesOwnersBeforeAnotherRealHostRuns() {
        checkPartialStartupFailure(afterAttachment = true) { activity, controls, ready ->
            val result = controls.command(DebugUiControl.SETTINGS, ready)
            assertEquals(DebugUiStatus.DISPATCHED, result.status)
            assertEquals("settings", result.snapshot.route)
            controls.awaitReady("settings", DebugUiControl.BACK)
            assertEquals("settings", activity.nativeScreenRoute())
        }
    }

    private fun checkPartialStartupFailure(
        afterAttachment: Boolean,
        exerciseNext: (MainActivity, DebugUiControls, DebugUiSnapshot) -> Unit,
    ) {
        val registry = DebugUiActivities()
        val retiredControls = DebugUiControls(registry)
        val failure = IllegalStateException("Injected debug host setup failure")
        lateinit var retired: MountedHome
        lateinit var root: View
        lateinit var work: Job
        fun inject(host: MountedHome) {
            retired = host
            assertSame(host.activity, registry.current)
            assertTrue(registry.resumed)
            root = checkNotNull(host.activity.nativeNavigationObservation()?.second)
            if (afterAttachment) {
                assertTrue(root.isAttachedToWindow)
                if (root.hasWindowFocus()) host.controller.windowFocusChanged(false)
                assertFalse(root.hasWindowFocus())
            }
            work = checkNotNull(host.activity.lifecycleScope.coroutineContext[Job])
            assertTrue(work.isActive)
            throw failure
        }

        val thrown = assertThrows(IllegalStateException::class.java) {
            withMountedHome(registry,
                afterResume = { if (!afterAttachment) inject(it) },
                beforeFocus = { if (afterAttachment) inject(it) },
            ) { _, _ -> error("Failed startup entered the test body") }
        }
        assertSame(failure, thrown)
        assertTrue(thrown.suppressed.isEmpty())
        val main = shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!work.isCompleted && System.nanoTime() < deadline) main.idleFor(Duration.ofMillis(16))

        fun assertRetired() {
            assertTrue(retired.activity.isDestroyed)
            assertTrue(work.isCancelled && work.isCompleted)
            assertFalse(root.isAttachedToWindow)
            assertNull(retired.activity.nativeNavigationObservation())
            assertFalse(registry.resumed)
            assertNull(registry.current)
            val snapshot = dispatchDebugUiCommand(retiredControls, Intent(DebugUiCommandReceiver.SNAPSHOT))
            assertEquals(DebugUiStatus.NO_ACTIVITY, snapshot.status)
            assertNull(snapshot.snapshot.generation)
        }
        assertRetired()
        retired.close()
        val next = DebugUiActivities()
        withMountedHome(next) { activity, controls ->
            assertNotSame(retired.activity, activity)
            assertSame(activity, next.current)
            assertTrue(next.resumed)
            assertRetired() // A leaked lifecycle registration would now hold the successor.
            val ready = controls.awaitReady("home", DebugUiControl.SETTINGS)
            exerciseNext(activity, controls, ready)
            assertRetired()
        }
        assertRetired()
        assertNull(next.current)
        assertFalse(next.resumed)
    }

    // Robolectric's separate dialog window can require the framework focus callback after show().
    private fun View.deliverWindowFocus(focused: Boolean) {
        if (hasWindowFocus() == focused) return
        val root = ReflectionHelpers.callInstanceMethod<Any>(this, "getViewRootImpl")
        Shadow.extract<ShadowViewRootImpl>(root).callWindowFocusChanged(focused)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private class ClickCounter(private val previous: View.AccessibilityDelegate?) : View.AccessibilityDelegate() {
        var count = 0
            private set

        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            if (previous == null) super.onInitializeAccessibilityNodeInfo(host, info)
            else previous.onInitializeAccessibilityNodeInfo(host, info)
        }

        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
            if (action == AccessibilityNodeInfo.ACTION_CLICK) count++
            return previous?.performAccessibilityAction(host, action, args)
                ?: super.performAccessibilityAction(host, action, args)
        }
    }

    private fun DebugUiControls.command(control: DebugUiControl, observed: DebugUiSnapshot): DebugUiResult =
        dispatchDebugUiCommand(this, Intent(DebugUiCommandReceiver.ACTIVATE)
            .putExtra(DebugUiCommandReceiver.CONTROL_ID, control.id)
            .putExtra(DebugUiCommandReceiver.GENERATION, checkNotNull(observed.generation)))

    private fun DebugUiSnapshot.statusOf(control: DebugUiControl) = controls.single { it.id == control.id }.status

    private fun DebugUiControls.awaitReady(route: String, control: DebugUiControl): DebugUiSnapshot {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        val main = shadowOf(Looper.getMainLooper())
        var state = snapshot()
        while (state.route != route || state.statusOf(control) != DebugUiStatus.READY) {
            check(System.nanoTime() < deadline) { "Timed out waiting for ${control.id} on $route: $state" }
            main.idleFor(Duration.ofMillis(16))
            state = snapshot()
        }
        return state
    }

    private class MountedHome(private val app: Application, private val registry: DebugUiActivities?) : AutoCloseable {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity: MainActivity get() = controller.get()
        private var closed = false

        init {
            if (registry != null) app.registerActivityLifecycleCallbacks(registry)
        }

        override fun close() {
            if (closed) return
            closed = true
            val failure = closePreservingPrimaryFailure(null) { controller.close() }
            closePreservingPrimaryFailure(failure) {
                if (registry != null) app.unregisterActivityLifecycleCallbacks(registry)
            }?.let { throw it }
        }
    }

    private fun withMountedHome(
        registry: DebugUiActivities? = null,
        afterResume: (MountedHome) -> Unit = {},
        beforeFocus: (MountedHome) -> Unit = {},
        test: (MainActivity, DebugUiControls) -> Unit,
    ) {
        val app: Application = RuntimeEnvironment.getApplication()
        val controls = DebugUiRuntime.controls(app)
        val prefs = getRecorderPreferences(app)
        val onboarding = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val scale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        // Model an absent recorder for the Settings read-only service binding.
        shadowOf(app).declareComponentUnbindable(ComponentName(app, ReverbService::class.java))
        try {
            assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            setScale.invoke(null, 1f)
            MountedHome(app, registry).use { host ->
                val controller = host.controller
                // The two fault points split Robolectric's ordinary SDK 35 setup sequence.
                controller.create().start().postCreate(null).resume()
                afterResume(host)
                controller.visible().topActivityResumed(true)
                beforeFocus(host)
                controller.windowFocusChanged(true)
                controls.awaitReady("home", DebugUiControl.SETTINGS)
                test(controller.get(), controls)
            }
        } finally {
            try { setScale.invoke(null, scale) } finally {
                assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, onboarding).commit())
            }
        }
    }
}
