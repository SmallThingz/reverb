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
    @Test fun landscapeViewportDoesNotTradeTheLeadingOutlineForVisibleActions() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "rename")
        f.presentRename(246, outline = 210)
        // The 210px outline fits. Scrolling to the end of the 272px slot would clip it.
        f.view.scrollTo(0, f.origin)
        f.presentRename(246, width = 399, outline = 210)
        assertEquals(f.origin, f.view.scrollY)
        f.view.scrollTo(0, f.origin + 140)
        f.presentRename(246, width = 401, outline = 210)
        assertEquals(f.origin, f.view.scrollY)
    }

    @Test fun exactFitRevealsBothFieldAndActionsFromAbove() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "rename")
        f.presentRename(168)
        assertEquals(f.origin, f.view.scrollY)
        assertEquals(f.origin + 168, f.view.scrollY + f.view.height)
    }

    @Test fun outlineTallerThanTheViewportRevealsEditorContentWithoutPanningTheWindow() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "rename")
        f.presentRename(80)
        f.view.scrollTo(0, f.origin + 140)
        f.presentRename(80, width = 401)
        // The 106px outline does not fit; the 64px editing region starts at 42.
        assertEquals(f.origin + 42, f.view.scrollY)
    }

    @Test fun fittingHeaderKeepsItsWholeOutlineAndPadding() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "rename")
        f.presentRename(600)
        f.view.scrollTo(0, f.origin + 140)
        f.presentRename(600, width = 401)
        assertEquals(f.origin, f.view.scrollY)
    }

    @Test fun oversizedHeaderRevealsTheFieldUnlessValidationNeedsBottomActions() = LibraryRevealFixture().use { f ->
        f.library.menu(f.library.b, "rename")
        f.presentRename(142)
        f.view.scrollTo(0, f.origin + 140)
        f.presentRename(142, width = 401)
        assertEquals(f.origin, f.view.scrollY)
        val field = f.library.page().items.single { it.id.endsWith(".name-edit") }
        f.library.tap(field.id, "bad/name")
        f.library.tap(f.library.page().items.single { it.id.endsWith(".save") && it.enabled }.id)
        assertNotNull(f.library.page().items.single { it.id == field.id }.validationError)
        val previous = f.placements
        f.presentRename(0)
        assertEquals(previous, f.placements)
        f.presentRename(142)
        assertEquals(f.origin + 56, f.view.scrollY)
    }
}
