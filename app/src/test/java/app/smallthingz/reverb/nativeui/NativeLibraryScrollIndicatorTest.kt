package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeLibrarySegments
import app.smallthingz.nativecomponents.reverb.NativeLibrarySlot

import app.smallthingz.nativecomponents.reverb.NativeScreen

import app.smallthingz.nativecomponents.reverb.NativeCatalogScrollView
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import app.smallthingz.reverb.*
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.util.ReflectionHelpers

/** The mounted window consumes real Library pages and the renderer's measured slot geometry. */
internal class CatalogWindowFixture(count: Int = 80) : AutoCloseable {
    val library = LibraryScreenFixture(rowIo = Dispatchers.Main.immediate, describeLocation = { _, row -> row.id })
    val activity = library.host.activity
    val board = FrameLayout(activity)
    private val outer = FrameLayout(activity)
    val actions = mutableListOf<String>()
    val renameSubmissions = mutableListOf<Pair<app.smallthingz.nativecomponents.reverb.NativeLibraryRenameMount, String>>()
    var route = "library"
    var screen: NativeScreen<NativePage> = library.screen
    val window = NativeReverbWindow(activity, board, NativeBlobBinding(activity),
        onRenameEditorSubmit = { mount, raw ->
            renameSubmissions += mount to raw
            route == "library" && screen === library.screen && library.screen.submitRenameFromEditor(mount, raw)
        }) { id, value ->
        actions += id
        if (id == "nav:back") route = "home" else screen.action(id, value)
        true
    }
    val viewport get() = (if (route == "incidents") window.incidentsViewport else window.libraryViewport) as NativeCatalogScrollView
    val touch = NativeMotionEvents(board::dispatchTouchEvent)
    val slots get() = checkNotNull(library.page().libraryWindow).slots.map { it.id }
    val position get() = checkNotNull(window.viewportPosition("library", slots)).toList()

    init {
        outer.addView(board, FrameLayout.LayoutParams(400, 500))
        activity.setContentView(outer)
        layout()
        library.catalog = List(count) { library.recording("Recording $it") }
        library.start()
        window.setStarted(true)
        settle()
        // The first native presentation can publish the content minimum during viewport layout.
        val content = viewport.getChildAt(0)
        if (content.height < content.minimumHeight) {
            content.requestLayout()
            layout()
        }
    }

    fun render() { window.present(route, screen.page()) }

    fun layout() {
        fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec(value, View.MeasureSpec.EXACTLY)
        board.measure(exact(400), exact(500))
        board.layout(0, 0, 400, 500)
    }

