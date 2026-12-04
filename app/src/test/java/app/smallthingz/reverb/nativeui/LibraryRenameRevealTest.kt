package app.smallthingz.reverb.nativeui

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class LibraryRenameRevealTest {
    @Test fun recordedLandscapeViewportDoesNotTradeTheOutlineForVisibleActions() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "rename")
        f.present(316, 246, rename = true)
        // QA79cbc4: at the header top the outline is already visible. Showing the
        // trailing actions would scroll 70px, clipping 28px from the outline.
        f.view.scrollTo(0, f.origin)
        f.present(316, 246, width = 399, rename = true)
        assertEquals(f.origin, f.view.scrollY)
        f.view.scrollTo(0, f.origin + 140)
        f.present(316, 246, width = 401, rename = true)
        assertEquals(f.origin + 42, f.view.scrollY)
    }

    @Test fun fieldAndActionsShareTheViewportWhenOnlyLeadingPaddingMustScroll() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "rename")
        f.present(316, 280, rename = true)
        assertEquals(f.origin + 36, f.view.scrollY)
        assertTrue(f.view.scrollY <= f.origin + 42)
        assertEquals(f.origin + 316, f.view.scrollY + f.view.height)
    }

    @Test fun outlineTallerThanTheViewportRevealsEditorContentWithoutPanningTheWindow() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "rename")
        f.present(316, 80, rename = true)
        f.view.scrollTo(0, f.origin + 140)
        f.present(316, 80, width = 401, rename = true)
        // The 106px outline does not fit; the 64px editing region starts at 84.
        assertEquals(f.origin + 84, f.view.scrollY)
    }

    @Test fun fittingHeaderKeepsItsWholeOutlineAndPadding() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "rename")
        f.present(316, 600, rename = true)
        f.view.scrollTo(0, f.origin + 140)
        f.present(316, 600, width = 401, rename = true)
        assertEquals(f.origin, f.view.scrollY)
    }

    @Test fun oversizedHeaderRevealsTheFieldUnlessValidationNeedsBottomActions() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "rename")
        f.present(410, 246, rename = true)
        f.view.scrollTo(0, f.origin + 140)
        f.present(410, 246, width = 401, rename = true)
        assertEquals(f.origin + 42, f.view.scrollY)
        val field = f.library.page().items.single { it.id.endsWith(".name-edit") }
        f.library.tap(field.id, "")
        f.library.tap(f.library.page().items.single { it.id.endsWith(".save") }.id)
        assertNotNull(f.library.page().items.single { it.id == field.id }.validationError)
        val previous = f.placements
        f.present(410, 0, rename = true)
        assertEquals(previous, f.placements)
        f.present(410, 246, rename = true)
        assertEquals(f.origin + 164, f.view.scrollY)
    }
}
