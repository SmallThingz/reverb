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

    @Test fun backPressCannotFinishAsUndoAfterThePinnedButtonRebinds() = withNativeDropdownDevice {
        val rate = "choice.rate"
        reveal(rate)
        lateinit var back: Button
        lateinit var original: String
        lateinit var changed: String
        var x = 0f
        var y = 0f
        var start = 0L
        fun touch(action: Int) {
            val now = android.os.SystemClock.uptimeMillis()
            if (action == android.view.MotionEvent.ACTION_DOWN) start = now
            val event = android.view.MotionEvent.obtain(start, now, action, x, y, 0)
            try { assertTrue(surface.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        await("Back pinned after revealing the sample-rate row") {
            val viewport = descendants(surface).filterIsInstance<ScrollView>().first()
            val nav = surface.findViewWithTag<Button>("nav:back")
            nav != null && nav.hasWindowFocus() && nav.isEnabled && nav.height > 0 &&
                !surface.isLayoutRequested && nav.translationY == viewport.scrollY.toFloat()
        }
        runOnDeviceMain {
            back = requireNotNull(surface.findViewWithTag("nav:back"))
            val pos = IntArray(2).also(back::getLocationOnScreen)
            val origin = IntArray(2).also(surface::getLocationOnScreen)
            x = pos[0] - origin[0] + back.width / 2f
            y = pos[1] - origin[1] + back.height / 2f
            touch(android.view.MotionEvent.ACTION_DOWN)
        }
        await("Physical Back button received and retained DOWN") { back.isPressed }
        runOnDeviceMain {
            val model = requireNotNull(item(rate).dropdown)
            original = model.keys[model.selected]
            changed = model.keys.first { it != original }
            screen.action(rate, changed)
            invalidate()
            assertSame("Discriminate logical owner change, not a detached button",
                back, surface.findViewWithTag<Button>("undo"))
            assertFalse(back.isPressed)
            touch(android.view.MotionEvent.ACTION_UP)
        }
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        runOnDeviceMain {
            fun selected() = requireNotNull(item(rate).dropdown).let { it.keys[it.selected] }
            assertEquals(changed, selected())
            assertTrue(actions.isEmpty())
            assertSame(back, surface.findViewWithTag<Button>("undo"))
            touch(android.view.MotionEvent.ACTION_DOWN)
            touch(android.view.MotionEvent.ACTION_UP)
        }
        await("Fresh touch dispatched exactly Undo and restored the clean rate") {
            actions.map { it.first } == listOf("undo") &&
                item(rate).dropdown?.let { it.keys[it.selected] } == original &&
                surface.findViewWithTag<Button>("nav:back") != null
        }
    }
}
