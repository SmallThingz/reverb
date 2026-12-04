package app.smallthingz.reverb

import android.animation.ValueAnimator
import android.app.Application
import android.os.Bundle
import android.view.View
import android.widget.FrameLayout
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import org.junit.Assert.*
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
class NativeActivityRangeBackDispatchTest {
    @Test fun failedStartAndBlurConsumeTrackedInvocationBeforeFreshHardwareBack() {
        val app: Application = RuntimeEnvironment.getApplication()
        val prefs = getRecorderPreferences(app)
        val previous = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val scale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            setScale.invoke(null, 0f)
            val controller = Robolectric.buildActivity(MainActivity::class.java)
            val activity = controller.get()
            val dispatcher = activity.onBackPressedDispatcher
            var delegated = 0
            dispatcher.addCallback(object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { delegated++ }
            })
            val saved = Bundle().apply { putStringArrayList(NATIVE_ROUTES, arrayListOf("home")) }
            controller.create(saved).start().resume()
            try {
                fun field(name: String) = MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }
                (field("renderer").get(activity) as NativeReverbWindow).setStarted(false)
                (field("insetHost").get(activity) as NativeWindowInsetsFrame).setMaterialTheme(null)
                controller.visible().windowFocusChanged(true)
                (field("renderFrame").get(activity) as Runnable).run()
                val host = field("root").get(activity) as FrameLayout
                fun waveform() = View(activity).also {
                    host.addView(it, FrameLayout.LayoutParams(120, 60))
                    it.layout(0, 0, 120, 60)
                }
                val a = waveform()
                val b = waveform()
                val events = mutableListOf<String>()
                val source = NativeHomeRangeSource(30f, 40f, 10f, host.windowToken)
                var mounted: Pair<String, View>? = "A" to a
                // Substitute only the renderer/recorder boundary. Activity owns the registered callback.
                val range = NativeHomeRangeBack(host, { mounted }, { id ->
                    events += "begin $id"
                    source.takeUnless { id == "A" }
                }, { events += "cancel $it" }, { id ->
                    events += "commit $id"
                    mounted = null
                    true
                })
                field("homeRangeBack").set(activity, range)
                val start = BackEventCompat(0f, 0f, 0f, BackEventCompat.EDGE_LEFT)
                dispatcher.dispatchOnBackStarted(start)
                mounted = "B" to b
                dispatcher.dispatchOnBackProgressed(BackEventCompat(0f, 0f, .8f, BackEventCompat.EDGE_LEFT))
                dispatcher.onBackPressed()
                assertEquals(listOf("begin A", "cancel A"), events)
                assertEquals(0, delegated)

                dispatcher.dispatchOnBackStarted(start)
                dispatcher.dispatchOnBackCancelled()
                assertEquals(listOf("begin B", "cancel B"), events.takeLast(2))
                dispatcher.dispatchOnBackStarted(start)
                controller.windowFocusChanged(false)
                controller.windowFocusChanged(true)
                val afterBlur = events.toList()
                assertEquals(listOf("begin B", "cancel B"), afterBlur.takeLast(2))
                dispatcher.onBackPressed()
                assertEquals(afterBlur, events)
                assertEquals(0, delegated)

                dispatcher.onBackPressed()
                assertEquals(afterBlur + listOf("begin B", "commit B"), events)
                assertEquals(0, delegated)
                assertFalse(activity.isFinishing)
            } finally { controller.pause().stop().destroy() }
        } finally {
            try { setScale.invoke(null, scale) } finally {
                assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, previous).commit())
            }
        }
    }
}
