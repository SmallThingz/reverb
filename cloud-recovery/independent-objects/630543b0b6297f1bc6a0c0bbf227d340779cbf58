package app.smallthingz.reverb

import android.app.Application
import android.os.Looper
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.widget.Button
import android.widget.CheckedTextView
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.core.view.descendants
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeRadioRebindWindowTest {
    @Test fun settingsRetainsIndependentToggleIdsAcrossRepeatedPresentation() =
        checkRebind("settings", "nav:back", "quick.save", "restart.auto")

    @Test fun incidentsRetainsOccurrenceToggleIdsAcrossRepeatedPresentation() =
        checkRebind("incidents", "back", "row.first", "row.second")

    private fun checkRebind(route: String, backId: String, firstId: String, secondId: String) {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
        try {
            val activity = controller.get()
            val host = FrameLayout(activity)
            val outer = FrameLayout(activity)
            outer.addView(host, FrameLayout.LayoutParams(320, MATCH_PARENT))
            activity.setContentView(outer)
            val clicks = mutableListOf<String>()
            NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { id, _ -> clicks.add(id) }.use { window ->
                val first = NativeItem(firstId, "First", kind = "toggle", checked = true)
                val second = NativeItem(secondId, "Second", kind = "toggle", checked = true)
                val back = NativeItem(backId, "Back")
                val page = NativePage(route, listOf(back, first, second))
                window.setStarted(true)
                window.present(route, page)
                fun radios() = host.descendants.filterIsInstance<CheckedTextView>().toList()
                awaitLayout { radios().size == 2 && radios().all { it.isAttachedToWindow && it.width > 0 } }
                val (one, two) = radios()
                val header = requireNotNull(host.findViewWithTag<Button>(backId))
                assertTrue(one.isChecked && two.isChecked)

                // Present the identical model again. A real viewport resize forces the retained JNI bind
                // even when present() can skip an equal publication.
                val oldWidth = one.width
                window.present(route, page)
                host.layoutParams = FrameLayout.LayoutParams(256, MATCH_PARENT)
                awaitLayout { host.width == 256 && one.width in 1 until oldWidth }
                assertSame(one, host.findViewWithTag<CheckedTextView>(firstId))
                assertSame(two, host.findViewWithTag<CheckedTextView>(secondId))
                assertSame(header, host.findViewWithTag<Button>(backId))

                window.present(route, page.copy(items = listOf(back, first.copy(checked = false), second)))
                assertSame(one, host.findViewWithTag<CheckedTextView>(firstId))
                assertFalse(one.isChecked)
                assertTrue(two.isChecked)
                assertTrue(one.performClick())
                assertEquals(listOf(firstId), clicks)
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun awaitLayout(ready: () -> Boolean) {
        repeat(60) {
            shadowOf(Looper.getMainLooper()).idleFor(17, TimeUnit.MILLISECONDS)
            if (ready()) return
        }
        throw AssertionError("Timed out waiting for the mounted radio layout")
    }
}
