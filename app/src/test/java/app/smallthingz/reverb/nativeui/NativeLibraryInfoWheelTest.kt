package app.smallthingz.reverb.nativeui

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.EdgeEffect
import android.widget.FrameLayout
import android.widget.OverScroller
import android.widget.ScrollView
import android.widget.TextView
import app.smallthingz.reverb.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryInfoWheelTest {
    @Before fun modelDeclaredSignatureReceiverPermissionOnSdk28() {
        if (Build.VERSION.SDK_INT != 28) return
        val app = RuntimeEnvironment.getApplication()
        val permission = "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        val manager = app.packageManager
        val declared = manager.getPermissionInfo(permission, 0)
        assertEquals(app.packageName, declared.packageName)
        assertEquals(PermissionInfo.PROTECTION_SIGNATURE,
            declared.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE)
        val requested = manager.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS).requestedPermissions
        assertTrue("Merged manifest must request its receiver permission", requested.orEmpty().contains(permission))
        // Robolectric's SDK28 process does not grant this manifest signature permission by default.
        // Model installation admission; retain the real ContextCompat receiver registration.
        shadowOf(app).grantPermissions(permission)
        assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(permission))
    }

    @Test fun backdropMapsOnceWithRetainedScratchAndConsumesSingularViewport() = MountedLibraryInfo().use { f ->
        f.open()
        val source = f.backdrop()
        val body = f.body
        body.pivotX = 0f
        body.pivotY = 0f
        body.scaleX = 1.5f
        body.scaleY = .75f
        body.translationX = 9f
        body.translationY = 13f
        val viewport = f.viewport
        viewport.translationX = 5f
        viewport.translationY = 7f
        source.pivotX = 0f
        source.pivotY = 0f
        source.scaleX = .8f
        source.scaleY = 1.25f
        source.translationX = 4f
        source.translationY = 6f
        val delivered = mutableListOf<FloatArray>()
        viewport.setOnGenericMotionListener { _, event ->
            delivered += floatArrayOf(event.x, event.y, event.getAxisValue(MotionEvent.AXIS_VSCROLL))
            false
        }
        for ((x, y) in listOf(100f to 200f, 160f to 240f)) {
            val event = wheel(x, y)
            val count = delivered.size
            try {
                assertTrue(source.dispatchGenericMotionEvent(event))
                assertEquals(count + 1, delivered.size)
                val targetX = body.left + 9f + 1.5f * (viewport.left + 5f)
                val targetY = body.top + 13f + .75f * (viewport.top + 7f)
                assertArrayEquals(floatArrayOf((source.left + 4f + .8f * x - targetX) / 1.5f,
                    (source.top + 6f + 1.25f * y - targetY) / .75f, -2f), delivered.last(), .01f)
                assertEquals(x, event.x, 0f)
                assertEquals(y, event.y, 0f)
                assertEquals(-2f, event.getAxisValue(MotionEvent.AXIS_VSCROLL), 0f)
                assertEquals(MotionEvent.ACTION_SCROLL, event.actionMasked)
            } finally { event.recycle() }
        }
        viewport.scaleX = 0f
        val singular = wheel(100f, 200f)
        try {
            assertTrue(source.dispatchGenericMotionEvent(singular))
            assertEquals(2, delivered.size)
            assertEquals(100f, singular.x, 0f)
            assertEquals(200f, singular.y, 0f)
        } finally { singular.recycle() }
        val page = f.library.page()
        assertEquals(LibraryDetailMode.INFO, page.detailTarget?.mode)
        assertEquals(f.library.a.id, f.library.screen.saveState().getString("id"))
        assertNull(page.anchoredMenu)
        assertNull(page.sheet)
        assertFalse(page.items.any { it.id.endsWith(".name-edit") || it.kind == "library-range" ||
            it.id.startsWith("library.selection.") })

        body.scaleX = 1f
        body.scaleY = 1f
        viewport.scaleX = 1f
        viewport.scrollTo(0, 0)
        source.scaleX = 1f
        source.scaleY = 1f
        f.present()
        assertSame(source, f.backdrop())
        var cardClicks = 0
        f.location.setOnClickListener { cardClicks++ }
        val cardX = body.x + viewport.x + f.location.x + 10f
        val cardY = body.y + viewport.y + f.location.y + 10f
        f.tapHost(cardX, cardY)
        f.library.idle()
        assertEquals(1, cardClicks)
        assertEquals(LibraryDetailMode.INFO, f.library.page().detailTarget?.mode)
        f.tapHost(420f, 500f)
        assertEquals(1, cardClicks)
        assertNull(f.library.page().detailTarget)
        assertNull(f.library.page().anchoredMenu)
    }

    @Test fun infoOpeningRetiresEffectsAndClosingAdmitsOnlyFreshFlingHandles() {
        for (dark in listOf(false, true)) MountedLibraryInfo(dark = dark).use { f ->
            val viewport = f.viewport
            val original = viewport.overScrollMode
            val scroller = ScrollView::class.java.getDeclaredField("mScroller").apply { isAccessible = true }
                .get(viewport) as OverScroller
            val initialEdge = observeTopEdge(viewport)
            f.drag(viewport, MotionEvent.ACTION_DOWN, 200f)
            f.drag(viewport, MotionEvent.ACTION_MOVE, 280f)
            f.drag(viewport, MotionEvent.ACTION_MOVE, 320f)
            assertTrue("Ordinary Library input stretches or glows at its leading edge", initialEdge.pulls > 0)
            f.drag(viewport, MotionEvent.ACTION_CANCEL, 320f)
            viewport.scrollTo(0, 500)
            viewport.fling(900)
            assertFalse(scroller.isFinished)
            f.open()
            assertTrue("The active list fling must be aborted on Info opening", scroller.isFinished)
            assertEquals(if (Build.VERSION.SDK_INT >= 31) View.OVER_SCROLL_NEVER else original, viewport.overScrollMode)
            val retired = f.backdrop()
            val modalEdge = observeTopEdge(viewport)
            viewport.scrollTo(0, 0)
            f.drag(retired, MotionEvent.ACTION_DOWN, 200f)
            f.drag(retired, MotionEvent.ACTION_MOVE, 280f)
            assertEquals("Only pre-S glow receives the unconsumed modal drag",
                Build.VERSION.SDK_INT < 31, modalEdge.pulls > 0)
            f.drag(retired, MotionEvent.ACTION_CANCEL, 280f)
            assertTrue(modalEdge.absorbs.isEmpty())
            viewport.scrollTo(0, 500)
            f.drag(retired, MotionEvent.ACTION_DOWN, 350f)
            val before = viewport.scrollY
            f.drag(retired, MotionEvent.ACTION_MOVE, 250f)
            f.drag(retired, MotionEvent.ACTION_MOVE, 190f)
            assertTrue("Dragging the backdrop still scrolls the real list", viewport.scrollY > before)
            assertEquals(LibraryDetailMode.INFO, f.library.page().detailTarget?.mode)
            f.dismiss()
            assertEquals(original, viewport.overScrollMode)
            assertTrue(scroller.isFinished)
            f.drag(retired, MotionEvent.ACTION_UP, 120f, handled = false)
            assertTrue("Late release from the retired backdrop cannot fling", scroller.isFinished)
            val freshEdge = observeTopEdge(viewport)
            viewport.scrollTo(0, 1)
            viewport.fling(-500)
            assertFalse("Fresh viewport fling after closing Info", scroller.isFinished)
            for (frame in 1..16) {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(8))
                viewport.computeScroll()
                if (freshEdge.absorbs.isNotEmpty()) break
            }
            assertTrue("Only the fresh fling may deliver velocity to the near edge", freshEdge.absorbs.single() > 0)
            assertTrue(modalEdge.absorbs.isEmpty())
            f.open()
            assertTrue(scroller.isFinished)
            assertNotSame(retired, f.backdrop())
            assertSame(viewport, f.viewport)
        }
    }

    private class ObservedEdge(context: Context) : EdgeEffect(context) {
        var pulls = 0
        val absorbs = mutableListOf<Int>()
        override fun onPull(deltaDistance: Float, displacement: Float) {
            pulls++
            super.onPull(deltaDistance, displacement)
        }
        override fun onPullDistance(deltaDistance: Float, displacement: Float): Float {
            pulls++
            return super.onPullDistance(deltaDistance, displacement)
        }
        override fun onAbsorb(velocity: Int) {
            absorbs += velocity
            super.onAbsorb(velocity)
        }
    }

    private fun observeTopEdge(viewport: ScrollView) = ObservedEdge(viewport.context).also {
        ScrollView::class.java.getDeclaredField("mEdgeGlowTop").apply { isAccessible = true }.set(viewport, it)
    }

    private fun wheel(x: Float, y: Float): MotionEvent {
        val properties = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
        val coordinates = MotionEvent.PointerCoords().apply {
            this.x = x; this.y = y; setAxisValue(MotionEvent.AXIS_VSCROLL, -2f)
        }
        val now = SystemClock.uptimeMillis()
        return MotionEvent.obtain(now, now, MotionEvent.ACTION_SCROLL, 1, arrayOf(properties),
            arrayOf(coordinates), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
    }
}

