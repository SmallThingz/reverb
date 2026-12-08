package app.smallthingz.reverb.nativeui

import android.app.Activity
import android.app.Application
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.NativeCatalogScrollView
import app.smallthingz.reverb.NativeMotionEvents
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi", application = Application::class)
class NativeLibraryScrollAccumulatorTest {
    private class MeasuredViewport(activity: Activity) : NativeCatalogScrollView(activity) {
        val requests = mutableListOf<Int>()
        var consume = true
        override fun scrollBy(x: Int, y: Int) {
            requests += -y
            if (consume) super.scrollBy(x, y)
        }
    }

    private fun mounted(test: (MeasuredViewport) -> Unit) {
        val host = Robolectric.buildActivity(Activity::class.java).setup().visible()
        try {
            val view = MeasuredViewport(host.get())
            host.get().setContentView(view)
            view.addView(FrameLayout(host.get()).apply { minimumHeight = 1000 })
            view.catalogThumb = true
            val size = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            view.measure(size, size)
            view.layout(0, 0, 400, 400)
            view.scrollTo(0, 200)
            view.requests.clear()
            test(view)
        } finally { host.pause().stop().destroy() }
    }

    @Test fun subpixelDeltasAccumulateUntilSourceHalfPixelThreshold() = mounted { v ->
        assertEquals(.25f, v.dispatchPhysicalScroll(.25f), 0f)
        assertEquals(.25f, v.dispatchPhysicalScroll(.25f), 0f)
        assertTrue(v.requests.isEmpty())
        assertEquals(200, v.scrollY)
        assertEquals(.1f, v.dispatchPhysicalScroll(.1f), 0f)
        assertEquals(listOf(1), v.requests)
        assertEquals(199, v.scrollY)
        assertEquals(-.2f, v.dispatchPhysicalScroll(-.2f), 0f)
        assertEquals(listOf(1, -1), v.requests)
        assertEquals(200, v.scrollY)

        // Repeat the fractional sequence in a held physical body drag after crossing slop.
        val touch = NativeMotionEvents(v::dispatchTouchEvent)
        touch.one(MotionEvent.ACTION_DOWN, 120f, 240f)
        touch.one(MotionEvent.ACTION_MOVE, 120f, 200f)
        touch.one(MotionEvent.ACTION_MOVE, 120f, 160f)
        val held = v.scrollY
        assertTrue(held > 200)
        touch.one(MotionEvent.ACTION_MOVE, 120f, 160.25f)
        touch.one(MotionEvent.ACTION_MOVE, 120f, 160.5f)
        assertEquals(held, v.scrollY)
        touch.one(MotionEvent.ACTION_MOVE, 120f, 160.6f)
        assertEquals(held - 1, v.scrollY)
        touch.one(MotionEvent.ACTION_MOVE, 120f, 160.4f)
        assertEquals(held, v.scrollY)
        touch.one(MotionEvent.ACTION_CANCEL, 120f, 160.4f)
    }

    @Test fun unconsumedEdgeIsReturnedAndDoesNotPoisonNextDirection() = mounted { v ->
        v.scrollTo(0, 598)
        assertEquals(-2f, v.dispatchPhysicalScroll(-4f), 0f)
        assertEquals(600, v.scrollY)
        assertEquals(1f, v.dispatchPhysicalScroll(1f), 0f)
        assertEquals(599, v.scrollY)
    }

    @Test fun knownBoundaryDoesNotInvokeNativeScroll() = mounted { v ->
        v.scrollTo(0, 600)
        assertEquals(0f, v.dispatchPhysicalScroll(-10f), 0f)
        v.scrollTo(0, 0)
        assertEquals(0f, v.dispatchPhysicalScroll(10f), 0f)
        assertTrue(v.requests.isEmpty())
    }

    @Test fun noMovementLeavesNoClaimedConsumption() = mounted { v ->
        v.consume = false
        assertEquals(0f, v.dispatchPhysicalScroll(2f), 0f)
        assertEquals(200, v.scrollY)
        v.consume = true
        assertEquals(3f, v.dispatchPhysicalScroll(3f), 0f)
        assertEquals(197, v.scrollY)
    }

    @Test fun nanIsIgnoredBeforeNativeDispatch() = mounted { v ->
        assertEquals(0f, v.dispatchPhysicalScroll(Float.NaN), 0f)
        assertTrue(v.requests.isEmpty())
        assertEquals(200, v.scrollY)
    }
}
