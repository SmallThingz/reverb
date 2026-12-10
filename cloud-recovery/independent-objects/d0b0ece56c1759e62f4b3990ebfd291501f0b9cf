package app.smallthingz.reverb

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
class NativeLibraryDetailBackAdmissionTest {
    @Test fun bodyDismissRequiresTheLiveUncoveredLibraryAndLeavesSelectionAlone() = LibraryScreenFixture().use { f ->
        f.catalog = listOf(f.b)
        f.start()
        val slot = checkNotNull(f.page().libraryWindow).slots.single { it.kind == "library-recording" }.id
        f.pageShowingSlot(slot)
        val navigation = listOf("nav:back", "nav:about", "nav:settings")
        fun assertToolbar(enabled: Boolean) {
            val items = f.page().items.filter { it.id in navigation }
            assertEquals(navigation, items.map { it.id })
            assertTrue(items.all { it.enabled == enabled })
            assertEquals(enabled, f.screen.admitsToolbarDismiss())
        }
        assertTrue(f.screen.admitsBodyDismiss())
        assertToolbar(true)
        assertEquals(slot, f.row(f.b).id)
        f.tap(slot, "select")
        assertTrue(f.screen.admitsBodyDismiss())
        assertFalse(f.screen.admitsToolbarDismiss())
        assertTrue(f.page().items.none { it.id in navigation })
        f.tap("library.selection.clear")
        for (mode in listOf("info", "rename")) {
            f.pageShowingSlot(slot)
            f.tap(slot, "long-press")
            assertFalse(f.screen.admitsBodyDismiss())
            assertToolbar(false)
            f.tap("$slot.$mode")
            assertFalse(f.screen.admitsBodyDismiss())
            assertToolbar(false)
            assertTrue(f.screen.back())
            assertTrue(f.screen.admitsBodyDismiss())
            assertToolbar(true)
        }
        f.owner.windowFocusChanged(false)
        f.idle()
        assertFalse(f.screen.admitsBodyDismiss())
        f.owner.windowFocusChanged(true)
        f.idle()
        assertTrue(f.screen.admitsBodyDismiss())
        f.screen.stop()
        assertFalse(f.screen.admitsBodyDismiss())
    }

    @Test fun coveringMenuRetiresItsClaimAndLateCancelLeavesTheFreshClaimAlone() = LibraryScreenFixture().use { f ->
        val original = f.openPlayer()
        val detail = f.details.single()
        val other = f.row(f.b).id
        f.tap(other, "long-press")
        assertNull(f.screen.currentDetailBack())
        val menu = checkNotNull(f.page().anchoredMenu)
        f.tap(checkNotNull(menu.dismissId))

        val fresh = checkNotNull(f.screen.currentDetailBack())
        assertNotSame(original, fresh)
        assertSame(original.view, fresh.view)
        assertEquals(original.rowKey, fresh.rowKey)
        f.screen.cancelDetailBack(original)
        f.screen.commitDetailBack(original)
        assertSame(fresh, f.screen.currentDetailBack())
        assertFalse(detail.closed)
        f.screen.commitDetailBack(fresh)
        assertTrue(detail.closed)
        assertNull(f.screen.saveState().getString("id"))
    }

    @Test fun processMutationAndFocusLossEachRevokeAnOtherwiseUnchangedExpansion() = LibraryScreenFixture().use { f ->
        val first = f.openPlayer()
        val mutation = checkNotNull(recordingMutations.tryBegin(f.a.id))
        try {
            f.idle()
            f.screen.commitDetailBack(first)
            assertFalse(f.details.single().closed)
            assertNull(f.screen.currentDetailBack())
        } finally { recordingMutations.finish(mutation) }
        f.idle()
        val second = checkNotNull(f.screen.currentDetailBack())
        assertNotSame(first, second)
        f.owner.windowFocusChanged(false)
        f.idle()
        assertNull(f.screen.currentDetailBack())
        f.owner.windowFocusChanged(true)
        f.idle()
        f.screen.commitDetailBack(second)
        assertEquals(f.a.id, f.screen.saveState().getString("id"))

        val last = checkNotNull(f.screen.currentDetailBack())
        f.screen.cancelDetailBack(last)
        f.screen.commitDetailBack(last)
        assertFalse(f.details.single().closed)
        assertTrue(f.screen.back())
        assertTrue(f.details.single().closed)
    }

    private fun LibraryScreenFixture.openPlayer(): NativeLibraryDetailBackTarget {
        transport.value = RecordingPlaybackState(recording = a, playing = true, generation = 1)
        start()
        val target = checkNotNull(screen.currentDetailBack())
        assertSame(details.single().view, target.view)
        assertSame(target, screen.currentDetailBack())
        return target
    }
}
