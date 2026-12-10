package app.smallthingz.reverb

import android.app.Application
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RangeViewSlotsTest {
    private val slotId = "test.range.slot"
    private val context get() = RuntimeEnvironment.getApplication()

    @After fun retire() = RangeViewSlots.retire(slotId)

    private fun publish() = View(context).apply {
        tag = slotId
        RangeViewSlots.publish(slotId, this)
    }

    private fun mount(host: FrameLayout) = RangeViewSlots.mount(host, slotId, 9, 6, 40, 12)

    private fun layout(host: FrameLayout) {
        val spec = View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY)
        host.measure(spec, spec)
        host.layout(0, 0, 100, 100)
    }

    @Test fun repeatedMountKeepsTheCanonicalParamsAndDoesNotRequestLayout() {
        val host = FrameLayout(context)
        val view = publish()
        mount(host)
        layout(host)
        val p = view.layoutParams as FrameLayout.LayoutParams
        assertEquals(Gravity.LEFT or Gravity.TOP, p.gravity)
        assertFalse(p.isMarginRelative)
        assertEquals(Rect(9, 6, 49, 18), Rect(view.left, view.top, view.right, view.bottom))
        assertFalse(host.isLayoutRequested)

        mount(host)
        assertSame(view, host.getChildAt(0))
        assertSame(p, view.layoutParams)
        assertFalse(host.isLayoutRequested)
        assertFalse(view.isLayoutRequested)
    }

    @Test fun matchingAbsoluteBoundsDoNotHideStaleRelativeMargins() {
        val host = FrameLayout(context)
        val view = publish()
        mount(host)
        for (explicitZero in listOf(false, true)) {
            val stale = view.layoutParams as FrameLayout.LayoutParams
            if (explicitZero) stale.marginEnd = 0 else stale.marginStart = 17
            assertTrue(stale.isMarginRelative)
            mount(host)
            val fixed = view.layoutParams as FrameLayout.LayoutParams
            assertNotSame(stale, fixed)
            assertFalse(fixed.isMarginRelative)
            assertEquals(Rect(9, 6, 0, 0), Rect(fixed.leftMargin, fixed.topMargin, fixed.rightMargin, fixed.bottomMargin))
            layout(host)
            assertEquals(Rect(9, 6, 49, 18), Rect(view.left, view.top, view.right, view.bottom))
        }
    }

    @Test fun previewCannotStealThePublishedViewAndRetiredIdsCannotRemountIt() {
        val first = FrameLayout(context)
        val preview = FrameLayout(context).also(RangeViewSlots::markPreview)
        val second = FrameLayout(context)
        val view = publish()
        assertSame(view, RangeViewSlots.published(slotId))
        mount(first)
        mount(preview)
        assertSame(view, first.getChildAt(0))
        assertEquals(0, preview.childCount)

        RangeViewSlots.mount(second, slotId, 2, 3, 30, 20)
        assertEquals(0, first.childCount)
        assertSame(second, view.parent)
        assertSame(view, second.getChildAt(0))
        layout(second)
        assertEquals(Rect(2, 3, 32, 23), Rect(view.left, view.top, view.right, view.bottom))

        RangeViewSlots.retire(slotId)
        assertNull(RangeViewSlots.published(slotId))
        assertEquals(0, second.childCount)
        mount(first)
        assertNull(view.parent)
        assertEquals(0, first.childCount)
    }
}