    fun settle() {
        repeat(5) {
            render()
            layout()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(17))
        }
    }

    fun children(root: View = board): Sequence<View> = sequence {
        yield(root)
        if (root is ViewGroup) for (i in 0 until root.childCount) yieldAll(children(root.getChildAt(i)))
    }

    fun bounds(child: View): Rect {
        val origin = IntArray(2).also(board::getLocationInWindow)
        val point = IntArray(2).also(child::getLocationInWindow)
        val x = point[0] - origin[0]
        val y = point[1] - origin[1]
        return Rect(x, y, x + child.width, y + child.height)
    }

    fun pixel(x: Int, y: Int): Int {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        return try {
            board.draw(Canvas(bitmap).apply { translate(-x.toFloat(), -y.toFloat()) })
            bitmap.getPixel(0, 0)
        } finally { bitmap.recycle() }
    }

    fun fade() {
        ShadowSystemClock.advanceBy(Duration.ofMillis(viewport.scrollBarDefaultDelayBeforeFade.toLong() +
            ViewConfiguration.getScrollBarFadeDuration() + 1L))
    }

    fun wake(): Int {
        val y = viewport.scrollY
        viewport.scrollBy(0, if (viewport.canScrollVertically(1)) 1 else -1)
        val delta = viewport.scrollY - y
        viewport.scrollTo(0, y)
        return delta
    }

    private val thumbColumn get() = viewport.width - (viewport.thumbRightInsetDp + 1.5f).toInt()

    private fun column(x: Int): List<Int> {
        val bitmap = Bitmap.createBitmap(1, board.height, Bitmap.Config.ARGB_8888)
        return try {
            board.draw(Canvas(bitmap).apply { translate(-x.toFloat(), 0f) })
            List(board.height) { bitmap.getPixel(0, it) }
        } finally { bitmap.recycle() }
    }

    fun assertNoThumb() {
        val live = column(thumbColumn)
        fade()
        assertEquals(live, column(thumbColumn))
        wake()
        assertEquals(live, column(thumbColumn))
    }

    // Find the thumb from the difference between an awake and a faded frame at the same scrollY.
    fun thumb(): Contact {
        val x = thumbColumn
        val startTime = SystemClock.uptimeMillis()
        fade()
        val before = column(x)
        val wakeTime = SystemClock.uptimeMillis()
        val delta = wake()
        val after = column(x)
        val drawTime = SystemClock.uptimeMillis()
        val ink = before.indices.filter { before[it] != after[it] }
        check(ink.isNotEmpty()) {
            val content = viewport.getChildAt(0)
            val model = screen.page().libraryWindow
            "Missing painted physical-right thumb at $x, scrollY=${viewport.scrollY}, wakeDelta=$delta, " +
                "viewport=${bounds(viewport)}, catalogThumb=${viewport.catalogThumb}, contentHeight=${content.height}, " +
                "measuredHeight=${content.measuredHeight}, minimumHeight=${content.minimumHeight}, " +
                "slots=${model?.slots?.size}, window=[${model?.first},${model?.endExclusive}), " +
                "uptime(start,wake,draw)=($startTime,$wakeTime,$drawTime), " +
                "delay=${viewport.scrollBarDefaultDelayBeforeFade}, fade=${ViewConfiguration.getScrollBarFadeDuration()}"
        }
        return Contact(7, x.toFloat(), (ink.first() + ink.last()) / 2f)
    }

    fun begin(): Contact {
        val start = thumb()
        assertTrue(touch.event(MotionEvent.ACTION_DOWN, start))
        assertTrue(viewport.isThumbDragging)
        return start
    }

    override fun close() {
        try {
            if (screen !== library.screen) screen.close()
            window.close()
        } finally { library.close() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryScrollIndicatorTest {
    @Test fun overflowAndThemeRebindUseTheRetainedPhysicalRightViewport() = CatalogWindowFixture(0).use { f ->
        f.board.layoutDirection = View.LAYOUT_DIRECTION_RTL
        f.settle()
        val v = f.viewport
        assertFalse(v.canScrollVertically(1))
        f.assertNoThumb()
        f.library.catalog = List(80) { f.library.recording("Recording $it") }
        f.library.tap("library.refresh")
        f.settle()
        assertTrue(v.canScrollVertically(1))
        assertEquals(View.LAYOUT_DIRECTION_RTL, v.layoutDirection)
        val thumb = f.thumb()
        val right = thumb.x.toInt()
        val y = thumb.y.toInt()
        val left = v.width - 1 - right
        val lit = f.pixel(right, y)
        val opposite = f.pixel(left, y)
        f.fade()
        assertNotEquals(lit, f.pixel(right, y))
        assertEquals(opposite, f.pixel(left, y))
        val faded = f.pixel(right, y)
        f.touch.event(MotionEvent.ACTION_DOWN, thumb)
        assertFalse(v.isThumbDragging)
        f.touch.event(MotionEvent.ACTION_CANCEL, thumb)
        f.wake()
        ShadowSystemClock.advanceBy(Duration.ofMillis(v.scrollBarDefaultDelayBeforeFade.toLong() +
            ViewConfiguration.getScrollBarFadeDuration() / 2))
        val midpoint = f.pixel(right, y)
        assertNotEquals(lit, midpoint)
        assertNotEquals(faded, midpoint)

        val anchor = listOf(6, 17)
        f.window.restoreViewport("library", f.slots, anchor[0], anchor[1])
        f.settle()
        assertEquals(anchor, f.position)
        val rows = f.children().filterIsInstance<Button>().filter { it.text.startsWith("Recording ") }.toList()
        assertTrue(rows.size in 1 until f.library.catalog.size)
        val row = rows.first { f.bounds(it).centerY() in 0 until v.height }
        val bounds = f.bounds(row)
        assertEquals(Rect(0, 0, 400, 500), f.bounds(v))
        assertEquals(16, bounds.left)
        assertEquals(384, bounds.right)
        val listener = checkNotNull(v.onUserScroll)
        v.thumbRightInsetDp = 8f
        f.window.setDark(true)
        f.settle()
        assertSame(v, f.viewport)
        assertSame(listener, v.onUserScroll)
        assertTrue(v.darkThumb)
        assertEquals(8f, v.thumbRightInsetDp, 0f)
        assertEquals(anchor, f.position)
        assertSame(row, f.children().single { it === row })
        assertEquals(bounds, f.bounds(row))
        val dark = f.thumb()
        assertTrue(dark.x < right)
        val darkInk = f.pixel(dark.x.toInt(), dark.y.toInt())
        val oldColumn = f.pixel(right, dark.y.toInt())
        f.fade()
        assertNotEquals(darkInk, f.pixel(dark.x.toInt(), dark.y.toInt()))
        assertEquals(oldColumn, f.pixel(right, dark.y.toInt()))

        v.scrollBy(0, 31)
        assertNotEquals(anchor, f.position)
        f.window.present("home", NativePage("", emptyList()))
        assertFalse(v.catalogThumb)
        f.settle()
        assertTrue(f.viewport.catalogThumb)
        f.library.catalog = emptyList()
        f.library.tap("library.refresh")
        f.settle()
        assertSame(v, f.viewport)
        assertTrue(f.slots.none { it.endsWith(".open") })
        assertFalse(v.canScrollVertically(1))
        assertFalse(v.canScrollVertically(-1))
        f.assertNoThumb()
    }

    @Test fun thumbEndPlacementSurvivesAPendingSavePrefixAndLiftBeforeLayout() {
        fun exercise(prefixFirst: Boolean) = CatalogWindowFixture().use { f ->
            fun segments() = checkNotNull(f.library.page().libraryWindow).slots as NativeLibrarySegments<NativeLibrarySlot>
            val before = segments()
            assertTrue(before.prefix.isEmpty())
            val finishedIds = before.finished.map { it.id }
            assertEquals(f.library.catalog.size, finishedIds.count { it.endsWith(".open") })
            val job = PendingSave(id = "scroll-prefix", displayName = "Pending save",
                startedAtMillis = 1_700_000_000_000L, durationMillis = 1_000L, phase = SavePhase.QUEUED)
            val second = job.copy(id = "scroll-prefix-2")
            fun prefix() {
                DurableSaveJobs.publish(job)
                DurableSaveJobs.publish(second)
                f.render()
                val after = segments()
                assertEquals(listOf("save-job:${job.id}", "save-job:${second.id}"), after.prefix.map { it.id })
                assertSame(before.finished, after.finished)
                assertEquals(finishedIds, after.takeLast(finishedIds.size).map { it.id })
                assertEquals(before.size + 2, after.size)
            }
            try {
                val start = f.begin()
                val end = start.copy(y = f.viewport.height * 2f)
                if (prefixFirst) prefix()
                assertTrue(f.touch.event(MotionEvent.ACTION_MOVE, end))
                assertTrue(f.viewport.hasPendingThumbPlacement)
                if (!prefixFirst) prefix()
                assertEquals(listOf(0, 0), f.position)
                assertTrue(f.viewport.isThumbDragging)
                assertTrue(f.viewport.hasPendingThumbPlacement)
                assertTrue(f.touch.event(MotionEvent.ACTION_UP, end))
                assertFalse(f.viewport.isThumbDragging)
                assertTrue(f.viewport.hasPendingThumbPlacement)
                f.settle()
                assertTrue(f.viewport.canScrollVertically(-1))
                assertFalse(f.viewport.canScrollVertically(1))
                assertFalse(f.viewport.hasPendingThumbPlacement)
                val last = f.library.catalog.last().displayName
                val lastButton = f.children().filterIsInstance<Button>().single { it.text.startsWith(last) }
                // Rust's final decorated recording slot includes its 6dp trailing gap.
                assertEquals(f.viewport.height, f.bounds(lastButton).bottom + 6)
            } finally {
                DurableSaveJobs.remove(job.id)
                DurableSaveJobs.remove(second.id)
            }
        }
        val readiness = ReflectionHelpers.getStaticField<MutableStateFlow<DurableSaveJobs.Readiness>>(
            DurableSaveJobs::class.java, "mutableReadiness")
        val previous = readiness.value
        try {
            DurableSaveJobs.recovered()
            assertEquals(DurableSaveJobs.Readiness(loaded = true), DurableSaveJobs.readiness.value)
            for (prefixFirst in listOf(false, true)) exercise(prefixFirst)
        } finally {
            readiness.value = previous
        }
    }

    @Test fun thumbUsesFinalYOnLiftBeforeLayout() = CatalogWindowFixture().use { f ->
        val start = f.begin()
        val v = f.viewport
        f.touch.event(MotionEvent.ACTION_MOVE, start.copy(y = v.height / 2f))
        assertTrue(v.hasPendingThumbPlacement)
        f.settle()
        assertTrue(v.canScrollVertically(-1))
        assertTrue(v.canScrollVertically(1))
        assertFalse(v.hasPendingThumbPlacement)
        f.touch.event(MotionEvent.ACTION_UP, start.copy(y = v.height - 1f))
        assertFalse(v.isThumbDragging)
        assertTrue(v.hasPendingThumbPlacement)
        f.settle()
        assertFalse(v.canScrollVertically(1))
        assertFalse(v.hasPendingThumbPlacement)
    }

    @Test fun thumbCancellationDiscardsDeferredPlacement() {
        for (split in listOf(false, true)) CatalogWindowFixture().use { f ->
            val start = f.begin()
            val middle = start.copy(y = f.viewport.height / 2f)
            val end = start.copy(y = f.viewport.height * 2f)
            f.touch.event(MotionEvent.ACTION_MOVE, middle)
            assertTrue(f.viewport.hasPendingThumbPlacement)
            if (split) {
                val other = Contact(19, 200f, middle.y)
                f.touch.event(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), middle, other)
                assertTrue(f.viewport.isThumbDragging)
                f.touch.event(MotionEvent.ACTION_POINTER_UP, end, other, flags = MotionEvent.FLAG_CANCELED)
                f.touch.event(MotionEvent.ACTION_UP, other)
            } else f.touch.event(MotionEvent.ACTION_CANCEL, end)
            assertFalse(f.viewport.isThumbDragging)
            assertFalse(f.viewport.hasPendingThumbPlacement)
            f.settle()
            assertEquals(listOf(0, 0), f.position)
            assertFalse(f.viewport.canScrollVertically(-1))
            assertTrue(f.viewport.canScrollVertically(1))
        }
    }

    @Test fun inlineInfoCanCreateAndRemoveOverflowInTheSameRow() = CatalogWindowFixture(1).use { f ->
        val recording = f.library.catalog.single()
        val v = f.viewport
        val slots = f.slots
        assertFalse(v.canScrollVertically(1))
        f.assertNoThumb()
        f.library.menu(recording, "info")
        f.settle()
        assertEquals(slots, f.slots)
        assertTrue(v.canScrollVertically(1) || v.canScrollVertically(-1))
        v.scrollTo(0, 0)
        val thumb = f.begin()
        f.touch.event(MotionEvent.ACTION_UP, thumb.copy(y = v.height.toFloat()))
        f.settle()
        assertTrue(v.canScrollVertically(-1))
        f.library.tap(f.library.page().items.single { it.id.endsWith(".cancel") }.id)
        f.settle()
        assertSame(v, f.viewport)
        assertEquals(slots, f.slots)
        assertFalse(v.canScrollVertically(1))
        assertFalse(v.canScrollVertically(-1))
        f.assertNoThumb()
    }
}
