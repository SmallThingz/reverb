package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.libraryEmptyStateVisible
import org.junit.Assert.*
import org.junit.Test

class LibraryChromeTest {
    @Test fun matchesReleasedChromeAcrossAllCatalogAndToolbarInputs() {
        for (count in intArrayOf(-1, 0, 1, 2, Int.MAX_VALUE)) for (flags in 0..2047) {
            fun has(bit: Int) = flags and bit != 0
            fun render(previous: LibraryChrome?) = LibraryChrome.project(previous, count, has(64), has(128),
                has(256), has(512), has(1), has(2), has(4), has(8), has(16), has(32), has(1024))
            val model = render(null)
            assertSame(model, render(model))
            val body = when {
                has(1) && has(2) -> 2
                has(1) && !has(4) -> 1
                libraryEmptyStateVisible(has(4), has(1), has(8)) -> 3
                else -> 0
            }
            assertEquals(body, model.body)
            assertEquals(count, model.count)
            assertEquals(count > 0, model.selected)
            assertEquals(count <= 0 && has(512), model.normal(false))
            assertEquals(count > 0 || has(512), model.normal(true))
            assertEquals(has(256), model.incidents)
            assertEquals(has(16) && count == 0 && has(32), model.inlineBack)
            assertEquals(has(16) && count > 0, model.selectionBack)
            assertEquals(has(1024), model.undo)
            if (count > 0) {
                assertEquals(5, model.slot(0))
                assertEquals(if (has(64)) 18 else 22, model.slot(1))
                assertEquals(if (!has(128) || has(64)) 27 else 31, model.slot(2))
            }
        }
    }

    @Test fun popupWaitsForLayoutAndRebindsTheRightTargets() {
        for (flags in 0..63) {
            fun has(bit: Int) = flags and bit != 0
            fun render(previous: RecordingMenu) =
                previous.project(has(1), has(2), has(4), has(8), has(16), has(32))
            val model = render(RecordingMenu.Initial)
            assertSame(model, render(model))
            assertEquals(!has(1), model.hide)
            assertEquals(has(1) && !has(2), model.awaitingLayout)
            assertEquals(has(1) && has(2) && has(4) && !has(8), model.replace)
            if (has(1) && has(2)) for (i in 0..5) {
                val slot = model.slot(i)
                assertEquals(i + 1, slot and 7)
                assertEquals(!has(16) && (i != 4 || has(32)), slot and 8 != 0)
                assertEquals(i == 4, slot and 16 != 0)
            }
        }
    }
}
