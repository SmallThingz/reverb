package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeWindowInsetsFrame

import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.animation.ValueAnimator
import android.app.Application
import android.os.Bundle
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeActivityRepeatedBackTest {
    @Test fun secondHardwareBackWaitsForTheRealHomeCloseToSettle() {
        val app: Application = RuntimeEnvironment.getApplication()
        val prefs = getRecorderPreferences(app)
        val previousOnboarding = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val previousScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            setScale.invoke(null, 1f)
            val controller = Robolectric.buildActivity(MainActivity::class.java)
            val activity = controller.get()
            val dispatcher = activity.onBackPressedDispatcher
            var exits = 0
            // Register before onCreate, below MainActivity's callback. Count delegation even
            // when the host SDK models default root Back by moving the task to the background.
            val exitObserver = object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    exits++
                    isEnabled = false
                    try { dispatcher.onBackPressed() } finally { isEnabled = true }
                }
            }
            dispatcher.addCallback(exitObserver)
            val saved = Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home", "incidents")) }
            controller.create(saved).start().resume()
            try {
                // Keep JNI painting headless. The real Activity, route owners, motion host,
                // frame publication, lifecycle callbacks and Back dispatcher all stay active.
                field<NativeReverbWindow>(activity, "renderer").setStarted(false)
                field<NativeWindowInsetsFrame>(activity, "insetHost").setMaterialTheme(null)
                controller.visible().windowFocusChanged(true)
                val frame = field<Runnable>(activity, "renderFrame")
                frame.run()
                val motion = field<NativeScreenMotion>(activity, "motion")
                motion.preview = { android.graphics.Picture() }
                val routes = field<NativeRouteStack>(activity, "routes")
                assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)
                assertTrue(motion.hasWindowFocus() && motion.width > 0 && motion.height > 0)
                assertEquals(listOf("home", "incidents"), routes.snapshot())
                assertEquals("incidents", activity.nativeScreenRoute())

                val outgoing = field<Map<String, NativeScreen<NativePage>>>(activity, "owners").getValue("incidents")
                dispatcher.onBackPressed()
                assertTrue(motion.closingToHome)
                assertEquals(listOf("home", "incidents"), routes.snapshot())
                frame.run()
                val close = field<ValueAnimator>(motion, "animator")
                assertEquals(220L, close.duration)
                close.pause()
                close.setCurrentFraction(.5f)
                assertTrue(motion.closingToHome)
                assertFalse(activity.isFinishing)
                assertEquals(0, exits)

                dispatcher.onBackPressed()
                assertEquals("Repeated Back escaped the active closing animation", 0, exits)
                assertFalse(activity.isFinishing)
                assertEquals(listOf("home", "incidents"), routes.snapshot())
                assertSame(outgoing, field<Map<String, NativeScreen<NativePage>>>(activity, "owners")["incidents"])
                assertTrue(motion.closingToHome)
                assertSame(close, field<ValueAnimator>(motion, "animator"))

                close.end()
                assertFalse(motion.moving)
                assertEquals(listOf("home"), routes.snapshot())
                assertFalse(field<Map<String, NativeScreen<NativePage>>>(activity, "owners").containsKey("incidents"))
                assertEquals("home", activity.nativeScreenRoute())
                dispatcher.onBackPressed()
                assertEquals("Settled Home must delegate root Back exactly once", 1, exits)
            } finally {
                exitObserver.remove()
                controller.pause().stop().destroy()
            }
        } finally {
            try { setScale.invoke(null, previousScale) } finally {
                assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, previousOnboarding).commit())
            }
        }
    }

    private inline fun <reified T> field(owner: Any, name: String): T =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner) as T
}
