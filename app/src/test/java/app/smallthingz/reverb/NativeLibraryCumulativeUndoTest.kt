package app.smallthingz.reverb

import android.app.Application
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import java.time.Duration
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryCumulativeUndoTest {
    private val a = recording("A")
    private val b = recording("B", foreign = true)
    private val c = recording("C")

    private fun recording(name: String, foreign: Boolean = false) = RecordingEntity(
        id = if (foreign) "content://media/external/audio/media/27" else "/Music/$name.wav",
        displayName = "$name.wav", mimeType = "audio/wav", startedAtMillis = 1000,
        durationMillis = 2000, sizeBytes = 8000, codecSummary = "PCM", directoryId = "Music",
        storageType = if (foreign) RecordingStorageType.MEDIASTORE else RecordingStorageType.FILE,
        fileIdentity = "identity-$name",
    )

    private fun prompt(row: RecordingEntity) = RecordingDeletionConsentTarget(row,
        PendingDeletionIntent(row.id, row.sizeBytes, "admitted", false, row.storageType, fileIdentity = row.fileIdentity))

    private inner class Fixture : AutoCloseable {
        val owner = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
        val main = shadowOf(Looper.getMainLooper())
        val stopped = mutableListOf<RecordingEntity>()
        val planned = mutableListOf<List<RecordingEntity>>()
        val prompts = mutableListOf<List<RecordingDeletionConsentTarget>>()
        val submissions = mutableListOf<List<RecordingEntity>>()
        val receipt = CompletableDeferred<Unit>()
        val classification = CompletableDeferred<RecordingDeletionPlan>()
        var catalog = listOf(a, b, c)
        var nextScan: CompletableDeferred<List<RecordingEntity>>? = null
        var reportedOutcomes: List<Boolean>? = null
        var scanFailure: Exception? = null
        var currentRoute = true
        val screen = NativeLibraryScreen(object : NativeScreenHost {
            override val activity = owner.get()
            override val isCurrentRoute get() = currentRoute
            override fun navigate(route: String) = Unit
            override fun invalidate() = Unit
            override fun previewTheme(mode: AppThemeMode?) = Unit
            override fun launchPicker(code: Int, intent: Intent) = Unit
            override fun requestPermissions(code: Int, names: Array<String>) = Unit
        }, knownRecordings = { catalog },
            refreshRecordings = { scanFailure?.let { throw it }; nextScan?.await() ?: catalog },
            planDeletion = { _, accepted ->
                assertTrue("All targets must stop before storage classification", stopped.containsAll(accepted))
                planned += accepted.toList()
                classification.await()
            }, enqueuePrompt = { targets -> prompts += targets.toList(); receipt }, stopPlayback = { stopped += it },
            submitDeletion = { _, targets ->
                submissions += targets.toList()
                if (reportedOutcomes == null)
                    catalog = catalog.filterNot { row -> targets.any { sameRecordingActionTarget(it, row) } }
                CompletableDeferred(RecordingDeletionBatchResult(reportedOutcomes ?: List(targets.size) { true }, false))
            })

        init {
            grantDeclaredReceiverPermission(owner.get())
            screen.start()
            main.idle()
        }
        fun items() = screen.page().items
        fun undo() = items().single { it.id.endsWith(".undo") }.id
        fun advance(ms: Long) = main.idleFor(Duration.ofMillis(ms))
        fun row(record: RecordingEntity) = items().single { it.kind == "library-recording" && it.label == record.displayName }
        fun showRecording(id: String, record: RecordingEntity): NativeItem {
            val window = requireNotNull(screen.page().libraryWindow)
            val slot = window.slots.indexOfFirst { it.id == id && it.kind == "library-recording" }
            assertTrue("Missing catalog slot for ${record.id}: ${window.slots}", slot >= 0)
            if (slot !in window.first until window.endExclusive) {
                window.request(window.revision, slot, slot + 1)
                main.idle()
            }
            return row(record).also { assertEquals(id, it.id) }
        }

        fun tap(id: String, value: String = "") {
            val page = screen.page()
            assertTrue((page.anchoredMenu?.actions ?: page.items).any { it.id == id && it.enabled })
            screen.action(id, value)
            main.idle()
        }
        fun menu(record: RecordingEntity): String {
            val id = row(record).id
            tap(id, "long-press")
            return "$id.delete"
        }
        fun delete(record: RecordingEntity) {
            tap(menu(record))
            assertNull(screen.page().sheet)
        }
        fun select(vararg rows: RecordingEntity) {
            for (record in rows) tap(row(record).id, "select")
        }

        override fun close() {
            if (!classification.isCompleted) classification.complete(RecordingDeletionPlan(emptyList(), emptyList()))
            receipt.complete(Unit)
            screen.close()
            owner.destroy()
        }
    }

    @Test fun firstMenuTapChoosesAndroidConsentOrUndoAndRejectsAReusedRow() = Fixture().use { f ->
        val stale = f.menu(a)
        val replacement = a.copy(fileIdentity = "other-inode")
        f.catalog = listOf(replacement, b, c)
        f.screen.restoreState(android.os.Bundle())
        f.main.idle()
        f.screen.action(stale, "")
        assertTrue(f.stopped.isEmpty())
        f.delete(replacement)
        val originalUndo = f.undo()
        assertTrue(f.planned.isEmpty())
        f.delete(b)
        assertEquals(listOf(listOf(b)), f.planned)
        f.classification.complete(RecordingDeletionPlan(emptyList(), listOf(prompt(b))))
        f.main.idle()
        assertEquals(listOf(listOf(prompt(b))), f.prompts)
        assertEquals(originalUndo, f.undo())
    }

    @Test fun refreshedReplacementStaysVisibleWhileItsOldIdentityIsInCumulativeUndo() = Fixture().use { f ->
        fun rowIds() = requireNotNull(f.screen.page().libraryWindow).slots
            .filter { it.kind == "library-recording" }.map { it.id }
        // This sibling must keep its row key across a successful rescan. The default
        // foreign B is for consent tests and does not have a verified provider identity.
        val survivor = recording("Unchanged")
        f.catalog = listOf(a, survivor, c)
        f.tap("library.refresh")
        val (oldA, untouched, oldC) = rowIds()
        f.showRecording(oldA, a)
        f.delete(a)
        f.showRecording(oldC, c)
        f.delete(c)
        val undo = f.undo()

        val replacement = a.copy(fileIdentity = "replacement-inode")
        f.catalog = listOf(replacement, survivor, c)
        f.tap("library.refresh")
        val newA = rowIds().first()
        assertNotEquals(oldA, newA)
        assertEquals(listOf(newA, untouched), rowIds())
        assertTrue(f.showRecording(newA, replacement).enabled)

        f.tap(undo)
        assertEquals(listOf(newA, untouched, oldC), rowIds())
        assertTrue(f.submissions.isEmpty())
    }

    @Test fun classificationAcrossOriginalDeadlineHoldsUndoAndOnlyAdmissionsChangeItsId() = Fixture().use { f ->
        f.delete(a)
        val original = f.undo()
        f.advance(3000)
        f.delete(b)
        f.advance(6000)
        assertTrue(f.submissions.isEmpty())
        assertEquals(original, f.undo())
        f.classification.complete(RecordingDeletionPlan(listOf(b), emptyList()))
        f.main.idle()
        val extended = f.undo()
        assertNotEquals(original, extended)
        f.screen.action(original, "")
        f.advance(4499)
        assertEquals(extended, f.undo())
        f.tap(extended)
        f.advance(5000)
        assertTrue(f.submissions.isEmpty())
        assertTrue(f.items().any { it.label == a.displayName })
    }

    @Test fun previousUndoRemainsUsableDuringClassification() = Fixture().use { f ->
        f.delete(a)
        val original = f.undo()
        f.delete(b)
        f.advance(5000)
        f.tap(original)
        f.classification.complete(RecordingDeletionPlan(listOf(b), emptyList()))
        f.main.idle()
        f.screen.stop()
        f.screen.stop()
        assertEquals(listOf(listOf(b)), f.submissions)
    }

    @Test fun malformedReceiptsProtectTheWholeCatalogThroughFailedRefreshUntilReconciliation() {
        for (outcomes in listOf(emptyList(), listOf(true, false))) Fixture().use { f ->
            val rowId = f.row(a).id
            f.reportedOutcomes = outcomes
            f.delete(a)
            f.scanFailure = java.io.IOException("catalog temporarily unavailable")
            if (outcomes.isEmpty()) f.advance(5000) else {
                f.screen.stop()
                f.screen.start()
                f.main.idle()
            }
            assertFalse(f.showRecording(rowId, a).enabled)
            assertTrue(f.items().none { it.id.endsWith(".undo") })
            f.screen.stop()
            f.screen.start()
            f.main.idle()
            assertFalse(f.showRecording(rowId, a).enabled)
            assertEquals(listOf(listOf(a)), f.submissions)
            f.scanFailure = null
            f.tap("library.refresh")
            assertTrue(f.showRecording(rowId, a).enabled)
            assertEquals(listOf(listOf(a)), f.submissions)
        }
    }

    @Test fun rejectedSecondPlanKeepsTheOriginalDeadline() = Fixture().use { f ->
        f.delete(a)
        f.advance(3000)
        f.delete(b)
        f.classification.completeExceptionally(java.io.IOException("Provider unavailable"))
        f.main.idle()
        f.advance(1501)
        assertEquals(listOf(listOf(a)), f.submissions)
    }

    @Test fun realStopDuringClassificationHandsOffBothDirectTargetsOnce() = Fixture().use { f ->
        f.delete(a)
        f.delete(b)
        f.currentRoute = false
        f.screen.stop()
        assertTrue(f.submissions.isEmpty())
        f.classification.complete(RecordingDeletionPlan(listOf(b), emptyList()))
        f.main.idle()
        f.screen.close()
        assertEquals(listOf(listOf(a, b)), f.submissions)
    }

    @Test fun mixedSelectionWaitsForExactReceiptAndResumedHostBeforeUndoExpires() = Fixture().use { f ->
        f.select(a, b)
        f.tap("library.selection.delete")
        assertNull(f.screen.page().sheet)
        assertEquals(listOf(a, b), f.stopped)
        f.classification.complete(RecordingDeletionPlan(listOf(a), listOf(prompt(b))))
        f.main.idle()
        val directUndo = f.undo()
        f.advance(8000)
        assertTrue(f.submissions.isEmpty())
        f.owner.pause().stop()
        f.screen.stop()
        f.receipt.complete(Unit) // A denied prompt settles this exact receipt too.
        f.advance(8000)
        assertTrue(f.submissions.isEmpty())
        f.owner.restart().start()
        f.screen.start()
        f.advance(8000)
        assertTrue(f.submissions.isEmpty())
        f.owner.resume().visible().windowFocusChanged(true)
        f.main.idle()
        assertEquals(directUndo, f.undo())
        f.advance(4501)
        assertEquals(listOf(listOf(a)), f.submissions)
        assertTrue(f.items().any { it.label == b.displayName })
    }

    @Test fun closingWhilePlatformPromptIsOpenHandsOffOnlyDirectSubset() = Fixture().use { f ->
        f.select(a, b)
        f.tap("library.selection.delete")
        f.classification.complete(RecordingDeletionPlan(listOf(a), listOf(prompt(b))))
        f.main.idle()
        f.owner.pause().stop()
        f.screen.stop()
        assertTrue(f.submissions.isEmpty())
        f.screen.close()
        f.receipt.complete(Unit)
        f.advance(8000)
        assertEquals(listOf(listOf(a)), f.submissions)
    }

    @Test fun oldPlaybackScanCannotRestoreAcceptedTargetDuringPlanOrReceipt() = Fixture().use { f ->
        val oldScan = CompletableDeferred<List<RecordingEntity>>()
        f.nextScan = oldScan
        var consumed = 0
        f.screen.openSavedRecording(RecordingPlaybackRequest("requested", b.id, b.storageType, b.fileIdentity)) { consumed++ }
        f.delete(b)
        oldScan.complete(f.catalog)
        f.main.idle()
        assertEquals(0, consumed)
        f.classification.complete(RecordingDeletionPlan(emptyList(), listOf(prompt(b))))
        f.main.idle()
        f.advance(6000)
        assertEquals(0, consumed)
        val fresh = CompletableDeferred<List<RecordingEntity>>()
        f.nextScan = fresh
        f.receipt.complete(Unit)
        f.main.idle()
        assertEquals(0, consumed)
        fresh.complete(listOf(a, c))
        f.main.idle()
        assertEquals(1, consumed)
    }
}
