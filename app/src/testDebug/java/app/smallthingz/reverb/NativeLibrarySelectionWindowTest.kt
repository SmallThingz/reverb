package app.smallthingz.reverb

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibrarySelectionWindowTest {
    @Test fun distantSelectionsKeepCatalogOrderAndSurviveWindowCrossings() = LibraryScreenFixture().use { f ->
        f.catalog = List(10_000) { f.recording("recording-$it") }
        f.start()
        val descriptor = checkNotNull(f.page().libraryWindow)
        val later = f.catalog[9000]
        val earlier = f.catalog[10]
        descriptor.request(descriptor.revision, 8995, 9010)
        f.tap(f.row(later).id, "select")
        descriptor.request(descriptor.revision, 0, 20)
        f.tap(f.row(earlier).id, "select")
        descriptor.request(descriptor.revision, 5000, 5010)
        val page = f.page()
        assertEquals(10, checkNotNull(page.libraryWindow).itemRows.size)
        assertFalse(page.items.any { it.kind == "library-recording-selected" })
        assertEquals(listOf("clear", "count", "share", "delete"), page.items.filter {
            it.id.startsWith("library.selection.")
        }.map { it.id.substringAfterLast('.') })
        f.tap("library.selection.delete")
        val undo = f.page().items.single { it.id.endsWith(".undo") }
        assertTrue(undo.value.contains(earlier.displayName + ", " + later.displayName))
        f.tap(undo.id)
        assertTrue(f.page().items.none { it.id.endsWith(".undo") })
    }
}
