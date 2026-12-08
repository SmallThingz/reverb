package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerHost

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerViewport
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedDispatcher
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeActivityOnboardingBackDispatchTest {
    private fun await(label: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 5000
        do {
            var ready = false
            runOnDeviceMain { ready = condition() }
            if (ready) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail(label)
    }

    @Test fun mountedGestureCancelsRetiresAndCommitsBeforeSystemExitAtPageZero() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = getRecorderPreferences(app)
        val pending = isOnboardingPending(app)
        val saved = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        try {
            if (!pending) assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, false).commit())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var activity: MainActivity
                lateinit var root: View
                lateinit var dispatcher: OnBackPressedDispatcher
                scenario.onActivity {
                    activity = it
                    root = it.window.decorView
                    dispatcher = it.onBackPressedDispatcher
                }
                fun pager() = root.findViewWithTag<NativeOnboardingPagerViewport>("onboarding.pager")
                fun next() = root.findViewWithTag<View>("next")
                fun event(progress: Float, edge: Int) = BackEventCompat(0f, 0f, progress, edge)
                val left = BackEventCompat.EDGE_LEFT
                val right = BackEventCompat.EDGE_RIGHT
                await("Initial onboarding window") {
                    activity.hasWindowFocus() && pager()?.settledPage == 0 && next()?.isEnabled == true
                }
                runOnDeviceMain { assertTrue(requireNotNull(next()).performClick()) }
                await("First Next reached the buffers page") {
                    pager()?.settledPage == 1 && pager()?.admitsActions == true &&
                        root.findViewWithTag<View>("back")?.isEnabled == true
                }

                runOnDeviceMain {
                    val viewport = requireNotNull(pager())
                    val prior = viewport.getChildAt(0)
                    val source = viewport.getChildAt(1)
                    dispatcher.dispatchOnBackStarted(event(0f, left))
                    dispatcher.dispatchOnBackProgressed(event(.4f, left))
                    assertEquals(viewport.width * .4f, source.translationX, .001f)
                    assertSame(viewport, prior.parent)
                    assertEquals(.982f, prior.scaleX, .00001f)
                    dispatcher.dispatchOnBackCancelled()
                    assertEquals(1, viewport.settledPage)
                    assertEquals(1f, prior.scaleX, 0f)
                    assertEquals(0f, source.translationX, 0f)

                    dispatcher.dispatchOnBackStarted(event(0f, right))
                    dispatcher.dispatchOnBackProgressed(event(.6f, right))
                    assertEquals(-viewport.width * .6f, source.translationX, .001f)
                    val host = viewport.parent as NativeOnboardingPagerHost<*, *>
                    val parent = host.parent as ViewGroup
                    val index = parent.indexOfChild(host)
                    val params = host.layoutParams
                    parent.removeView(host)
                    parent.addView(host, index, params)
                    dispatcher.onBackPressed() // The late invoke must consume the retired gesture.
                    assertFalse(activity.isFinishing)
                    assertEquals(1, viewport.settledPage)
                    assertEquals(1f, prior.scaleX, 0f)
                }
                await("Reattached buffers page") {
                    pager()?.let { it.settledPage == 1 && it.admitsActions && !it.isLayoutRequested } == true
                }
                runOnDeviceMain {
                    val viewport = requireNotNull(pager())
                    dispatcher.dispatchOnBackStarted(event(0f, right))
                    dispatcher.dispatchOnBackProgressed(event(1f, right))
                    assertEquals(-viewport.width.toFloat(), viewport.getChildAt(1).translationX, .001f)
                    dispatcher.onBackPressed()
                    assertEquals(0, viewport.settledPage)
                    assertFalse(activity.isFinishing)
                }
                await("Permissions page ready for a fresh system Back") {
                    pager()?.settledPage == 0 && pager()?.admitsActions == true && next()?.isEnabled == true
                }
                runOnDeviceMain {
                    dispatcher.dispatchOnBackStarted(event(0f, left))
                    dispatcher.dispatchOnBackProgressed(event(.7f, left))
                    assertEquals(0f, requireNotNull(pager()).getChildAt(0).translationX, 0f)
                    dispatcher.onBackPressed()
                }
                await("System Back left onboarding at its root") {
                    activity.isFinishing || !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                }
            }
        } finally {
            if (!pending) assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, saved).commit())
        }
    }
}
