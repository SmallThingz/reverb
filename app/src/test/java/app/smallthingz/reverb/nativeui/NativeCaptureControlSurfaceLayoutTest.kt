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
import app.smallthingz.nativecomponents.reverb.NativeMeasuredBlob
import app.smallthingz.nativecomponents.reverb.NativeCaptureControlStyle
import app.smallthingz.nativecomponents.reverb.NativeCaptureControlMeasure
import app.smallthingz.nativecomponents.reverb.SavingAccessoryFitHooks
import app.smallthingz.nativecomponents.reverb.presentMeasuredCapture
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

    @Test @Config(qualifiers = "mdpi")
    fun coldShortStackKeepsExhaustedReadoutMountedAndRecoversAtRoomyHeight() {
        val primary = NativeItem("home.primary", "00:30", kind = "text")
        val secondary = NativeItem("home.secondary", "512 KB", kind = "text")
        val both = listOf(primary, secondary)
        mounted(196, both) { surface ->
            fun leaves(view: View): Sequence<View> = sequence {
                yield(view)
                if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(leaves(view.getChildAt(i)))
            }
            fun rect(view: View) = Rect(0, 0, view.width, view.height).also {
                surface.frame.offsetDescendantRectToMyCoords(view, it)
            }
            fun stack(items: List<NativeItem>, short: Boolean) {
                val views = leaves(surface.frame).toList()
                val blob = rect(views.filterIsInstance<NativeMeasuredBlob>().single())
                if (short) assertEquals("short blob cap", 8, blob.height())
                var bottom = blob.top
                for (item in items) {
                    val label = views.filterIsInstance<TextView>().single { it.tag == item.id }
                    assertEquals(item.label, label.text.toString())
                    assertTrue(label.isAttachedToWindow)
                    assertEquals(View.VISIBLE, label.visibility)
                    val r = rect(label)
                    assertTrue("$r outside $blob or out of order", r.left >= blob.left && r.right <= blob.right &&
                        r.width() > 0 && r.top >= bottom && r.bottom <= blob.bottom)
                    if (short && item.id == secondary.id) assertEquals(0, r.height()) else assertTrue(r.height() in 1..blob.height())
                    bottom = r.bottom
                }
                if (secondary !in items) assertFalse(views.any { it.tag == secondary.id })
            }
            surface.settle()
            stack(both, short = true)
            surface.showReadouts(listOf(primary))
            surface.settle()
            stack(listOf(primary), short = true)
            surface.place(350)
            surface.showReadouts(both)
            surface.settle()
            stack(both, short = false)
        }
    }

    @Test @Config(qualifiers = "mdpi")
    fun savingWitnessDoesNotRediscoverStockLeavesAfterTheirOrdinalsChange() {
        val extra = listOf(NativeItem("home.primary", "00:30", kind = "text"),
            NativeItem("home.status", "Saving", kind = "text"), NativeItem("export.cancel", "Cancel"))
        mounted(readouts = extra) { s ->
            s.settle()
            val status = requireNotNull(s.frame.findViewWithTag<TextView>("home.status"))
            val cancel = requireNotNull(s.frame.findViewWithTag<android.widget.Button>("export.cancel"))
            val controls = status.parent as ViewGroup
            assertSame(controls, cancel.parent)
            val root = controls.parent as ViewGroup
            val content = root.parent as FrameLayout
            val layers = content.parent as FrameLayout
            val publication = s.baseItems + extra
            val disposition = app.smallthingz.nativecomponents.reverb.NativeHomeSavingDisposition()
            var denials = 0
            val turn = requireNotNull(disposition.arm { denials++ })
            val priorAx = status.importantForAccessibility
            try {
                assertNull(disposition.capture(layers, content, publication) { true })
                // Enter only the host disposition; no native transport is invoked by this selector.
                assertTrue(disposition.takeEntry(turn))
                val w = requireNotNull(disposition.capture(layers, content, publication) { true })
                assertEquals(publication.indexOf(extra[1]), w.statusIndex)
                assertEquals(publication.indexOf(extra[2]), w.cancelIndex)
                assertTrue(w.matches())
                assertFalse(disposition.admitsCancel())

                // Keep the same attached, correctly tagged stock leaves and page; only their
                // physical ordinals go stale. A fresh findViewWithTag would incorrectly pass.
                val earlier = if (controls.indexOfChild(status) < controls.indexOfChild(cancel)) status else cancel
                val original = controls.indexOfChild(earlier)
                controls.bringChildToFront(earlier)
                assertNotSame(earlier, controls.getChildAt(original))
                assertSame(status, controls.findViewWithTag<View>("home.status"))
                assertSame(cancel, controls.findViewWithTag<View>("export.cancel"))
                assertTrue(status.isAttachedToWindow && cancel.isAttachedToWindow && cancel.isEnabled)
                assertFalse(w.matches())
                assertFalse(disposition.admitsCancel())
            } finally {
                disposition.abort(turn)
            }
            assertFalse(disposition.admitsCancel())
            assertEquals(1, denials)
            assertEquals(View.VISIBLE, status.visibility)
            assertEquals(priorAx, status.importantForAccessibility)

            s.settle() // finish the layout requested by the sibling reorder
            fun inLayers(v: View) = Rect(0, 0, v.width, v.height).also {
                layers.offsetDescendantRectToMyCoords(v, it)
            }
            // Stand-in for donor OUTPUT only: freeze original settled physical edges, never
            // read expected coordinates from either LP or from a perturbed/captured witness.
            val sr = inLayers(status)
            val cr = inLayers(cancel)
            assertFalse(sr.isEmpty || cr.isEmpty)
            fun pair() = app.smallthingz.nativecomponents.reverb.NativeHomeSavingDisposition.StockPair(
                sr.left, sr.top, sr.right, sr.bottom, cr.left, cr.top, cr.right, cr.bottom)
            fun shiftStatus(dx: Int) {
                (status.layoutParams as FrameLayout.LayoutParams).leftMargin += dx
                status.offsetLeftAndRight(dx)
                assertEquals(cr, inLayers(cancel))
            }
            val events = mutableListOf<String>()
            fun baseline(accept: Boolean, coverOnDeny: Boolean = false,
                         beforeCapture: Boolean = false, beforeDraw: Boolean = false, duringAck: Boolean = false) {
                val stock = pair()
                val t = requireNotNull(disposition.beginBaseline {
                    events += "deny:$accept"
                    assertFalse(disposition.admitsCancel())
                    if (coverOnDeny) disposition.revokeBeforePresent()
                })
                assertTrue(disposition.takeEntry(t))
                var shifted = false
                fun drift() {
                    shiftStatus(1)
                    shifted = true
                    assertEquals(Rect(sr).apply { offset(1, 0) }, inLayers(status))
                }
                try {
                    if (beforeCapture) drift()
                    val w = requireNotNull(disposition.capture(layers, content, publication) { true })
                    val installed = disposition.acceptBaseline(t, w, stock) {
                        events += "confirm:$accept"
                        if (duringAck) drift()
                        accept
                    }
                    if (beforeCapture) {
                        assertFalse(installed)
                        disposition.abort(t)
                        return
                    }
                    assertTrue(installed)
                    assertNull(disposition.arm { error("unconfirmed candidate") })
                    assertFalse(disposition.admitsCancel())
                    if (beforeDraw) drift()
                    content.viewTreeObserver.dispatchOnPreDraw()
                } finally {
                    if (shifted) shiftStatus(-1)
                }
            }
            baseline(true, beforeCapture = true)
            assertEquals(listOf("deny:true"), events)
            assertFalse(disposition.admitsCancel())
            events.clear()
            baseline(true, beforeDraw = true)
            assertEquals(listOf("deny:true"), events)
            assertFalse(disposition.admitsCancel())
            events.clear()
            baseline(true, duringAck = true)
            assertEquals(listOf("confirm:true", "deny:true"), events)
            assertFalse(disposition.admitsCancel())
            assertNull(disposition.arm { error("post-ack drift reopened admission") })
            events.clear()
            baseline(false)
            assertEquals(listOf("confirm:false", "deny:false"), events)
            assertNull(disposition.arm { error("failed baseline admitted") })
            baseline(true)
            assertTrue(disposition.admitsCancel())
            // No generic revoke in between: affirmative transfer retires the old generation.
            val next = requireNotNull(disposition.arm { events += "deny:next" })
            assertFalse(disposition.admitsCancel())
            assertTrue(disposition.takeEntry(next))
            assertNotNull(disposition.capture(layers, content, publication) { true })
            disposition.abort(next)
            assertEquals(listOf("confirm:false", "deny:false", "confirm:true", "deny:true", "deny:next"), events)
            assertNull(disposition.arm { error("aborted candidate admitted") })
            events.clear()
            baseline(true, coverOnDeny = true)
            assertTrue(disposition.admitsCancel())
            assertNull(disposition.arm { error("interrupted successor denied despite no entry") })
            assertEquals(listOf("confirm:true", "deny:true"), events)
            assertFalse(disposition.admitsCancel())
            assertNull(disposition.arm { error("quarantine reopened after interruption") })
            assertTrue(s.dispatched.isEmpty())
        }
    }

    private fun mounted(height: Int = 350, readouts: List<NativeItem> = emptyList(), check: (CaptureSurface) -> Unit) {
        val app = RuntimeEnvironment.getApplication() as Application
        val originalFlags = app.applicationInfo.flags
        app.applicationInfo.flags = originalFlags or ApplicationInfo.FLAG_SUPPORTS_RTL
        try {
            val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible()
            try {
                CaptureSurface(controller.get(), height, readouts).use(check)
            } finally {
                controller.pause().stop().destroy()
            }
        } finally {
            app.applicationInfo.flags = originalFlags
        }
    }

    private class CaptureSurface(activity: ComponentActivity, height: Int, readouts: List<NativeItem>) : AutoCloseable {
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
            outer.addView(frame, FrameLayout.LayoutParams(350, height, Gravity.LEFT or Gravity.TOP))
            activity.setContentView(outer)
            frame.layoutDirection = View.LAYOUT_DIRECTION_LTR
            window.setStarted(true)
            showReadouts(readouts)
        }

        val baseItems get() = page.items

        fun showReadouts(items: List<NativeItem>) {
            window.present("home", if (items.isEmpty()) page else page.copy(items = page.items + items))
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

    @Test @Config(qualifiers = "176dpi")
    fun asymmetricSelectorHeightsFollowTheirPhysicalOwnersAcrossRebindAndRelease() {
        fun CaptureSurface.sample(one: Int, loop: Int) {
            selectors[0].setHeight(one)
            selectors[1].setHeight(loop)
            settle()
        }
        val shortOne = listOf(Rect(15, 15, 138, 44), Rect(145, 10, 267, 49))
        val tallOne = listOf(Rect(15, 10, 138, 49), Rect(145, 15, 267, 44))
        mounted { surface ->
            surface.place(350)
            val (one, loop) = surface.selectors
            val actions = surface.actionBounds()
            surface.sample(29, 39)
            assertEquals(shortOne, surface.selectorBounds())
            surface.sample(39, 29) // same max and sum: neither aggregate identifies which leaf changed
            assertEquals(tallOne, surface.selectorBounds())
            assertEquals(actions, surface.actionBounds())

            surface.window.captureControlStyle = NativeCaptureControlStyle(actionSizeDp = 40)
            surface.settle()
            assertSame(one, surface.selectors[0])
            assertSame(loop, surface.selectors[1])
            assertEquals(tallOne, surface.selectorBounds())
            assertEquals(listOf(44, 44, 44, 44), surface.actionBounds().map { it.height() })
            surface.window.present("settings", NativePage("", emptyList()))
            assertNull(surface.window.captureControlBounds)
        } // close the renderer and release its measured controls
        mounted { fresh ->
            fresh.place(350)
            fresh.sample(29, 39)
            assertEquals(shortOne, fresh.selectorBounds())
            assertEquals(listOf(59, 59, 59, 59), fresh.actionBounds().map { it.height() })
        }
    }

    // Actual Window leaves and actual measure owner; only the packet transport is scripted.
    @Test @Config(qualifiers = "mdpi")
    fun warmAccessoryNeedsAFreshPhysicalFitAndTerminalAcknowledgement() {
        val labels = listOf(NativeItem("home.primary", "00:30", kind = "text"),
            NativeItem("home.secondary", "512 KB", kind = "text"))
        mounted(readouts = labels) { s ->
            s.settle()
            val items = s.baseItems + labels
            val primary = requireNotNull(s.frame.findViewWithTag<TextView>("home.primary"))
            val controls = primary.parent as ViewGroup
            val root = controls.parent as ViewGroup
            val content = root.parent as FrameLayout
            assertSame(root, content.getChildAt(0))
            assertSame(controls, root.getChildAt(1))
            val leaves = s.selectors + listOf(primary,
                requireNotNull(controls.findViewWithTag<TextView>("home.secondary")))
            fun stable() = leaves.all { it.isAttachedToWindow && it.parent === controls &&
                controls.findViewWithTag<View>(it.tag) === it }
            assertTrue(stable())
            val measure = NativeCaptureControlMeasure(NativeCaptureControlStyle())
            val payload = byteArrayOf(1)
            val events = mutableListOf<String>()
            var loseLeaf = false
            var reject = false
            var armed = false
            var probes = 0
            val hooks = object : SavingAccessoryFitHooks {
                override fun preflight(first: IntArray): Boolean {
                    events += "offer"
                    assertTrue(stable())
                    armed = loseLeaf
                    return true
                }
                override fun admitsTerminal(first: IntArray): Boolean {
                    events += "admit"
                    return stable()
                }
                override fun refit(first: IntArray, negativeFit: IntArray): IntArray {
                    events += "terminal"
                    assertEquals(-first[20], negativeFit[12])
                    return first.clone().also { it[20] = 0 }
                }
                override fun acceptsResult(first: IntArray, result: IntArray): Boolean {
                    events += "ack"
                    return !reject && stable()
                }
            }
            fun attempt(ticket: Int, hook: SavingAccessoryFitHooks?): IntArray? {
                val first = intArrayOf(350, -3, 0, 0, 350, 350, 0, 40, 16, 310, 286,
                    -4, 0, 0, 256, 112, -5, 112, 112, 54, ticket)
                events.clear()
                probes = 0
                armed = false
                return measure.presentMeasuredCapture(content, items, payload, hook, {
                    // After preflight: post-offer, measure entry, then post-measure identity check.
                    // Lose the tag on the actual leaf, without retiring the Window or editing a view listener.
                    if (armed && ++probes == 3) primary.tag = null
                    true
                }) { page, request ->
                    if (page === payload) {
                        events += "first"
                        assertEquals(5, request[12])
                        first
                    } else {
                        events += "ordinary-fit"
                        assertNull(page)
                        assertEquals(-ticket, request[12])
                        first.clone().also { it[20] = 0 }
                    }
                }
            }
            assertNotNull(attempt(2, null))
            assertEquals(listOf("first", "ordinary-fit"), events)
            val ordinary = requireNotNull(attempt(3, null))
            assertEquals(listOf("first"), events)
            assertTrue(measure.consumeIconBounds(ordinary, 0, "home.capture.one", Rect()))
            val terminal = requireNotNull(attempt(5, hooks))
            assertEquals(listOf("first", "offer", "admit", "terminal", "ack"), events)
            assertFalse(measure.consumeIconBounds(terminal, 0, "home.capture.one", Rect()))
            reject = true
            assertNull(attempt(7, hooks))
            assertEquals(listOf("first", "offer", "admit", "terminal", "ack"), events)
            reject = false
            loseLeaf = true
            try {
                assertNull(attempt(9, hooks))
                assertNull(primary.tag)
                assertEquals(listOf("first", "offer"), events)
            } finally {
                primary.tag = "home.primary"
            }
            assertNotNull(attempt(11, null))
            assertEquals(listOf("first"), events)
            assertTrue(stable())
            assertTrue(s.dispatched.isEmpty())
        }
    }
}
