package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter

import android.app.Application
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.lifecycle.LifecycleRegistry
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryControllerLifetimeTest {
    private val foreign = RecordingEntity("content://media/external/audio/media/1", "one.wav", "audio/wav",
        1L, 1000L, 32044L, "PCM", RecordingStorageType.MEDIASTORE, MEDIA_STORE_DIRECTORY_ID,
        providerRecordingIdentity(RecordingStorageType.MEDIASTORE, "content://media/external/audio/media/1", 32044L, revisionToken = 1L))
    private val writable = foreign.copy(id = "content://media/external/audio/media/2", displayName = "two.wav",
        fileIdentity = providerRecordingIdentity(foreign.storageType, "content://media/external/audio/media/2",
            foreign.sizeBytes, revisionToken = 2L))
    private val file = foreign.copy(id = "/synthetic/local.wav", displayName = "local.wav", storageType = RecordingStorageType.FILE)
    private val sibling = file.copy(id = "/synthetic/other.wav", displayName = "other.wav")

    private fun partition(rows: List<RecordingEntity>): RecordingDeletionPlan {
        val (prompt, direct) = rows.partition { it == foreign }
        return RecordingDeletionPlan(direct, prompt.map {
            RecordingDeletionConsentTarget(it, PendingDeletionIntent(it.id, it.sizeBytes, "01".repeat(32), false))
        })
    }

    @Test fun consentOnlySelectionSkipsUndoAndWritableMediaOffersUndo() {
        for (row in listOf(foreign, writable)) Fixture().use { f ->
            f.selectDelete(row)
            if (row == foreign) {
                assertEquals(listOf(foreign), f.prompted)
                assertNull(f.undo())
                assertNull(f.deadline)
            } else {
                assertTrue(f.prompted.isEmpty())
                f.tap(checkNotNull(f.undo()))
            }
            f.screen.stop()
            assertTrue(f.submitted.isEmpty())
        }
    }

    @Test fun immediatePromptPreservesExistingUndoAndOnlyAddsNewDirectSiblings() {
        for (siblings in listOf(emptyList(), listOf(writable, sibling))) Fixture().use { f ->
            f.selectDelete(file)
            val earlier = checkNotNull(f.undo())
            val stale = f.selectDelete(*(siblings + foreign).toTypedArray())
            f.screen.action(stale, "")
            val current = checkNotNull(f.undo())
            assertEquals(siblings.isEmpty(), earlier == current)
            assertEquals(listOf(foreign), f.prompted)
            assertEquals(listOf(file) + siblings, f.pending())
            assertNull(f.deadline)
            f.activity.pause().stop()
            f.screen.stop()
            f.prompt.complete(Unit)
            f.idle()
            assertTrue(f.submitted.isEmpty())
            assertNull(f.deadline)
            f.activity.restart().start()
            f.screen.start()
            f.activity.resume()
            f.idle()
            assertTrue(checkNotNull(f.deadline).isActive)
            f.tap(current)
            f.screen.close()
            assertTrue(f.submitted.isEmpty())
        }
    }

    @Test fun stoppedOrDisposedConsentCheckKeepsExactlyOneOwnerForEachAcceptedTarget() {
        for (dispose in listOf(false, true)) Fixture().use { f ->
            val plan = CompletableDeferred<RecordingDeletionPlan>()
            f.plan = { plan.await() }
            val stale = f.selectDelete(foreign, writable)
            f.catalog = listOf(foreign.copy(fileIdentity = "replacement"), writable)
            f.screen.action(stale, "")
            assertEquals(listOf(listOf(foreign, writable)), f.planned)
            if (dispose) f.screen.close() else f.screen.stop()
            assertTrue(f.submitted.isEmpty())
            assertTrue(f.prompted.isEmpty())
            plan.complete(partition(listOf(foreign, writable)))
            f.idle()
            f.screen.close()
            assertEquals(listOf(foreign), f.prompted)
            assertEquals(listOf(listOf(writable)), f.submitted)
        }
    }

    @Test fun reopenedDirectTargetsStayPendingUntilTheirBackgroundReceiptSettles() = Fixture().use { f ->
        val plan = CompletableDeferred<RecordingDeletionPlan>()
        f.plan = { plan.await() }
        val accepted = listOf(file, writable)
        val ids = accepted.map { f.row(it).id }
        assertEquals(accepted.size, ids.toSet().size)
        f.selectDelete(file)
        val stale = f.selectDelete(writable)
        f.screen.stop()
        f.screen.start()
        plan.complete(partition(listOf(writable)))
        f.idle()
        assertEquals(listOf(accepted), f.submitted)
        assertEquals(accepted, f.pending())
        f.screen.action(stale, "")
        assertEquals(listOf(listOf(writable)), f.planned)
        assertFalse(f.receipt.isCompleted)
        assertTrue(checkNotNull(f.screen.page().libraryWindow).slots.none { it.id in ids })
        assertTrue(f.receipt.complete(RecordingDeletionBatchResult(listOf(false, false), false)))
        f.idle()
        assertTrue(f.pending().isEmpty())
        assertTrue(f.deletion.acceptsDeletions)
        for ((row, id) in accepted.zip(ids)) {
            val window = checkNotNull(f.screen.page().libraryWindow)
            val slot = window.slots.indexOfFirst { it.id == id && it.kind == "library-recording" }
            assertTrue("Missing restored slot for ${row.id} ($id): ${window.slots}", slot >= 0)
            window.request(window.revision, slot, slot + 1)
            f.idle()
            val page = f.screen.page()
            val visible = checkNotNull(page.libraryWindow)
            assertTrue(id, slot in visible.first until visible.endExclusive)
            assertEquals(slot, visible.itemRows[id])
            val survivor = page.items.single { it.id == id && it.kind == "library-recording" }
            assertEquals(row.displayName, survivor.label)
            assertTrue(id, survivor.enabled)
        }
        f.screen.close()
        assertEquals(listOf(accepted), f.submitted)
    }

    @Test
    @Config(shadows = [JournalHostIoShadow::class])
    fun mixedUndoPublicationCloseOrFailureRetainsExactlyOneDirectOwner() {
        for (close in listOf(false, true)) for (observeUndo in listOf(false, true)) Fixture().use { f ->
            val app = f.activity.get().application
            val previousRoot = ServiceStateOsShadow.fixtureRoot
            ServiceStateOsShadow.fixtureRoot = checkNotNull(app.filesDir.parentFile).canonicalFile.toPath()
            val failure = IOException("Mixed Library Undo publication: close=$close undo=$observeUndo")
            val description = unexpectedErrorIncidentDescription("Library Undo publication", failure)
            val history = File(app.noBackupFilesDir, "recording-incidents.bin")
            fun incidents() = DataInputStream(history.inputStream().buffered()).use {
                readIncidentPayloadExact(it, "Library Undo incident history", RecordingIncidentStore::readHistoryPayload)
            }.filter { !it.deleted && it.description == description }
            val before = RecordingIncidentStore.historyRevision.value
            val syncs = JournalHostIoShadow.directorySyncAttempts
            var throws = 0
            try {
                f.invalidate = {
                    val items = f.screen.page().items
                    if (if (observeUndo) items.any { it.id.endsWith(".undo") }
                        else items.none { it.label == writable.displayName && it.kind.startsWith("library-recording") }) {
                        f.invalidate = {}
                        assertEquals(listOf(writable), f.pending())
                        throws++
                        if (close) f.screen.close()
                        throw failure
                    }
                }
                f.selectDelete(foreign, writable)
                assertEquals(1, throws)
                assertEquals(listOf(foreign), f.prompted)
                if (close) assertEquals(listOf(listOf(writable)), f.submitted)
                else {
                    assertTrue(f.submitted.isEmpty())
                    assertNull(f.deadline)
                }
                assertTrue(f.prompt.complete(Unit))
                f.idle()
                if (!close) {
                    assertTrue(checkNotNull(f.deadline).isActive)
                    f.screen.close()
                }
                assertEquals(listOf(listOf(writable)), f.submitted)
                assertFalse(f.prompt.isCancelled)
                runBlocking { withTimeout(5000) {
                    RecordingIncidentStore.historyRevision.first { it > before && incidents().isNotEmpty() }
                } }
                assertEquals(RecordingIncidentKind.UNEXPECTED_ERROR, incidents().single().kind)
                assertTrue(JournalHostIoShadow.directorySyncAttempts > syncs)
            } finally {
                ServiceStateOsShadow.fixtureRoot = previousRoot
            }
        }
    }

    @Test fun failedPermissionPlanningRestoresEarlierUndoOrHandsItOffOnceAfterClose() {
        for (dispose in listOf(false, true)) Fixture().use { f ->
            val plan = CompletableDeferred<RecordingDeletionPlan>()
            f.plan = { plan.await() }
            f.selectDelete(file)
            val window = checkNotNull(f.undo())
            val previous = checkNotNull(f.deadline)
            f.selectDelete(writable)
            assertTrue(previous.isCancelled)
            if (dispose) f.screen.close()
            plan.completeExceptionally(IOException("Permission check unavailable"))
            f.idle()
            assertTrue(f.prompted.isEmpty())
            if (dispose) assertEquals(listOf(listOf(file)), f.submitted)
            else {
                val next = checkNotNull(f.deadline)
                assertNotSame(previous, next)
                assertTrue(next.isActive)
                f.screen.page().sheet?.dismissId?.let { f.screen.action(it, "") }
                f.tap(window)
                assertTrue(next.isCancelled)
                assertTrue(f.pending().isEmpty())
                f.screen.close()
                assertTrue(f.submitted.isEmpty())
            }
        }
    }

    @Test fun stopHandsOffAcceptedTargetsDespiteUndoRendererFailureAndReceiptSurvivesClose() = Fixture().use { f ->
        f.selectDelete(file)
        val deadline = checkNotNull(f.deadline)
        val failure = IllegalStateException("Library rendering observer retirement")
        f.onClockClose { throw failure }
        assertSame(failure, assertThrows(IllegalStateException::class.java) { f.screen.stop() })
        assertTrue(deadline.isCancelled)
        assertTrue(f.deletion.committedInBackground)
        assertEquals(listOf(listOf(file)), f.submitted)
        f.screen.close()
        assertFalse(f.receipt.isCancelled)
        assertTrue(f.receipt.complete(RecordingDeletionBatchResult(listOf(true), false)))
        f.idle()
        assertEquals(listOf(listOf(file)), f.submitted)
        assertEquals(f.baselineObservers, f.observerCount)
    }

    @Test
    @Config(shadows = [RangeMathLoaderShadow::class, RangeMathRasterShadow::class, InlineRangeLayersShadow::class],
        instrumentedPackages = ["app.smallthingz.reverb.ReverbAndroidRuntime", "app.smallthingz.nativecomponents.reverb.NativeLibraryRaster",
            "app.smallthingz.nativecomponents.reverb.RangeLayers"])
    fun bindCannotInstallSuccessorsAfterCleanupCallbacksReentrantlyCloseOwner() {
        for (stage in listOf("clock", "request", "undo", "refresh")) Fixture().use { f ->
            var calls = 0
            val oldWatch = checkNotNull(f.watch)
            var retiredScan: Job? = null
            var retiredWatch: Job? = null
            val close = {
                f.invalidate = {}
                calls++
                f.screen.close()
                retiredScan = f.scan
                retiredWatch = f.watch
                f.screen.start()
            }
            when (stage) {
                "clock" -> {
                    f.onClockClose(close)
                    f.screen.stop()
                }
                "request" -> {
                    f.current = false
                    f.screen.openSavedRecording(RecordingPlaybackRequest("late", foreign.id, foreign.storageType, foreign.fileIdentity), close)
                    f.screen.stop()
                }
                "undo" -> {
                    f.invalidate = { if (f.undo() != null) close() }
                    f.selectDelete(file)
                    assertEquals(listOf(listOf(file)), f.submitted)
                }
                "refresh" -> {
                    f.screen.stop()
                    f.invalidate = close
                    f.screen.start()
                }
            }
            f.idle()
            assertEquals(stage, 1, calls)
            assertTrue(oldWatch.isCancelled)
            assertTrue(f.scopeJob.isCancelled)
            assertEquals(f.baselineObservers, f.observerCount)
            assertFalse("A successor scan is active after $stage", f.scan?.isActive == true)
            assertFalse("A successor collector is active after $stage", f.watch?.isActive == true)
            assertTrue(f.scan == null || f.scan === retiredScan)
            assertTrue(f.watch == null || f.watch === retiredWatch)
            val before = f.publications
            f.screen.start()
            f.activity.pause().resume()
            f.idle()
            assertEquals(before, f.publications)
            assertFalse(f.watch?.isActive == true)
        }
        for (interruption in listOf("stop", "close", "refresh")) {
            interruptRefresh(interruption, automaticWaveform = true)
            interruptRefresh(interruption, automaticWaveform = false)
        }
        interruptRefresh("replace row", automaticWaveform = true)
    }

    private fun interruptRefresh(interruption: String, automaticWaveform: Boolean) {
        val decoder = ArrayDeque<Runnable>()
        val heldIo = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { decoder.addLast(block) }
        }
        val playback = if (automaticWaveform) RecordingPlaybackState(recording = file, prepared = true,
            playing = true, wantsPlayback = true, durationMillis = 1000) else RecordingPlaybackState()
        // Keep the failed job in the initial catalog until the screen closes. Adding or removing
        // it from a live screen would independently request a catalog refresh.
        val retryJob = if (automaticWaveform) null else PendingSave(
            "lifetime-recovery-" + java.util.UUID.randomUUID(), "Failed save", 1L, 1L, SavePhase.FAILED)
        try {
            retryJob?.let { DurableSaveJobs.publish(it) }
            Fixture(MutableStateFlow(playback), heldIo).use { f ->
                val first = f.range
                val initialLoad = if (automaticWaveform) {
                    val mount = FrameLayout(f.activity.get())
                    val range = checkNotNull(first)
                    assertFalse(range.view.isAttachedToWindow)
                    assertNull(ReflectionHelpers.getField<Job?>(range, "load"))
                    assertTrue(decoder.isEmpty())
                    f.activity.get().setContentView(mount)
                    RangeViewSlots.mount(mount, range.id, 0, 0, 300, 72)
                    assertTrue(range.view.isAttachedToWindow)
                    assertEquals(file, range.row)
                    val load = checkNotNull(ReflectionHelpers.getField<Job?>(range, "load"))
                    assertTrue(range.loadingWaveform && load.isActive)
                    assertEquals(1, decoder.size)
                    load
                } else null

                val reply = CompletableDeferred<List<RecordingEntity>>()
                val reads = mutableListOf<Job>()
                f.readCatalog = {
                    reads += checkNotNull(currentCoroutineContext()[Job])
                    reply.await()
                }
                val initialScan = checkNotNull(f.scan)
                assertTrue(initialScan.isCompleted && !initialScan.isCancelled)
                var outer: Job? = null
                var nested: Job? = null
                var replacementLoad: Job? = null
                var calls = 0
                val reenter = {
                    calls++
                    outer = checkNotNull(f.scan)
                    f.invalidate = {}
                    when (interruption) {
                        "stop" -> f.screen.stop()
                        "close" -> f.screen.close()
                        else -> {
                            if (interruption == "replace row") {
                                assertTrue(f.screen.back())
                                // A manual expansion already owns its waveform. An old refresh must
                                // never transfer the previous automatic row's verification marker here.
                                f.screen.action(f.row(sibling).id, "")
                                val replacement = checkNotNull(f.range)
                                assertEquals(sibling, replacement.row)
                                replacementLoad = ReflectionHelpers.getField(replacement, "load")
                                assertTrue(checkNotNull(replacementLoad).isActive)
                            }
                            f.screen.restoreState(Bundle())
                            nested = checkNotNull(f.scan)
                        }
                    }
                }

                if (automaticWaveform) {
                    f.invalidate = {
                        // The real range clears its job before publishing the revocation inline.
                        if (!checkNotNull(first).loadingWaveform && checkNotNull(initialLoad).isCancelled) reenter()
                    }
                    f.screen.restoreState(Bundle())
                } else {
                    val registration = Any()
                    DurableSaveJobs.setRecoveryRequest(registration) {
                        DurableSaveJobs.clearRecoveryRequest(registration)
                        reenter()
                    }
                    try {
                        f.tap("library.refresh")
                    } finally {
                        DurableSaveJobs.clearRecoveryRequest(registration)
                    }
                }
                f.idle()
                assertEquals(interruption, 1, calls)
                val retired = checkNotNull(outer)
                assertNotSame(initialScan, retired)
                assertTrue(retired.isCancelled)
                if (interruption == "stop" || interruption == "close") {
                    assertNull(f.scan)
                    assertNull(f.watch)
                    assertNull(f.range)
                    assertNull(f.awaitingWaveform)
                    assertTrue(reads.isEmpty())
                    assertEquals(interruption == "close", f.scopeJob.isCancelled)
                } else {
                    val current = checkNotNull(nested)
                    assertSame(current, f.scan)
                    assertNotSame(retired, current)
                    assertTrue(current.isActive)
                    assertEquals(listOf(current), reads)
                    if (interruption == "replace row") assertNull(f.awaitingWaveform)
                    val before = checkNotNull(f.screen.page().libraryWindow)
                    val sections = ReflectionHelpers.getField<List<LibraryListItem>>(f.screen, "sections")
                    val original = sections.withIndex().single { (_, section) ->
                        section is LibraryListItem.Recording && section.recording.id == foreign.id
                    }
                    val foreignSlot = before.slots[original.index]
                    assertEquals("library-recording", foreignSlot.kind)

                    val updated = foreign.copy(displayName = "Nested scan result.wav")
                    assertTrue(reply.complete(listOf(file, sibling, writable, updated)))
                    f.idle()
                    assertTrue(current.isCompleted && !current.isCancelled)
                    val after = checkNotNull(f.screen.page().libraryWindow)
                    val slot = after.slots.withIndex().single { it.value.id == foreignSlot.id }
                    assertEquals("Nested reply placed the renamed recording last", after.slots.lastIndex, slot.index)
                    assertEquals(foreignSlot, slot.value)
                    after.request(after.revision, slot.index, slot.index + 1)
                    f.idle()
                    val page = f.screen.page()
                    val visible = checkNotNull(page.libraryWindow)
                    assertEquals(after.revision, visible.revision)
                    assertEquals(slot.index, visible.first)
                    assertEquals(slot.index + 1, visible.endExclusive)
                    assertEquals(slot.index, visible.itemRows[foreignSlot.id])
                    val renamed = page.items.single { it.id == foreignSlot.id && it.kind == foreignSlot.kind }
                    assertEquals(updated.displayName, renamed.label)
                    assertSame(current, f.scan)
                    assertEquals(listOf(current), reads)
                    if (automaticWaveform) {
                        val live = checkNotNull(f.range)
                        if (interruption == "replace row") assertEquals(sibling, live.row)
                        else assertSame(first, live)
                        val load = ReflectionHelpers.getField<Job>(live, "load")
                        assertTrue(live.loadingWaveform && load.isActive)
                        assertNotSame(initialLoad, load)
                        if (interruption == "replace row") assertSame(replacementLoad, load)
                        assertNull(f.awaitingWaveform)
                    }
                }
            }
        } finally {
            retryJob?.let { DurableSaveJobs.remove(it.id) }
            // Closing the screen cancels each parked decoder before its queued work is drained.
            while (decoder.isNotEmpty()) decoder.removeFirst().run()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun throwingUiCleanupStillRetiresActualControllerScopeCallbacksAndObservers() {
        for (alreadyStopped in listOf(false, true)) Fixture().use { f ->
            val first = IllegalStateException("Rendering clock observer")
            val second = IllegalStateException("Notification request callback")
            val calls = mutableListOf<String>()
            val watch = checkNotNull(f.watch)
            if (alreadyStopped) f.screen.stop()
            f.current = false
            f.screen.openSavedRecording(RecordingPlaybackRequest("closing", foreign.id, foreign.storageType, foreign.fileIdentity)) {
                calls += "request"
                throw second
            }
            if (!alreadyStopped) f.onClockClose { calls += "clock"; throw first }
            val thrown = assertThrows(IllegalStateException::class.java) { f.screen.close() }
            assertSame(if (alreadyStopped) second else first, thrown)
            assertEquals(if (alreadyStopped) emptyList() else listOf(second), thrown.suppressed.toList())
            assertEquals(if (alreadyStopped) listOf("request") else listOf("clock", "request"), calls)
            assertTrue(watch.isCancelled)
            assertTrue(f.scopeJob.isCancelled)
            assertEquals(f.baselineObservers, f.observerCount)
            assertNull(ReflectionHelpers.getField<Any?>(f.screen, "focusObserver"))
            val before = f.publications
            f.screen.close()
            f.screen.start()
            f.idle()
            assertEquals(before, f.publications)
        }
    }

    private inner class Fixture(
        playback: StateFlow<RecordingPlaybackState> = RecordingPlayback.state,
        waveformIo: CoroutineDispatcher = Dispatchers.IO,
    ) : AutoCloseable {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().visible().windowFocusChanged(true)
        private val main = shadowOf(Looper.getMainLooper())
        val observerCount get() = (activity.get().lifecycle as LifecycleRegistry).observerCount
        val baselineObservers = observerCount
        var catalog = listOf(foreign, writable, file, sibling)
        var readCatalog: suspend () -> List<RecordingEntity> = { catalog }
        var plan: suspend (List<RecordingEntity>) -> RecordingDeletionPlan = ::partition
        val planned = mutableListOf<List<RecordingEntity>>()
        val prompted = mutableListOf<RecordingEntity>()
        val submitted = mutableListOf<List<RecordingEntity>>()
        val prompt = CompletableDeferred<Unit>()
        val receipt = CompletableDeferred<RecordingDeletionBatchResult>()
        var invalidate: () -> Unit = {}
        var current = true
        var publications = 0
        private val priorFeedback = AppFeedbackCenter.events.value.map { it.id }.toSet()
        val screen = NativeLibraryScreen(object : NativeScreenHost {
            override val activity = this@Fixture.activity.get()
            override val isCurrentRoute get() = current
            override fun invalidate() { publications++; this@Fixture.invalidate.invoke() }
            override fun navigate(route: String) = error(route)
            override fun previewTheme(mode: AppThemeMode?) = Unit
            override fun launchPicker(code: Int, intent: Intent) = error("Picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Permissions")
        }, knownRecordings = { catalog }, refreshRecordings = { readCatalog() },
            playbackState = playback, openDetail = { context, row, id, scope, changed, failed ->
                NativeLibraryRange(context, row, id, scope, changed, failed, waveformIo)
            },
            planDeletion = { _, rows -> planned.add(rows.toList()); plan(rows) },
            enqueuePrompt = { targets -> prompted += targets.map { it.recording }; prompt },
            stopPlayback = {}, submitDeletion = { _, rows -> submitted.add(rows.toList()); receipt })
        val range get() = ReflectionHelpers.getField<NativeLibraryRange?>(screen, "range")
        val awaitingWaveform get() = ReflectionHelpers.getField<String?>(screen, "waveformAwaitingVerification")
        val deadline get() = ReflectionHelpers.getField<Job?>(screen, "deadline")
        val scan get() = ReflectionHelpers.getField<Job?>(screen, "scan")
        val watch get() = ReflectionHelpers.getField<Job?>(screen, "watch")
        val deletion get() = ReflectionHelpers.getField<LibraryDeletionState>(screen, "deletion")
        val scopeJob get() = checkNotNull(ReflectionHelpers.getField<CoroutineScope>(screen, "scope").coroutineContext[Job])

        init { screen.start(); idle() }

        fun pending() = ReflectionHelpers.getField<List<Any>>(screen, "undo").map {
            ReflectionHelpers.getField<RecordingEntity>(it, "recording")
        }
        fun idle() { main.idle() }
        fun row(row: RecordingEntity) = screen.page().items.single {
            it.kind.startsWith("library-recording") && it.label == row.displayName
        }
        fun undo() = screen.page().items.singleOrNull { it.id.endsWith(".undo") }?.id
        fun tap(id: String, value: String = "") {
            assertTrue(id, screen.page().items.any { it.id == id && it.enabled })
            screen.action(id, value)
            idle()
        }
        fun selectDelete(vararg rows: RecordingEntity): String {
            rows.forEach { tap(row(it).id, "select") }
            val id = "library.selection.delete"
            tap(id)
            return id
        }
        fun onClockClose(after: () -> Unit) {
            val observer = ReflectionHelpers.getField<Closeable>(screen, "clockObserver")
            ReflectionHelpers.setField(screen, "clockObserver", Closeable { observer.close(); after() })
        }
        override fun close() {
            invalidate = {}
            try {
                screen.close()
            } finally {
                prompt.complete(Unit)
                if (!receipt.isCompleted) receipt.complete(RecordingDeletionBatchResult(emptyList(), false))
                idle()
                activity.pause().stop().destroy()
                AppFeedbackCenter.events.value.filterNot { it.id in priorFeedback }.forEach { AppFeedbackCenter.acknowledge(it.id) }
            }
        }
    }
}
