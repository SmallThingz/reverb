package app.smallthingz.reverb.nativeui

import android.app.Application
import android.content.pm.ApplicationInfo
import android.graphics.Rect
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import app.smallthingz.reverb.NativeBlobBinding
import app.smallthingz.reverb.NativeItem
import app.smallthingz.reverb.NativePage
import app.smallthingz.reverb.NativeReverbWindow
import app.smallthingz.reverb.NativeCaptureControlStyle
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeCaptureControlSurfaceLayoutTest {
    @Test @Config(qualifiers = "176dpi")
    fun defaultRowsPreserveFractionalDensityAndConstrainedRtlPlacement() = mounted { surface ->
        assertEquals(1.1f, surface.frame.resources.displayMetrics.density, .0001f)
        surface.place(350)
        surface.measureSelectors()
        surface.assertSize(282, 123)
        assertEquals(listOf(Rect(15, 15, 138, 44), Rect(145, 15, 267, 44)), surface.selectorBounds())
        assertEquals(listOf(Rect(9, 55, 68, 114), Rect(77, 55, 136, 114),
            Rect(145, 55, 204, 114), Rect(213, 55, 272, 114)), surface.actionBounds())

        surface.frame.layoutDirection = View.LAYOUT_DIRECTION_RTL
        surface.place(200)
        assertEquals(View.LAYOUT_DIRECTION_RTL, surface.frame.layoutDirection)
        surface.assertSize(200, 123)
        assertEquals(listOf(Rect(103, 15, 193, 44), Rect(7, 15, 96, 44)), surface.selectorBounds())
        assertEquals(listOf(Rect(150, 55, 200, 114), Rect(100, 55, 150, 114),
            Rect(50, 55, 100, 114), Rect(0, 55, 50, 114)), surface.actionBounds())
    }

    @Test @Config(qualifiers = "200dpi")
    fun appearanceRebindRelayoutsTheSameChildrenAndPreservesTheirAction() = mounted { surface ->
        assertEquals(1.25f, surface.frame.resources.displayMetrics.density, .0001f)
        surface.place(350)
        surface.measureSelectors()
        val selectors = surface.selectors
        val actions = surface.actions
        val action = actions.first()
        assertTrue(action.performClick())
        assertEquals(listOf("home.full.one"), surface.dispatched)

        surface.window.captureControlStyle = NativeCaptureControlStyle(
            preferredWidthDp = 240, preferredHeightDp = 100, selectorWidthDp = 200, selectorHeightDp = 48,
            selectorSpacingDp = 4, segmentWidthDp = 96, actionHeightDp = 60, actionSpacingDp = 5, actionSizeDp = 40,
        )
        surface.settle()
        surface.assertSize(300, 125)
        selectors.zip(surface.selectors).forEach { (before, after) -> assertSame(before, after) }
        actions.zip(surface.actions).forEach { (before, after) -> assertSame(before, after) }
        assertEquals(listOf(Rect(30, 16, 150, 45), Rect(155, 16, 270, 45)), surface.selectorBounds())
        assertEquals(listOf(Rect(6, 63, 56, 113), Rect(62, 63, 112, 113),
            Rect(118, 63, 168, 113), Rect(174, 63, 224, 113)), surface.actionBounds())
        assertTrue(action.performClick())
        assertEquals(listOf("home.full.one", "home.full.one"), surface.dispatched)
    }

    private fun mounted(check: (CaptureSurface) -> Unit) {
        val app = RuntimeEnvironment.getApplication() as Application
        val originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_SUPPORTS_RTL
        try {
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
            try {
                CaptureSurface(controller.get()).use(check)
            } finally {
                controller.pause().stop().destroy()
            }
        } finally {
            app.applicationInfo.flags = originalFlags
        }
    }

    private class CaptureSurface(activity: ComponentActivity) : AutoCloseable {
        val frame = FrameLayout(activity)
        val dispatched = mutableListOf<String>()
        val window = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { id, _ ->
            dispatched.add(id)
        }
        private val outer = FrameLayout(activity)
        private val decor = activity.window.decorView
        private val selectorIds = listOf("home.select.one", "home.select.loop")
        private val actionIds = listOf("home.full.one", "home.range.one", "home.clear.one", "nav:library")
        val selectors get() = selectorIds.map { requireNotNull(frame.findViewWithTag<TextView>(it)) }
        val actions get() = actionIds.map { requireNotNull(frame.findViewWithTag<View>(it)) }
        private val page = NativePage("Home", listOf(NativeItem("home.capture.one", "Capture", kind = "blob")) +
            selectorIds.map { NativeItem(it, it, kind = "choice") } +
            actionIds.map { NativeItem(it, it) })

        init {
            outer.addView(frame, FrameLayout.LayoutParams(350, 350, Gravity.LEFT or Gravity.TOP))
            activity.setContentView(outer)
            frame.layoutDirection = View.LAYOUT_DIRECTION_LTR
            window.setStarted(true)
            window.present("home", page)
        }

        fun place(width: Int) {
            frame.layoutParams = FrameLayout.LayoutParams(width, 350, Gravity.LEFT or Gravity.TOP)
            settle()
        }

        fun measureSelectors() {
            // Use the actual TextViews' preferred height under Android AT_MOST measurement.
            selectors.forEach { it.setHeight(29) }
            settle()
        }

        fun settle() {
            var traversals = 0
            val listener = ViewTreeObserver.OnGlobalLayoutListener { traversals++ }
            decor.viewTreeObserver.addOnGlobalLayoutListener(listener)
            try {
                outer.requestLayout()
                decor.requestLayout()
                val main = shadowOf(Looper.getMainLooper())
                var settledFrames = 0
                repeat(8) {
                    main.idleFor(17, TimeUnit.MILLISECONDS)
                    val viewport = (0 until frame.childCount).map(frame::getChildAt)
                        .filterIsInstance<ScrollView>().singleOrNull()
                    val ready = traversals > 0 && frame.isAttachedToWindow &&
                        frame.width == frame.layoutParams.width && frame.height == frame.layoutParams.height &&
                        viewport != null && viewport.width > 0 && viewport.height > 0 &&
                        window.captureControlBounds != null && !decor.isLayoutRequested &&
                        selectorIds.all { id ->
                            val selector = frame.findViewWithTag<View>(id)
                            selector is TextView && selector.isAttachedToWindow && selector.width > 0 &&
                                selector.height > 0 && !selector.isLayoutRequested
                        }
                    settledFrames = if (ready) settledFrames + 1 else 0
                    if (settledFrames == 2) {
                        println(mountState(traversals))
                        return
                    }
                }
                fail(mountState(traversals))
            } finally {
                decor.viewTreeObserver.removeOnGlobalLayoutListener(listener)
            }
        }

        private fun mountState(traversals: Int) = buildString {
            appendLine("Capture traversals=$traversals surface=${window.captureControlBounds}")
            fun node(view: View, depth: Int) {
                append("  ".repeat(depth))
                append("${view.javaClass.name} tag=${view.tag} measured=${view.measuredWidth}x${view.measuredHeight}")
                append(" bounds=[${view.left},${view.top},${view.right},${view.bottom}]")
                appendLine(" attached=${view.isAttachedToWindow} layoutRequested=${view.isLayoutRequested}")
            }
            node(decor, 0)
            fun subtree(view: View, depth: Int) {
                node(view, depth)
                if (view is ViewGroup) for (i in 0 until view.childCount) subtree(view.getChildAt(i), depth + 1)
            }
            subtree(outer, 1)
        }

        private val bounds: Rect get() = requireNotNull(window.captureControlBounds)
        fun assertSize(width: Int, height: Int) {
            assertEquals(width, bounds.width())
            assertEquals(height, bounds.height())
        }

        private fun relative(view: View): Rect = Rect(0, 0, view.width, view.height).also {
            frame.offsetDescendantRectToMyCoords(view, it)
            val origin = bounds
            it.offset(-origin.left, -origin.top)
        }

        fun selectorBounds() = selectors.map(::relative)
        fun actionBounds() = actions.map(::relative)
        override fun close() = window.close()
    }
}
