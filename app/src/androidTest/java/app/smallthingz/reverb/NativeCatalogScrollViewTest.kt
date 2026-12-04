package app.smallthingz.reverb

import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeCatalogScrollViewTest {
    @Test fun physicalRightDragReachesBothEndsInLtrAndRtl() = runOnDeviceMain {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            val view = NativeCatalogScrollView(context).apply {
                layoutDirection = direction
                addView(View(context).apply { minimumHeight = 1_000_000 },
                    FrameLayout.LayoutParams(-1, -2))
            }
            val width = 600
            val height = 900
            fun layoutViewport() {
                view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                view.layout(0, 0, width, height)
            }
            val directionName = if (direction == View.LAYOUT_DIRECTION_LTR) "ltr" else "rtl"
            fun recordPlacement(step: String) {
                val key = "reverb.catalogThumb.$directionName.$step"
                instrumentation.addResults(Bundle().apply {
                    putInt("$key.scrollY", view.scrollY)
                    putInt("$key.viewportHeight", view.height)
                    putInt("$key.contentHeight", view.getChildAt(0).height)
                })
            }
            layoutViewport()
            view.catalogThumb = true
            val down = SystemClock.uptimeMillis()
            fun touch(action: Int, y: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, width - 1f, y, 0)
                try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN, 1f)
            assertTrue(view.isThumbDragging)
            touch(MotionEvent.ACTION_MOVE, height - 1f)
            assertTrue(view.hasPendingThumbPlacement)
            layoutViewport()
            recordPlacement("moveBottom")
            assertEquals(1_000_000 - height, view.scrollY)
            touch(MotionEvent.ACTION_MOVE, 1f)
            layoutViewport()
            recordPlacement("moveTop")
            assertEquals(0, view.scrollY)
            touch(MotionEvent.ACTION_UP, height - 1f)
            assertFalse(view.isThumbDragging)
            assertTrue(view.hasPendingThumbPlacement)
            layoutViewport()
            recordPlacement("upBottom")
            assertFalse(view.hasPendingThumbPlacement)
            assertEquals(1_000_000 - height, view.scrollY)
        }
    }
}
