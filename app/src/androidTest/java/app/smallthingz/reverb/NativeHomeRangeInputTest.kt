package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeInput
import android.content.Intent
import androidx.activity.ComponentActivity
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeHomeRangeInputTest {
    @Test fun collapsedTextSeedsTheMarkerWithoutCommittingUntilAnExplicitAction() = runOnDeviceMain {
        val view = View(InstrumentationRegistry.getInstrumentation().targetContext)
        val duration = 16_777_216.25
        val changes = mutableListOf<Pair<Double, Double>>()
        val input = NativeHomeRangeInput(view, duration, R.string.range_start_accessibility, R.string.range_end_accessibility,
            { true }, {}, { _, _ -> }, {},
            { _, _ -> }, { start, end -> changes += start to end })
        try {
            fun setProgress(seconds: Float) = view.performAccessibilityAction(
                android.R.id.accessibilityActionSetProgress,
                Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, seconds) })
            input.bind(0.0, 0.0)
            assertTrue(changes.isEmpty())
            assertTrue(setProgress(0f))
            assertEquals(0.0 to .05f.toDouble(), changes.single())
            input.setEditingEnd(true)
            input.bind(duration, duration)
            assertEquals(1, changes.size)
            assertTrue(setProgress(duration.toFloat()))
            assertEquals(Math.nextDown(duration.toFloat()).toDouble() to duration, changes.last())
        } finally { input.close() }
    }

    @Test fun relativeEndpointStepsRetainOnlyAdmittedSubFloatMotion() = runOnDeviceMain {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val view = View(context)
        val first = 16_777_216.0 // Float spacing is two seconds here.
        val end = first + 16
        val changes = mutableListOf<Double>()
        var admitted = true
        val input = NativeHomeRangeInput(view, end, R.string.range_start_accessibility, R.string.range_end_accessibility,
            { admitted }, {}, { _, _ -> }, {},
            { _, _ -> }, { start, _ -> changes += start })
        try {
            input.bind(first, end)
            fun step() = view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null)
            assertTrue(step())
            assertTrue(changes.isEmpty())
            admitted = false
            assertFalse(step())
            admitted = true
            assertTrue(step())
            assertEquals(listOf(first + 2), changes)
            input.bind(first, end)
            assertTrue(step())
            input.cancel()
            assertTrue(step())
            assertEquals(listOf(first + 2), changes)
            assertTrue(step())
            assertEquals(listOf(first + 2, first + 2), changes)
        } finally { input.close() }
    }

    @Test fun endpointInputSharesThePublishedRasterAndCancelledDragsDoNotCommit() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        instrumentation.waitForIdleSync()
        try { runOnDeviceMain {
            val parent = FrameLayout(context)
            context.setContentView(parent)
            val changes = mutableListOf<Pair<Double, Double>>()
            val owner = NativeHomeRangeContent(context, 100.0,
                { pass, _ -> FloatArray(pass.bucketCount) { .3f } },
                { start, end -> changes += start to end })
            var admissions = 0
            owner.onGestureStart = { admissions++ }
            try {
                owner.bind(20.0, 80.0)
                val width = (320 * context.resources.displayMetrics.density).toInt()
                RangeViewSlots.mount(parent, owner.id, 0, 0, width, 96)
                val view = requireNotNull(parent.findViewWithTag<NativeLibraryRangeView>(owner.id))
                view.layout(0, 0, width, 96)
                fun touch(action: Int, fraction: Float) {
                    val event = MotionEvent.obtain(0L, 16L, action, width * fraction, 48f, 0)
                    try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                val targets = mutableListOf<Boolean>()
                owner.onTargetSelected = {
                    targets += it
                    owner.setEditingEnd(it)
                }
                owner.setEditingEnd(true)
                assertTrue(targets.isEmpty())
                touch(MotionEvent.ACTION_DOWN, .2f)
                assertEquals(listOf(false), targets)
                touch(MotionEvent.ACTION_MOVE, .5f)
                owner.cancelInput()
                touch(MotionEvent.ACTION_UP, .6f)
                assertTrue(changes.isEmpty())

                touch(MotionEvent.ACTION_DOWN, .8f)
                touch(MotionEvent.ACTION_MOVE, .6f)
                touch(MotionEvent.ACTION_UP, .5f)
                assertEquals(true, targets.last())
                assertEquals(20.0 to 50.0, changes.single())
                assertEquals(context.getString(R.string.range_end_accessibility),
                    view.createAccessibilityNodeInfo().contentDescription)
                assertTrue(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertEquals(context.getString(R.string.range_start_accessibility),
                    view.createAccessibilityNodeInfo().contentDescription)
                val progress = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 30f) }
                assertTrue(view.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, progress))
                assertEquals(30.0 to 50.0, changes.last())
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
                    assertTrue(view.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_DPAD_RIGHT)))
                assertEquals(31.0 to 50.0, changes.last())
                assertEquals(false, targets.last())
                assertEquals(5, admissions)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, view.importantForAccessibility)

                val controls = requireNotNull(nativeHomeTimelineControls(view))
                val height = (250 * context.resources.displayMetrics.density).toInt()
                controls.mount(parent, android.graphics.Rect(0, 0, width, height)) { true }
                val exact = View.MeasureSpec.EXACTLY
                parent.measure(View.MeasureSpec.makeMeasureSpec(width, exact), View.MeasureSpec.makeMeasureSpec(height, exact))
                parent.layout(0, 0, width, height)
                val target = controls.endpoint(false)
                val down = target.left + target.width * .75f
                val delta = controls.timelineWidthPixels() * .1f
                fun endpointEvent(action: Int, hostX: Float) {
                    val event = MotionEvent.obtain(0L, 32L, action, hostX - target.left, target.height * .5f, 0)
                    try { assertTrue(target.dispatchTouchEvent(event)) } finally { event.recycle() }
                }
                endpointEvent(MotionEvent.ACTION_DOWN, down)
                endpointEvent(MotionEvent.ACTION_MOVE, down + delta)
                endpointEvent(MotionEvent.ACTION_UP, down + delta)
                assertEquals(41.0, changes.last().first, .0001)
                assertEquals(50.0, changes.last().second, 0.0)
            } finally { owner.close() }
            assertEquals(0, parent.childCount)
        } } finally { runOnDeviceMain { context.finish() } }
    }
}
