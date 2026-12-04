package app.smallthingz.reverb

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSettingsTopBarWindowTest {
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
    }

    @Test fun publishedActionsFlankTheVisibleTitleAndStayPinnedWhileBodyScrolls() = withNativeDropdownDevice {
        fun title() = descendants(surface).filterIsInstance<TextView>().single {
            it.text.toString() == activity.getString(R.string.settings_title) && it.isAccessibilityHeading
        }
        fun button(label: Int) = descendants(surface).filterIsInstance<Button>().single {
            it.contentDescription?.toString() == activity.getString(label) || it.text.toString() == activity.getString(label)
        }
        fun visible(view: View) = Rect().also { assertTrue(view.getGlobalVisibleRect(it)) }
        await("hydrated Settings toolbar") {
            settingsOwner.state.interactionReady && descendants(surface).filterIsInstance<TextView>().any {
                it.isAccessibilityHeading && it.text.toString() == activity.getString(R.string.settings_title) && it.height > 0
            }
        }
        lateinit var before: List<Rect>
        lateinit var viewport: ScrollView
        runOnDeviceMain {
            val controls = listOf(button(R.string.back), title(), button(R.string.done))
            before = controls.map(::visible)
            val (left, middle, right) = before.sortedBy { it.left }
            assertEquals(before[1], middle)
            assertTrue(left.right <= middle.left && middle.right <= right.left)
            assertTrue(controls.first().isEnabled)
            assertFalse(controls.last().isEnabled)
            viewport = descendants(surface).filterIsInstance<ScrollView>().first()
            viewport.scrollTo(0, viewport.height)
        }
        await("pinned toolbar after actual scroll") {
            viewport.scrollY > 0 && title().translationY == viewport.scrollY.toFloat()
        }
        runOnDeviceMain {
            assertEquals(before, listOf(button(R.string.back), title(), button(R.string.done)).map(::visible))
            screen.page()
            screen.action("quick.save", "")
            invalidate()
        }
        await("Undo and Done after a draft edit") { button(R.string.done).isEnabled }
        runOnDeviceMain {
            assertEquals(before, listOf(button(R.string.undo), title(), button(R.string.done)).map(::visible))
        }
    }
}
