package app.smallthingz.reverb

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ScrollView
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeHomeRangeWindowTest {
    @Test fun opaqueDraftRangeRetainsItsLiveViewAcrossRelayoutAndMotionPreview() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        fun px(dp: Int) = (dp * activity.resources.displayMetrics.density).roundToInt()
        val reads = CopyOnWriteArrayList<RangeWaveformPass>()
        val samples = CountDownLatch(2)
        val changes = mutableListOf<Pair<Double, Double>>()
        val owners = mutableListOf<NativeHomeRangeContent>()
        lateinit var frame: FrameLayout
        lateinit var window: NativeReverbWindow
        var opened: NativeReverbWindow? = null
        lateinit var view: NativeLibraryRangeView
        var detaches = 0

        fun owner() = NativeHomeRangeContent(activity, 12.0, { pass, onBucket ->
            reads.add(pass)
            FloatArray(pass.bucketCount) { bucket ->
                val amplitude = if (bucket % 5 == 0) 0.85f else 0.25f
                onBucket(bucket, amplitude)
                amplitude
            }.also { samples.countDown() }
        }, { start, end -> changes.add(start to end) }).also { it.bind(2.0, 9.0); owners.add(it) }
        fun page(content: NativeHomeRangeContent) = NativePage("Range Export", listOf(
            NativeItem("range.heading", "Range Export", kind = "heading"),
            NativeItem("range.duration", "Duration", "7", "text"),
            NativeItem(content.id, "Waveform", kind = "library-range"),
            NativeItem("range.start", "Start", "2", "edit"),
            NativeItem("range.end", "End", "9", "edit"),
            NativeItem("range.preview", "Play"), NativeItem("draft.cancel", "Cancel"),
            NativeItem("range.submit", "Export")))
        try {
            runOnDeviceMain {
                val root = FrameLayout(activity)
                frame = FrameLayout(activity)
                root.addView(frame, FrameLayout.LayoutParams(px(300), px(620)))
                activity.setContentView(root)
                window = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { _, _ -> true }
                opened = window
                window.setStarted(true)
                window.present("home", page(owner()))
            }
            assertTrue("Both waveform passes must run on a mounted, measured view", samples.await(10, TimeUnit.SECONDS))
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                val draft = owners.single()
                view = requireNotNull(frame.findViewWithTag<NativeLibraryRangeView>(draft.id))
                assertTrue(view.isAttachedToWindow && view.width > 0 && view.height > px(96))
                assertEquals(draft.id to view, window.mountedHomeRange())
                view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {}
                    override fun onViewDetachedFromWindow(v: View) { detaches++ }
                })
                val parent = view.parent
                val picture = requireNotNull(window.motionPreview("home", page(draft)))
                assertSame(parent, view.parent)
                assertEquals(0, detaches)

                // The inert picture must contain the actual range. Use an opaque foreground
                // pixel of the live endpoint away from all controls and the group edges.
                val live = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                val preview = Bitmap.createBitmap(picture.width, picture.height, Bitmap.Config.ARGB_8888)
                try {
                    view.draw(Canvas(live))
                    picture.draw(Canvas(preview))
                    val middle = view.height / 2
                    val endpoint = view.width / 6
                    val x = (endpoint - px(3)..endpoint + px(3)).filter {
                        android.graphics.Color.alpha(live.getPixel(it, middle)) == 255
                    }.maxByOrNull { android.graphics.Color.red(live.getPixel(it, middle)) }
                    requireNotNull(x) { "Expected an opaque pixel on the live endpoint" }
                    assertTrue(android.graphics.Color.red(live.getPixel(x, middle)) > 0)
                    assertEquals(live.getPixel(x, middle), preview.getPixel(view.left + x, view.top + middle))
                } finally { live.recycle(); preview.recycle() }

                frame.layoutDirection = View.LAYOUT_DIRECTION_RTL
                frame.layoutParams = FrameLayout.LayoutParams(px(230), px(190))
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                val draft = owners.single()
                assertSame(view, frame.findViewWithTag<NativeLibraryRangeView>(draft.id))
                assertEquals(0, detaches)
                assertTrue(view.width < px(230) && view.height >= px(96))
                val viewport = frame.getChildAt(0) as ScrollView
                assertTrue("Controls must remain reachable in a short viewport", viewport.canScrollVertically(1))
                val export = ArrayList<View>().also {
                    frame.findViewsWithText(it, "Export", View.FIND_VIEWS_WITH_TEXT)
                }.filterIsInstance<android.widget.Button>().single()
                val buttonRect = Rect(0, 0, export.width, export.height)
                export.requestRectangleOnScreen(buttonRect, true)
                export.getDrawingRect(buttonRect)
                viewport.offsetDescendantRectToMyCoords(export, buttonRect)
                assertTrue(viewport.scrollY > 0 && buttonRect.top >= viewport.scrollY &&
                    buttonRect.bottom <= viewport.scrollY + viewport.height)
                for (id in listOf("range.start", "range.end")) {
                    val edit = requireNotNull(frame.findViewWithTag<EditText>(id))
                    assertTrue(edit.isFocusable && edit.createAccessibilityNodeInfo().isEditable)
                }
                assertTrue(view.requestFocusFromTouch())
                assertTrue(view.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT)))
                assertEquals(3.0 to 9.0, changes.single())
                val node = view.createAccessibilityNodeInfo()
                assertEquals("android.widget.SeekBar", node.className.toString())
                assertEquals(3f, requireNotNull(node.rangeInfo).current, 0f)
                val value = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 4f) }
                assertTrue(view.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, value))
                assertEquals(4.0 to 9.0, changes.last())
                assertEquals(listOf(RangeWaveformPass.COARSE, RangeWaveformPass.DETAIL), reads.toList())

                window.present("home", NativePage("Home", emptyList()))
                assertNull(view.parent)
                assertNull(window.mountedHomeRange())
                assertFalse(view.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, value))
                window.present("home", page(draft))
                assertSame(view, frame.findViewWithTag<NativeLibraryRangeView>(draft.id))
                val next = owner()
                window.present("home", page(next))
                val replacement = requireNotNull(frame.findViewWithTag<NativeLibraryRangeView>(next.id))
                assertNotSame(view, replacement)
                assertNull(view.parent)
                draft.close()
                assertTrue(replacement.isAttachedToWindow)
                window.setStarted(false)
                assertNull(replacement.parent)
                assertNull(window.mountedHomeRange())
            }
        } finally {
            runOnDeviceMain {
                try { opened?.close() } finally {
                    owners.forEach { it.close() }
                    activity.finish()
                }
            }
        }
    }
}