/** Uses the production screen, viewport, Info panel and lease. Supply measured Android geometry
 * at the same boundary where the native window reports the location TextView to the panel. */
internal class MountedLibraryInfo(io: CoroutineDispatcher = Dispatchers.Main.immediate,
    dark: Boolean = false, describe: (Context, RecordingEntity) -> String = { _, row -> row.id }) : AutoCloseable {
    val library = LibraryScreenFixture(io, describe)
    val activity = library.host.activity
    private val themed = android.view.ContextThemeWrapper(activity, if (dark) android.R.style.Theme_Material_NoActionBar
        else android.R.style.Theme_Material_Light_NoActionBar)
    val host = FrameLayout(themed)
    val body = FrameLayout(themed)
    val viewport = NativeLibraryRefreshViewport(themed, { false }, { error("Unexpected dismiss") })
    private val content = FrameLayout(themed)
    val location = TextView(themed)
    private val panel = NativeLibraryInfoPanel(library.screen::action)
    private var clock = SystemClock.uptimeMillis()
    private var down = clock

    init {
        activity.setContentView(host)
        viewport.darkThumb = dark
        viewport.catalogThumb = true
        host.addView(body, FrameLayout.LayoutParams(-1, -1).apply { leftMargin = 11; topMargin = 17 })
        body.addView(viewport, FrameLayout.LayoutParams(-1, -1).apply { leftMargin = 3; topMargin = 9 })
        content.minimumHeight = 3500
        viewport.addView(content)
        attachLocation()
        library.start()
        layout()
    }

    fun layout() {
        host.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        host.layout(0, 0, 600, 800)
    }
    fun attachLocation() {
        content.addView(location, FrameLayout.LayoutParams(300, 60).apply { topMargin = 60; leftMargin = 10 })
    }
    fun detachLocation() = content.removeView(location)
    fun open(mounted: Boolean = true) {
        library.menu(library.a, "info")
        present(mounted)
    }
    fun present(mounted: Boolean = true) {
        val page = library.page()
        val model = page.libraryInfo
        if (model == null) { panel.clear(); return }
        val key = checkNotNull(page.detailTarget).key
        val index = page.items.indexOfFirst { it.id == "$key.location" }
        val item = page.items[index]
        location.tag = item.id
        location.text = item.value
        val geometry = intArrayOf(content.minimumHeight, index, 10, 60, 310, 120)
        panel.bind(viewport, host, model, key, page.items, geometry, location.takeIf { mounted })
        layout()
    }
    fun backdrop(): View = requireNotNull(host.findViewWithTag(checkNotNull(library.page().detailTarget).key + ".info-backdrop"))
    fun dismiss() {
        assertTrue(library.screen.back())
        present()
    }
    fun tapHost(x: Float, y: Float) {
        val time = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(time, time, action, x, y, 0)
            try { assertTrue(host.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
    }
    fun drag(view: View, action: Int, y: Float, handled: Boolean = true) {
        clock += 32
        if (action == MotionEvent.ACTION_DOWN) down = clock
        val event = MotionEvent.obtain(down, clock, action, 410f, y, 0)
        try { assertEquals(handled, view.dispatchTouchEvent(event)) } finally { event.recycle() }
    }
    override fun close() {
        try { panel.clear() } finally { library.close() }
    }
}
