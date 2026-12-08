package app.smallthingz.reverb.nativeui

import android.app.Application
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import app.smallthingz.reverb.Contact
import app.smallthingz.nativecomponents.reverb.NativeLibraryPanelViewport
import app.smallthingz.reverb.NativeMotionEvents
import app.smallthingz.reverb.NativeMotionHostFixture
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class NativeMainLibraryEdgeCancellationTest {
    private class Fixture : AutoCloseable {
        private val host = NativeMotionHostFixture()
        val route get() = host.routes.current
        val stack get() = host.routes.snapshot()
        var aboutClicks = 0
        var userScrolls = 0
        val viewport = NativeLibraryPanelViewport(host.activity, { route == "library" }, host::back)
        private val touch = NativeMotionEvents(viewport::dispatchTouchEvent)
        val edge = Contact(7, 20f, 240f)
        val end = edge.copy(y = 420f)
        val toolbar = Contact(19, 250f, 25f)
        val body = Contact(19, 250f, 310f)
        val offset get() = viewport.scrollY

        init {
            host.open("library"); host.settle()
            val page = FrameLayout(host.activity)
            page.addView(View(host.activity).apply {
                setOnClickListener { aboutClicks++; host.open("about") }
            }, FrameLayout.LayoutParams(500, 58))
            page.minimumHeight = 2600
            viewport.addView(page)
            viewport.catalogThumb = true
            viewport.onUserScroll = { userScrolls++ }
            host.motion.content.addView(viewport)
            layoutCatalog()
            assertTrue(viewport.canScrollVertically(1))
        }
        fun layoutCatalog() {
            val exact = View.MeasureSpec.EXACTLY
            viewport.measure(View.MeasureSpec.makeMeasureSpec(500, exact), View.MeasureSpec.makeMeasureSpec(1000, exact))
            viewport.layout(0, 0, 500, 1000)
        }
        fun send(action: Int, contact: Contact) = touch.event(action, contact)
        fun event(action: Int, vararg contacts: Contact, canceled: Boolean = false) {
            touch.event(action, *contacts, flags = if (canceled) MotionEvent.FLAG_CANCELED else 0)
            shadowOf(Looper.getMainLooper()).idle()
        }
        fun cross(other: Contact) {
            event(MotionEvent.ACTION_DOWN, edge)
            event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), edge, other)
            event(MotionEvent.ACTION_MOVE, end, other)
            assertEquals("library", route)
            assertEquals(0, offset)
            assertEquals(0, userScrolls)
        }
        fun liftOther(other: Contact) = event(MotionEvent.ACTION_POINTER_UP or
            (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), end, other, canceled = true)
        override fun close() = host.close()
    }

    @Test fun canceledEdgePointerUpKeepsLibraryAndOutsideToolbarPointer() = Fixture().use { f ->
        f.cross(f.toolbar)
        f.event(MotionEvent.ACTION_POINTER_UP, f.end, f.toolbar, canceled = true)
        assertEquals("library", f.route); assertEquals(0, f.aboutClicks); assertEquals(0, f.offset)
        f.event(MotionEvent.ACTION_UP, f.toolbar)
        assertEquals(1, f.aboutClicks); assertEquals(listOf("home", "library", "about"), f.stack)
    }

    @Test fun ordinaryEdgePointerUpDismissesWithOutsidePointer() = Fixture().use { f ->
        f.cross(f.toolbar)
        f.event(MotionEvent.ACTION_POINTER_UP, f.end, f.toolbar)
        assertEquals("home", f.route)
        f.event(MotionEvent.ACTION_UP, f.toolbar)
        assertEquals(0, f.aboutClicks)
    }

    @Test fun canceledOutsidePointerLeavesEdgeOwnerAbleToDismiss() = Fixture().use { f ->
        f.cross(f.toolbar); f.liftOther(f.toolbar)
        assertEquals("library", f.route); assertEquals(0, f.aboutClicks)
        f.event(MotionEvent.ACTION_UP, f.end)
        assertEquals("home", f.route)
    }

    @Test fun canceledNonOwnerBodyPointerLeavesEdgeOwnerAbleToDismiss() = Fixture().use { f ->
        f.cross(f.body); f.liftOther(f.body)
        assertEquals("library", f.route)
        f.event(MotionEvent.ACTION_UP, f.end)
        assertEquals("home", f.route)
    }

    @Test fun canceledEdgeOwnerCannotTransferDismissToRemainingBodyPointer() = Fixture().use { f ->
        f.cross(f.body)
        f.event(MotionEvent.ACTION_POINTER_UP, f.end, f.body, canceled = true)
        assertEquals("library", f.route)
        val remaining = f.body.copy(y = f.body.y + 180f)
        f.event(MotionEvent.ACTION_MOVE, remaining); f.event(MotionEvent.ACTION_UP, remaining)
        assertEquals("library", f.route); assertEquals(0, f.aboutClicks); assertEquals(0, f.offset)
        f.event(MotionEvent.ACTION_DOWN, f.edge); f.event(MotionEvent.ACTION_MOVE, f.end)
        f.event(MotionEvent.ACTION_UP, f.end)
        assertEquals("home", f.route)
    }

    @Test fun centerScrollAndPhysicalThumbRemainOwnedByCatalog() = Fixture().use { f ->
        val center = Contact(7, 240f, 680f)
        f.event(MotionEvent.ACTION_DOWN, center)
        f.event(MotionEvent.ACTION_MOVE, center.copy(y = 570f))
        f.event(MotionEvent.ACTION_MOVE, center.copy(y = 480f))
        f.event(MotionEvent.ACTION_CANCEL, center.copy(y = 480f))
        assertTrue(f.offset > 0); assertEquals(1, f.userScrolls)
        f.layoutCatalog()
        assertEquals(500, f.viewport.width)
        assertEquals(1000, f.viewport.height)
        assertEquals(2600, f.viewport.getChildAt(0).height)
        f.viewport.scrollTo(0, 0)
        val thumb = Contact(7, 498f, 95f)
        assertTrue(f.send(MotionEvent.ACTION_DOWN, thumb))
        assertTrue(f.viewport.isThumbDragging)
        assertEquals(2, f.userScrolls)
        assertTrue(f.send(MotionEvent.ACTION_MOVE, thumb.copy(y = 280f)))
        assertTrue(f.send(MotionEvent.ACTION_UP, thumb.copy(y = 390f)))
        assertFalse(f.viewport.isThumbDragging)
        assertTrue(f.viewport.hasPendingThumbPlacement)
        assertEquals(0, f.offset)
        f.layoutCatalog()
        // A 295px drag over a 1000px track moves the 2600px document by 767px.
        assertEquals(767, f.offset)
        assertFalse(f.viewport.hasPendingThumbPlacement)
        assertEquals(2, f.userScrolls)
        assertEquals("library", f.route)
    }
}
