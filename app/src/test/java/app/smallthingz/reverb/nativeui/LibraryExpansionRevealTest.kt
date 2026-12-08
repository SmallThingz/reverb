package app.smallthingz.reverb.nativeui

import android.app.Application
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import app.smallthingz.reverb.LibraryScreenFixture
import app.smallthingz.nativecomponents.reverb.NativeCatalogScrollView
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

/** Real screen actions and scroll owner, with the measured JNI placement packet supplied by the test. */
internal class LibraryRevealFixture : AutoCloseable {
    val library = LibraryScreenFixture(Dispatchers.Main.immediate) { _, row -> row.id }
    val view = NativeCatalogScrollView(library.host.activity)
    val origin = 1000
    var placements = 0
        private set

    init {
        library.host.activity.setContentView(view)
        view.addView(FrameLayout(view.context).apply { minimumHeight = 4000 })
        view.catalogThumb = true
        library.start()
    }

    fun present(height: Int, viewport: Int, width: Int = 400) = place(height, viewport, width, null)
    fun presentRename(viewport: Int, width: Int = 400, outline: Int = 106) = place(0, viewport, width, outline)

    private fun place(height: Int, viewport: Int, width: Int, renameOutline: Int?) {
        val page = library.page()
        val target = page.detailTarget
        view.detailReveal.update(target)
        fun exact(px: Int) = View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY)
        view.measure(exact(width), exact(viewport))
        view.layout(0, 0, width, viewport)
        val geometry = mutableListOf(4000)
        if (target != null) {
            val indices = page.items.indices.filter { page.items[it].id.startsWith(target.key + ".") }
            if (renameOutline == null) {
                for ((order, index) in indices.withIndex()) {
                    geometry.addAll(listOf(index, 0, origin + height * order / indices.size, width,
                        origin + height * (order + 1) / indices.size))
                }
            } else {
                // Model the measured outline, optional adjacent support, and a paired footer.
                val ids = indices.map { page.items[it].id.removePrefix(target.key + ".") }
                val support = if ("name-error" in ids) 30 else 0
                assertEquals(listOf("name-edit") + (if (support > 0) listOf("name-error") else emptyList()) +
                    listOf("cancel", "save"), ids)
                val footer = renameOutline + support + 6
                for ((order, index) in indices.withIndex()) {
                    val bounds = when (ids[order]) {
                        "name-edit" -> listOf(0, origin, width, origin + renameOutline)
                        "name-error" -> listOf(0, origin + renameOutline, width, origin + renameOutline + support)
                        "cancel" -> listOf(0, origin + footer, (width - 6) / 2, origin + footer + 56)
                        else -> listOf((width - 6) / 2 + 6, origin + footer, width, origin + footer + 56)
                    }
                    geometry.add(index)
                    geometry.addAll(bounds)
                }
            }
        }
        val editor = if (renameOutline != null) EditText(view.context).apply { setPadding(0, 42, 0, 0) } else null
        view.detailReveal.bind(view, page.items, geometry.toIntArray(), editor) { placements++; true }
        view.viewTreeObserver.dispatchOnPreDraw()
    }

    fun touchThumb() {
        fun dispatch(action: Int) {
            val event = MotionEvent.obtain(0, 0, action, view.width - 1f, 2f, 0)
            try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        view.scrollTo(0, 0)
        dispatch(MotionEvent.ACTION_DOWN)
        dispatch(MotionEvent.ACTION_UP)
    }

    override fun close() = library.close()
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LibraryExpansionRevealTest {
    @Test fun growthAndReducedViewportAdmitWorkButRepeatedPublicationDoesNot() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "info")
        f.present(90, 500)
        assertEquals(590, f.view.scrollY)
        f.present(310, 500)
        assertEquals(810, f.view.scrollY)
        f.present(310, 500)
        assertEquals(2, f.placements)
        f.present(310, 240)
        assertEquals(f.origin, f.view.scrollY)
        f.present(310, 240)
        assertEquals(3, f.placements)
    }

    @Test fun userInputWinsOverRemainingExpansionFramesAndSameStatePublications() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "info")
        f.present(90, 500)
        f.touchThumb()
        f.present(310, 500)
        assertEquals(0, f.view.scrollY)
        assertEquals(1, f.placements)
        assertTrue(f.library.screen.back())
        f.present(310, 500)
        f.library.menu(f.library.b, "info")
        f.present(310, 500)
        assertEquals(810, f.view.scrollY)
        assertEquals(2, f.placements)
    }

    @Test fun replacementAndPlaybackToInfoAreNewRequestsAndZeroViewportWaits() = LibraryRevealFixture().use { f ->
        f.library.request(f.library.a)
        f.present(300, 500)
        f.touchThumb()
        f.library.tap(f.library.page().items.single { it.id.endsWith(".info") }.id)
        f.present(300, 0)
        assertEquals(1, f.placements)
        f.present(300, 500)
        assertEquals(800, f.view.scrollY)
        f.view.scrollTo(0, 0)
        assertTrue(f.library.screen.back())
        f.library.menu(f.library.b, "info")
        f.present(300, 500)
        assertEquals(800, f.view.scrollY)
        assertEquals(3, f.placements)
        assertTrue(f.library.screen.back())
        f.present(400, 500)
        assertEquals(3, f.placements)
    }
}
