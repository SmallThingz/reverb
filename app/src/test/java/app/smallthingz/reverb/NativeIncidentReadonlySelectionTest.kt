package app.smallthingz.reverb

import android.app.Application
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import kotlinx.coroutines.CompletableDeferred

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeIncidentReadonlySelectionTest {
    @Test fun retainedOccurrencesCannotBeActivatedWhileSelectingWithoutMutationAdmission() {
        NativeIncidentsOwnerFixture().use { f ->
            val records = listOf(RecordingIncident(10_000L), RecordingIncident(20_000L))
            val (a, b) = records.map { "row." + recordingIncidentPresentationKey(it) }
            f.store.records = records
            f.open()
            f.tap("selection.start")
            f.tap(a)
            val ready = f.screen.page()
            assertTrue(ready.items.single { it.id == a }.checked)
            assertTrue(ready.items.single { it.id == b }.enabled)
            fun failRead() {
                val previous = f.history.controller.state.history
                f.store.pending = CompletableDeferred<Unit>().apply {
                    completeExceptionally(IOException("synthetic unavailability"))
                }
                f.store.revisions.value++
                f.idle() // host.invalidate counts only: no new form publication
                val state = f.history.controller.state
                assertEquals(IncidentHistoryLoadStatus.UNAVAILABLE, state.status)
                assertSame(previous, state.history)
            }
            failRead()
            f.screen.action(b, "true") // Previously enabled READY form is still installed.
            fun assertReadOnlySelection() {
                val page = f.screen.page()
                val rows = page.items.filter { it.id == a || it.id == b }
                assertEquals(2, rows.size)
                assertFalse(rows.any { it.enabled })
                assertEquals(listOf(a), rows.filter { it.checked }.map { it.id })
                assertFalse(page.items.single { it.id == "selection.delete" }.enabled)
                assertFalse(page.items.single { it.id == "selection.all" }.enabled)
                assertTrue(page.items.single { it.id == "selection.exit" }.enabled)
                assertFalse(page.items.any { it.id.startsWith("detail.") || it.id.startsWith("copy.") })
                assertNull(page.anchoredMenu)
                assertNull(page.sheet)
            }
            assertReadOnlySelection()
            f.screen.action(a, "false") // Disabled current form must not act either.
            assertReadOnlySelection()

            f.store.pending = null
            f.publish(records)
            val recovered = f.screen.page()
            assertTrue(recovered.items.single { it.id == a }.enabled)
            assertTrue(recovered.items.single { it.id == b }.enabled)
            f.tap(b)
            assertEquals(setOf(a, b), f.screen.page().items.filter { it.checked }.map { it.id }.toSet())

            failRead()
            f.tap("selection.exit")
            val ordinary = f.screen.page()
            assertFalse(ordinary.items.any { it.id == "selection.exit" })
            val exited = ordinary.items.filter { it.id == a || it.id == b }
            assertEquals(2, exited.size)
            assertTrue(exited.all { it.enabled && !it.checked })
            assertTrue(f.screen.saveState().getStringArrayList("selection").isNullOrEmpty())
            assertNull(ordinary.anchoredMenu)
            assertNull(ordinary.sheet)
            assertTrue(f.store.deletions.isEmpty())
        }
    }
}
