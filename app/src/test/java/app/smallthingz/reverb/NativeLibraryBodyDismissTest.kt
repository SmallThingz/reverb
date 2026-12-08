package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryPanelViewport
import app.smallthingz.nativecomponents.reverb.LibraryDetailMode
import app.smallthingz.nativecomponents.reverb.NativeRouteStack
import android.graphics.Rect
import android.os.Looper
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import java.time.Duration
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowMotionEvent
import org.robolectric.util.ReflectionHelpers

@Config(qualifiers = "en-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NativeLibraryBodyDismissTest : InlineLibraryPlaybackFixture() {
    private val routes: NativeRouteStack get() = ReflectionHelpers.getField(activity, "routes")
    private val viewport get() = requireNotNull(activity.nativeLibraryViewport()) as NativeLibraryPanelViewport
    private val backStack = listOf("home", "library")
    private lateinit var input: NativeMotionEvents

    @Before fun mountLibrary() {
        // The base fixture holds catalog/media IO and shadows the platform loader.
        // Re-enable the Activity's own renderer and present the page it already published.
        System.loadLibrary("reverb_ui")
        val window = ReflectionHelpers.getField<NativeReverbWindow>(activity, "renderer")
        window.setStarted(true)
        window.present("library", requireNotNull(activity.nativeScreenPage()))
        await("focused, measured Library") {
            activity.nativeLibraryViewport()?.let { view ->
                view.isAttachedToWindow && view.hasWindowFocus() && view.isShown &&
                    view.width > 0 && view.height > 180 && (activity.window.decorView.findViewWithTag<View>("nav:back")?.width ?: 0) > 0
            } == true
        }
        val mounted = viewport
        val decor = activity.window.decorView
        input = NativeMotionEvents { event ->
            val from = IntArray(2).also { mounted.getLocationOnScreen(it) }
            val to = IntArray(2).also { decor.getLocationOnScreen(it) }
            event.offsetLocation((from[0] - to[0]).toFloat(), (from[1] - to[1]).toFloat())
            decor.dispatchTouchEvent(event)
        }
    }

    private fun await(label: String, ready: () -> Boolean) {
        repeat(40) {
            if (ready()) return
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(17))
        }
        assertTrue(label, ready())
    }

    private fun event(action: Int, y: Float, x: Float = 1f, mouse: Boolean = false, flags: Int = 0) =
        input.event(action, Contact(0, x, y), mouse = mouse,
            buttons = if (mouse && action != MotionEvent.ACTION_UP) MotionEvent.BUTTON_SECONDARY else 0, flags = flags)

    private fun pull(distance: Float, mouse: Boolean = false, canceled: Boolean = false, beforeRelease: () -> Unit = {}) {
        assertTrue(event(MotionEvent.ACTION_DOWN, 100f, mouse = mouse))
        event(MotionEvent.ACTION_MOVE, 100f + distance, mouse = mouse)
        assertEquals("A MOVE cannot close Library", backStack, routes.snapshot())
        beforeRelease()
        event(MotionEvent.ACTION_UP, 100f + distance, mouse = mouse,
            flags = if (canceled) MotionEvent.FLAG_CANCELED else 0)
    }

    private fun expand() {
        assertTrue(activity.dispatchNativeAction(rowId(a), ""))
        await("published playback detail with the actual mounted waveform") {
            val wave = detail?.view
            wave != null && wave.isAttachedToWindow && wave.width > 0 &&
                activity.nativeScreenPage()?.detailTarget?.mode == LibraryDetailMode.PLAYBACK &&
                viewport.findViewWithTag<View>(wave.tag) === wave
        }
        val headers = listOf("nav:back", "nav:about", "nav:settings")
        await("enabled expanded Library toolbar above the body pull") {
            val origin = IntArray(2).also { viewport.getLocationOnScreen(it) }
            headers.all { id ->
                val item = activity.nativeScreenPage()?.items?.singleOrNull { it.id == id }
                val view = activity.window.decorView.findViewWithTag<View>(id)
                item?.enabled == true && view != null && view.isAttachedToWindow &&
                    view.isShown && view.isEnabled && view.width > 0 && view.height > 0 &&
                    IntArray(2).also { view.getLocationOnScreen(it) }[1] + view.height <= origin[1] + 100f
            }
        }
    }

    @Test fun selectionBodyClosesLibraryOnlyAfterPredictiveToolbarRetires() {
        assertTrue(activity.dispatchNativeAction(rowId(a), "select"))
        await("settled selection toolbar") {
            (viewport.findViewWithTag<View>("library.selection.clear")?.width ?: 0) > 0
        }
        assertNull(activity.window.decorView.findViewWithTag<View>("nav:back"))
        gesture(.4f)
        val underlay = requireNotNull(viewport.findViewWithTag<View>("nav:back"))
        assertSame(underlay, activity.window.decorView.findViewWithTag<View>("nav:back"))
        assertFalse(underlay.isClickable)
        pull(100f)
        assertEquals(backStack, routes.snapshot())
        activity.onBackPressedDispatcher.dispatchOnBackCancelled()
        await("retired Back underlay") { !underlay.isAttachedToWindow }
        assertTrue(requireNotNull(activity.nativeScreenPage()).items.any { it.id == "library.selection.count" })
        pull(100f)
        assertEquals("Body dismissal closes Library with its selection still active", listOf("home"), routes.snapshot())
    }

    @Test
    @Config(shadows = [LibraryBodyMouseCursorShadow::class])
    fun expandedBodyDebitsMouseSlopAndOnlyAnUnflaggedReleaseClosesLibrary() {
        expand()
        val range = requireNotNull(detail)
        val body = viewport
        val touchSlop = ViewConfiguration.get(activity).scaledTouchSlop
        val distance = 64f * body.resources.displayMetrics.density + touchSlop / 2f
        fun assertMouseReachedBody() {
            assertSame(body, viewport)
            assertTrue(ReflectionHelpers.getField<Boolean>(body, "reserved"))
            assertEquals(0, ReflectionHelpers.getField<Int>(body, "ownerId"))
            assertEquals(1f, ReflectionHelpers.getField<Float>(body, "originX"), .01f)
            assertEquals(100f, ReflectionHelpers.getField<Float>(body, "originY"), .01f)
            assertEquals(100f + distance, ReflectionHelpers.getField<Float>(body, "lastY"), .01f)
            assertTrue(ReflectionHelpers.getField<Boolean>(body, "draggingDown"))
            assertEquals(distance - touchSlop * (.125f / 18f),
                ReflectionHelpers.getField<Float>(body, "distance"), .01f)
        }
        pull(distance)
        assertEquals(backStack, routes.snapshot())
        pull(distance, mouse = true, canceled = true, beforeRelease = ::assertMouseReachedBody)
        assertFalse(ReflectionHelpers.getField<Boolean>(body, "reserved"))
        assertEquals(backStack, routes.snapshot())
        assertSame(range, detail)
        pull(distance, mouse = true, beforeRelease = ::assertMouseReachedBody)
        assertEquals("The same mouse distance closes the route without collapsing the player first",
            listOf("home"), routes.snapshot())
    }

    @Test fun aModalOpenedBeforePublicationRevokesThePendingBodyRelease() {
        expand()
        val page = requireNotNull(activity.nativeScreenPage())
        val root = activity.window.decorView
        val header = listOf("nav:back", "nav:about", "nav:settings").map { requireNotNull(root.findViewWithTag<View>(it)) }
        val rename = page.items.single { it.id.endsWith(".rename") }
        assertTrue(event(MotionEvent.ACTION_DOWN, 100f))
        event(MotionEvent.ACTION_MOVE, 200f)
        assertTrue(activity.dispatchNativeAction(rename.id, ""))
        assertSame("Release arrives before the renderer's next page", page, activity.nativeScreenPage())
        assertFalse(library.admitsBodyDismiss())
        event(MotionEvent.ACTION_UP, 200f)
        assertEquals(backStack, routes.snapshot())
        await("visible rename editor with disabled pinned toolbar") {
            activity.nativeScreenPage()?.detailTarget?.mode == LibraryDetailMode.RENAME &&
                header.all { root.findViewWithTag<View>(it.tag) === it && !it.isEnabled }
        }
        pull(100f)
        assertEquals(backStack, routes.snapshot())
        assertEquals(LibraryDetailMode.RENAME, requireNotNull(activity.nativeScreenPage()).detailTarget?.mode)
        val key = requireNotNull(activity.nativeScreenPage()?.detailTarget).key
        assertTrue(activity.dispatchNativeAction(key + ".cancel", ""))
        await("same toolbar enabled after closing Rename") {
            header.all { root.findViewWithTag<View>(it.tag) === it && it.isEnabled && it.isShown }
        }
    }

    @Test fun visibleScrollbarKeepsTheRightEdgeOfTheExpandedCatalog() {
        expand()
        await("expanded catalog with physical scroll range") {
            viewport.canScrollVertically(1) || viewport.canScrollVertically(-1)
        }
        viewport.scrollTo(0, 0)
        viewport.scrollTo(0, 1)
        assertEquals(1, viewport.scrollY)
        val x = viewport.width - 2f
        val y = (60 until viewport.height - 100).firstOrNull { viewport.canStartThumbDrag(x, it.toFloat()) }
        assertNotNull("The mounted thumb must overlap a dismissible body edge", y)
        val start = requireNotNull(y).toFloat()
        assertTrue(event(MotionEvent.ACTION_DOWN, start, x))
        assertTrue(viewport.isThumbDragging)
        event(MotionEvent.ACTION_MOVE, start + 100f, x)
        event(MotionEvent.ACTION_UP, start + 100f, x)
        assertEquals(backStack, routes.snapshot())
        assertFalse(viewport.isThumbDragging)
        await("thumb moved the expanded catalog") { viewport.scrollY > 1 }
    }

    @Test fun anEdgeDragOwnedByTheMountedTrimWaveformKeepsItsStream() {
        expand()
        val range = requireNotNull(detail)
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(range.duration)
        frame()
        val wave = range.view
        await("prepared trim waveform") { range.prepared && wave.width > 0 && wave.height > 0 && !wave.isLayoutRequested }
        wave.requestRectangleOnScreen(Rect(0, 0, wave.width, wave.height), true)
        val waveOrigin = IntArray(2).also { wave.getLocationInWindow(it) }
        val viewportOrigin = IntArray(2).also { viewport.getLocationInWindow(it) }
        viewport.scrollBy(0, waveOrigin[1] - viewportOrigin[1] + wave.height / 2 - viewport.height / 2)
        val visible = Rect()
        assertTrue(wave.getGlobalVisibleRect(visible))
        val origin = Rect()
        assertTrue(viewport.getGlobalVisibleRect(origin))
        val x = (visible.left - origin.left + 1).toFloat()
        val y = (visible.centerY() - origin.top).toFloat()
        assertTrue("The waveform hit must compete with a genuine body edge", x in 0f..(.13f * viewport.width))
        assertTrue(y + viewport.scrollY >= viewport.paddingTop + 58f && y + 100f < viewport.height)
        assertTrue(event(MotionEvent.ACTION_DOWN, y, x))
        assertTrue("Mounted waveform accepted DOWN", range.gestureActive)
        event(MotionEvent.ACTION_MOVE, y + 100f, x + 7f)
        assertTrue("The body must deliver the crossing sample to its original child", range.gestureActive)
        event(MotionEvent.ACTION_UP, y + 100f, x + 7f)
        assertFalse(range.gestureActive)
        assertSame(range, detail)
        assertEquals(backStack, routes.snapshot())
    }
}

/** SDK 35 ViewGroup hit-tests mouse events using the cursor. Robolectric 4.15 omits its
 * native getters. For one mouse pointer the cursor is that pointer in the current view's space. */
@Implements(MotionEvent::class)
class LibraryBodyMouseCursorShadow : ShadowMotionEvent() {
    @RealObject private lateinit var event: MotionEvent

    @Implementation protected fun getXCursorPosition(): Float =
        if (event.source == InputDevice.SOURCE_MOUSE && event.pointerCount == 1) event.x else Float.NaN

    @Implementation protected fun getYCursorPosition(): Float =
        if (event.source == InputDevice.SOURCE_MOUSE && event.pointerCount == 1) event.y else Float.NaN
}
