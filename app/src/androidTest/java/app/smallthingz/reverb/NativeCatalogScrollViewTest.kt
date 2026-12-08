package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeCatalogScrollView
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

    @Test fun excludedThumbPreservesBothBodyPointersAndEveryBatchedMove() = runOnDeviceMain {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val viewport = NativeCatalogScrollView(context)
        val body = View(context).apply { minimumHeight = 100_000 }
        viewport.addView(body, FrameLayout.LayoutParams(-1, -2))
        // Let the child see the entire forwarded event, not another framework pointer split.
        viewport.isMotionEventSplittingEnabled = false
        fun exact(n: Int) = View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY)
        viewport.measure(exact(600), exact(900))
        viewport.layout(0, 0, 600, 900)
        viewport.catalogThumb = true
        val down = SystemClock.uptimeMillis()
        val all = listOf(7, 19, 2) // excluded thumb occupies the middle Android index
        val kept = listOf(7, 2)
        fun sample(id: Int, step: Int) = MotionEvent.PointerCoords().apply {
            x = if (id == 19) 599f else 40f + id * 9 + step
            y = if (id == 19) 1f else 110f + id * 3 - step
            pressure = (id + step) / 32f
            if (step != 1) setAxisValue(MotionEvent.AXIS_GENERIC_1, (id + 2 * step) / 32f)
        }
        fun coords(ids: List<Int>, step: Int) = Array(ids.size) { sample(ids[it], step) }
        fun checkMove(e: MotionEvent, ids: List<Int>) {
            assertEquals(MotionEvent.ACTION_MOVE, e.action)
            assertEquals(down, e.downTime)
            assertEquals(ids, (0 until e.pointerCount).map(e::getPointerId))
            assertEquals(2, e.historySize)
            for (step in 0..2) {
                val current = step == 2
                assertEquals(down + 5 + step, if (current) e.eventTime else e.getHistoricalEventTime(step))
                for ((i, id) in ids.withIndex()) {
                    val pos = sample(id, step)
                    assertEquals(pos.x, if (current) e.getX(i) else e.getHistoricalX(i, step), 0f)
                    assertEquals(pos.y, if (current) e.getY(i) else e.getHistoricalY(i, step), 0f)
                    assertEquals(pos.pressure, if (current) e.getPressure(i) else e.getHistoricalPressure(i, step), 0f)
                    val axis = MotionEvent.AXIS_GENERIC_1
                    val expected = if (step == 1) 0f else (id + 2 * step) / 32f
                    assertEquals(expected, if (current) e.getAxisValue(axis, i)
                        else e.getHistoricalAxisValue(axis, i, step), 0f)
                }
            }
        }
        val actions = mutableListOf<Int>()
        body.setOnTouchListener { _, event ->
            actions += event.actionMasked
            if (event.actionMasked == MotionEvent.ACTION_DOWN) body.parent.requestDisallowInterceptTouchEvent(true)
            if (event.actionMasked == MotionEvent.ACTION_MOVE) checkMove(event, kept)
            true
        }
        fun send(action: Int, index: Int, ids: List<Int>, offset: Long) {
            val props = Array(ids.size) { i -> MotionEvent.PointerProperties().apply {
                id = ids[i]; toolType = MotionEvent.TOOL_TYPE_FINGER
            } }
            val event = MotionEvent.obtain(down, down + offset,
                action or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), ids.size, props, coords(ids, 0),
                0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                if (action == MotionEvent.ACTION_MOVE) {
                    event.addBatch(down + 6, coords(ids, 1), 0)
                    event.addBatch(down + 7, coords(ids, 2), 0)
                }
                assertTrue(viewport.dispatchTouchEvent(event))
                if (action == MotionEvent.ACTION_MOVE) checkMove(event, all)
            } finally { event.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, 0, all.take(1), 0)
        send(MotionEvent.ACTION_POINTER_DOWN, 1, all.take(2), 1)
        send(MotionEvent.ACTION_POINTER_DOWN, 2, all, 2)
        send(MotionEvent.ACTION_MOVE, 0, all, 5)
        send(MotionEvent.ACTION_POINTER_UP, 2, all, 8)
        send(MotionEvent.ACTION_POINTER_UP, 1, all.take(2), 9)
        send(MotionEvent.ACTION_UP, 0, all.take(1), 10)
        assertEquals(listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP), actions)
    }
}
