package app.smallthingz.reverb.nativeui

import android.app.Application
import app.smallthingz.nativecomponents.reverb.LibraryDetailMode
import app.smallthingz.reverb.MountedLibraryWindow
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindowState
import android.view.View
import app.smallthingz.reverb.LibraryScreenFixture
import app.smallthingz.reverb.NativeItem
import app.smallthingz.nativecomponents.reverb.NativeLibrarySlot
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindow
import app.smallthingz.nativecomponents.reverb.NativeLibraryWindowHost
import app.smallthingz.reverb.NativePage
import app.smallthingz.reverb.RecordingEntity
import app.smallthingz.reverb.RecordingPlaybackState
import app.smallthingz.reverb.RecordingStorageType
import app.smallthingz.reverb.recordingMutations
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class NativeLibraryListUpdatesTest {
    private fun fixture(test: LibraryScreenFixture.() -> Unit) =
        LibraryScreenFixture(rowIo = Dispatchers.Main.immediate, describeLocation = { _, r -> r.id }).use {
            it.catalog = listOf(it.a, it.b, it.recording("C"))
            it.start()
            it.test()
        }

    private val NativePage.window get() = checkNotNull(libraryWindow)
    private fun NativePage.summaries() = items.filter { it.kind.startsWith("library-recording") }.associateBy { it.id }
    private fun changedRows(old: NativePage, next: NativePage): Set<String> {
        val before = old.summaries()
        val after = next.summaries()
        return (before.keys + after.keys).filterTo(mutableSetOf()) { before[it] != after[it] }
    }
    private fun sameCatalog(old: NativePage, next: NativePage) {
        assertSame(old.window.slots, next.window.slots)
        assertEquals(old.window.revision, next.window.revision)
    }
    private fun LibraryScreenFixture.play(record: RecordingEntity?) {
        transport.value = if (record == null) RecordingPlaybackState() else RecordingPlaybackState(
            recording = record, prepared = true, playing = true, wantsPlayback = true, durationMillis = 2000)
        idle()
    }
    private fun LibraryScreenFixture.expand(record: RecordingEntity) {
        play(record)
        tap(row(record).id)
    }
    private fun LibraryScreenFixture.openMountedTrim(record: RecordingEntity) {
        menu(record, "trim")
        val detail = details.last()
        assertEquals(detail.id, page().items.single { it.kind == "library-range" }.id)
        host.activity.setContentView(detail.view)
        assertTrue(detail.trimming && detail.view.isAttachedToWindow)
    }
    private fun LibraryScreenFixture.closeDetail() = tap(page().items.single { it.id.endsWith(".collapse") }.id)
    private fun LibraryScreenFixture.refresh() = tap("library.refresh")
    private fun NativePage.item(suffix: String) = items.single { it.id.endsWith(".$suffix") }

    @Test fun waveformProofBindsOnlyExpandedOwnerWithoutCatalogWork() {
        LibraryScreenFixture().use { f ->
            val gate = CompletableDeferred<List<RecordingEntity>>()
            f.scanGate = gate
            f.transport.value = RecordingPlaybackState(recording = f.a, playing = true, prepared = true)
            f.start()
            val owner = f.details.single()
            assertFalse(owner.view.isAttachedToWindow)
            f.host.activity.setContentView(owner.view)
            f.idle()
            assertTrue(owner.view.isAttachedToWindow && owner.view.isShown)
            assertEquals(View.VISIBLE, owner.view.windowVisibility)
            val waiting = f.page()
            assertTrue(owner.waveformReads.isEmpty())
            gate.complete(f.catalog)
            f.idle()
            val verified = f.page()
            assertSame(owner, f.details.single())
            assertEquals(listOf(f.a), owner.waveformReads)
            sameCatalog(waiting, verified)
            assertEquals(waiting.summaries(), verified.summaries())
            assertEquals(verified, f.page())
            assertEquals(listOf(f.a), owner.waveformReads)
        }
    }

    @Test fun inlineInfoRetainsItsOwnerlessExpansionWithoutCatalogWork() = fixture {
        val previous = page()
        menu(a, "info")
        mountInfoLocation()
        idle()
        val info = page()
        sameCatalog(previous, info)
        assertTrue(details.isEmpty())
        assertTrue(info.summaries().values.all { !it.enabled })
        assertEquals(a.id, info.item("location").value)
        screen.action(row(b).id, "select")
        assertEquals(info, page())
        tap(info.item("cancel").id)
        assertEquals(previous.summaries(), page().summaries())
        assertTrue(details.isEmpty())
    }

    @Test fun switchingInfoToRenameRestoresOldRowAndReplacesOnlyTheNewHeader() = fixture {
        val initial = page()
        menu(a, "info")
        tap(page().item("cancel").id)
        menu(b, "rename")
        val renamed = page()
        sameCatalog(initial, renamed)
        val anchor = initial.summaries().values.single { it.label == b.displayName }.id
        val stem = anchor.removeSuffix(".open")
        val slot = initial.window.slots.indexOfFirst { it.id == anchor }
        assertTrue(slot >= 0)
        assertEquals(stem, renamed.detailTarget?.key)
        assertEquals(LibraryDetailMode.RENAME, renamed.detailTarget?.mode)
        val replacement = renamed.items.filter { it.id.startsWith("$stem.") }
        assertEquals(listOf("$stem.name-edit", "$stem.cancel", "$stem.save"), replacement.map(NativeItem::id))
        assertTrue(replacement.all { renamed.window.itemRows[it.id] == slot })
        assertEquals(b.displayName.substringBeforeLast('.', b.displayName), replacement.first().value)
        assertFalse(renamed.items.any { it.id.endsWith(".location") })
        assertEquals(row(a).id, initial.summaries().values.single { it.label == a.displayName }.id)
        assertEquals(renamed, page())
        val token = checkNotNull(recordingMutations.tryBegin(b.id))
        try {
            val busy = page()
            assertFalse(busy.item("name-edit").enabled)
            assertEquals(renamed.summaries(), busy.summaries())
            assertEquals(renamed.item("name-edit").id, busy.item("name-edit").id)
        } finally { recordingMutations.finish(token) }
    }

    @Test fun noOpKeepsRevisionAndDoesNotInvalidateRows() = fixture {
        val before = page()
        val host = NativeLibraryWindowHost()
        assertTrue(host.publish(before.window))
        val after = page()
        assertEquals(before, after)
        assertFalse(host.publish(after.window))
        sameCatalog(before, after)
    }

    @Test fun selectionChangesOnlyTheChangedIdsInsideSelectionMode() = fixture {
        val aId = row(a).id
        val bId = row(b).id
        tap(aId, "select")
        val before = page()
        tap(bId)
        tap(aId)
        val after = page()
        sameCatalog(before, after)
        assertEquals(setOf(aId, bId), changedRows(before, after))
        assertEquals(listOf(bId), after.items.filter { it.kind == "library-recording-selected" }.map { it.id })
    }

    @Test fun enteringAndLeavingSelectionModeUpdateEveryVisibleRow() = fixture {
        val initial = page()
        tap(row(a).id, "select")
        for (record in listOf(b, catalog.last())) {
            tap(row(record).id)
            assertEquals("library-recording-selected", row(record).kind)
        }
        tap("library.selection.clear")
        assertEquals(initial.summaries(), page().summaries())
        expand(b)
        assertEquals(listOf(b), details.single().waveformReads)
    }

    @Test fun busyChangesOnlyOldAndNewBlockedRows() = fixture {
        val c = catalog.last()
        val aId = row(a).id
        val bId = row(b).id
        val cToken = checkNotNull(recordingMutations.tryBegin(c.id))
        try {
            val aToken = checkNotNull(recordingMutations.tryBegin(a.id))
            val before = try { page() } finally { recordingMutations.finish(aToken) }
            val bToken = checkNotNull(recordingMutations.tryBegin(b.id))
            try {
                val after = page()
                sameCatalog(before, after)
                assertEquals(setOf(aId, bId), changedRows(before, after))
                assertTrue(after.summaries().getValue(aId).enabled)
                assertFalse(after.summaries().getValue(bId).enabled)
                assertFalse(row(c).enabled)
            } finally { recordingMutations.finish(bToken) }
        } finally { recordingMutations.finish(cToken) }
    }

    @Test fun switchingExpansionInvalidatesBothOldAndNewRows() = fixture {
        val aId = row(a).id
        val bId = row(b).id
        expand(a)
        val first = page()
        expand(b)
        val second = page()
        sameCatalog(first, second)
        assertEquals(setOf(aId, bId), changedRows(first, second))
        assertTrue(details.first().closed)
        assertEquals(listOf(b), details.last().waveformReads)
        assertEquals(b.displayName, second.item("name").label)
    }

    @Test fun sameRecordingNewOwnerAndCollapseStillRefreshTheLease() = fixture {
        expand(a)
        val first = details.single()
        first.loadingWaveform = false
        val before = page()
        val editorKey = checkNotNull(before.item("seek").editorRestoreKey)
        closeDetail()
        assertTrue(first.closed)
        assertFalse(page().items.any { it.kind == "library-range" })
        expand(a)
        assertNotSame(first, details.last())
        assertEquals(listOf(a), details.last().waveformReads)
        details.last().loadingWaveform = false
        val next = page()
        sameCatalog(before, next)
        assertNotEquals(editorKey, checkNotNull(next.item("seek").editorRestoreKey))
        assertEquals(next, page())
        assertEquals(2, details.size)
    }

    @Test fun trimRequestMovesAndClearsOnTheCorrectRows() = fixture {
        openMountedTrim(a)
        val first = details.single()
        val from = page()
        assertEquals(a.displayName, from.item("name").label)
        assertTrue(first.trimming)
        assertTrue(screen.back())
        closeDetail()
        openMountedTrim(b)
        val second = page()
        sameCatalog(from, second)
        assertTrue(first.closed)
        assertEquals(b.displayName, second.item("name").label)
        assertTrue(details.last().trimming)
        assertTrue(screen.back())
        assertFalse(details.last().trimming)
        assertFalse(page().items.any { it.id.endsWith(".end") })
    }

    @Test fun screenActiveRefreshesVisibleRowsIncludingOutgoingLeases() = fixture {
        expand(a)
        val owner = details.single()
        val prior = page()
        screen.stop()
        assertTrue(owner.closed)
        screen.action(prior.item("play").id, "")
        assertEquals(1, details.size)
        play(null)
        start()
        assertTrue(page().summaries().values.all { it.enabled })
        assertTrue(details.all { it.closed })
    }

    @Test fun newCatalogWithSameIdsStillDiffsMetadataAndPreservesTransientState() = fixture {
        val id = row(a).id
        tap(id, "select")
        val old = page()
        val enriched = a.copy(displayName = "Enriched.wav")
        catalog = listOf(enriched, b, catalog.last())
        refresh()
        val next = page()
        assertEquals(setOf(id), changedRows(old, next))
        assertEquals("library-recording-selected", row(enriched).kind)
        assertEquals(a.displayName, old.summaries().getValue(id).label)
    }

    @Test fun delayedCatalogCompletionKeepsInterveningSelectionAndRevokesReplacedRow() = fixture {
        val old = page()
        val aId = row(a).id
        val bId = row(b).id
        val gate = CompletableDeferred<List<RecordingEntity>>()
        scanGate = gate
        refresh()
        tap(bId, "select")
        val selected = page()
        val replacement = a.copy(fileIdentity = "new inode", displayName = "Replacement.wav")
        gate.complete(listOf(b, replacement))
        idle()
        // The listener on the outgoing button can still run before the presentation frame.
        screen.action(aId, "select")
        val current = page()
        assertEquals(listOf(bId), current.summaries().values.filter {
            it.kind == "library-recording-selected"
        }.map { it.id })
        assertNotEquals(aId, row(replacement).id)
        assertEquals(listOf(b.displayName, replacement.displayName), current.summaries().values.map { it.label })
        old.window.request(old.window.revision, 1, 2)
        assertEquals(current.window, page().window)
        assertEquals(a.displayName, selected.summaries().getValue(aId).label)
        tap(row(replacement).id)
        assertEquals(setOf(bId, row(replacement).id), page().items.filter {
            it.kind == "library-recording-selected"
        }.mapTo(mutableSetOf()) { it.id })
    }

    @Test fun simultaneousCatalogAndTransientChangesRetainBothUpdateKinds() = fixture {
        val c = catalog.last()
        val old = page()
        tap(row(c).id, "select")
        val block = checkNotNull(recordingMutations.tryBegin(b.id))
        try {
            catalog = listOf(b, c)
            refresh()
            val next = page()
            assertNotEquals(old.window.revision, next.window.revision)
            assertEquals(old.summaries().keys, changedRows(old, next))
            assertFalse(row(b).enabled)
            assertEquals("library-recording-selected", row(c).kind)
        } finally { recordingMutations.finish(block) }
    }

    @Test fun callerSetMutationCannotRewriteThePreviousSnapshot() = fixture {
        tap(row(a).id, "select")
        val token = checkNotNull(recordingMutations.tryBegin(b.id))
        val frozen = try { page() } finally { recordingMutations.finish(token) }
        tap("library.selection.clear")
        assertEquals("library-recording-selected", frozen.summaries().getValue(row(a).id).kind)
        assertFalse(frozen.summaries().getValue(row(b).id).enabled)
        assertEquals(setOf(row(a).id, row(b).id), changedRows(frozen, page()))
    }

    @Test fun cachedHolderRevisionCannotMistakeAChangedOrClearedBranchForCurrent() = fixture {
        val old = page().window
        catalog = listOf(b)
        refresh()
        val current = page().window
        assertNotEquals(old.revision, current.revision)
        old.request(old.revision, 1, 2)
        assertEquals(current, page().window)
        screen.stop()
        current.request(current.revision, 1, 2)
        assertEquals(current.first, page().window.first)
        start()
        assertEquals(listOf(b.displayName), page().summaries().values.map { it.label })
    }

    @Test fun transientPublicationsNeverReadTheCatalogEvenAtLargeSize() {
        var reads = 0
        var indexedReads = 0
        val slots = object : AbstractList<NativeLibrarySlot>() {
            override val size get() = 100_000.also { reads++ }
            override fun get(index: Int) = NativeLibrarySlot("row.$index", "library-recording").also {
                reads++; indexedReads++
            }
        }
        NativeLibraryWindowState().use { state -> MountedLibraryWindow().use { frame ->
            state.replace(slots)
            val encoder = NativeLibraryWindowHost()
            try {
                fun send(i: Int, checkBudget: Boolean) {
                    val before = reads
                    if (i != state.first || i + 1 != state.endExclusive)
                        assertTrue(state.request(state.revision, i, i + 1))
                    val item = NativeItem("row.$i", "Selected $i", kind = "library-recording-selected")
                    val model = NativeLibraryWindow(state.revision, state.slots, i, i + 1,
                        mapOf(item.id to i), { _, _, _ -> }, {}, state, state.ids)
                    encoder.publish(model)
                    encoder.packet(byteArrayOf(), listOf(item))
                    // Preserve the original packet boundary: not even a size query.
                    if (checkBudget) assertEquals(before, reads)
                    val indexed = indexedReads
                    frame.present(model, listOf(item))
                    // A physical viewport can ask isEmpty(); mounting must not traverse rows.
                    if (checkBudget) assertEquals(indexed, indexedReads)
                }
                send(0, false)
                repeat(100) { send(it, true) }
            } finally { encoder.reset() }
        } }
    }

    @Test fun playbackStartSwitchAndStopInvalidateOnlyOldAndNewRecordingIds() = fixture {
        var old = page()
        val aId = row(a).id
        val bId = row(b).id
        for ((next, affected) in listOf(a to setOf(aId), b to setOf(aId, bId), null to setOf(bId))) {
            play(next)
            val shown = page()
            sameCatalog(old, shown)
            assertEquals(affected, changedRows(old, shown))
            old = shown
        }
    }

    @Test fun sameIdPlaybackReplacementRefreshesThatRowAndCachedRevision() = fixture {
        val aId = row(a).id
        for (replacement in listOf(a.copy(fileIdentity = "replacement"), a.copy(sizeBytes = a.sizeBytes + 1),
            a.copy(storageType = RecordingStorageType.DOCUMENT))) {
            play(a)
            val previous = page()
            play(replacement)
            val after = page()
            sameCatalog(previous, after)
            assertEquals(setOf(aId), changedRows(previous, after))
            val posted = invalidations
            play(replacement.copy())
            assertEquals(posted, invalidations)
            assertEquals(after, page())
        }
    }

    @Test fun playbackOnlyUpdatePreservesEditorSelectionTrimAndOwnerIdentity() = fixture {
        for (mode in listOf("trim", "select", "info", "rename")) {
            play(null)
            when (mode) {
                "select" -> tap(row(a).id, "select")
                "trim" -> openMountedTrim(a)
                else -> menu(a, mode)
            }
            val before = page()
            val owner = details.lastOrNull()
            play(b)
            val after = page()
            sameCatalog(before, after)
            val bId = row(b).id
            assertEquals(setOf(bId), changedRows(before, after))
            assertEquals(before.items.filterNot { it.id == bId }, after.items.filterNot { it.id == bId })
            assertSame(owner, details.lastOrNull())
            assertTrue(screen.back())
            if (mode == "trim") closeDetail()
        }
    }

    @Test fun playbackPayloadNeverTraversesCatalogAndNoOpKeepsCachedRevision() = fixture {
        val old = page()
        val playing = NativeLibraryWindowState().use { state -> MountedLibraryWindow().use { frame ->
            var sealed = false
            var inPacket = false
            val original = old.window.slots
            val guarded = object : AbstractList<NativeLibrarySlot>() {
                override val size get() = original.size.also { check(!sealed || !inPacket) }
                override fun get(index: Int) = original[index].also { check(!sealed) }
                override fun equals(other: Any?): Boolean { check(!sealed); return super.equals(other) }
            }
            state.replace(guarded)
            if (old.window.first != state.first || old.window.endExclusive != state.endExclusive)
                assertTrue(state.request(state.revision, old.window.first, old.window.endExclusive))
            fun bound(page: NativePage) = page.window.copy(source = state, revision = state.revision,
                slots = state.slots, orderedIds = state.ids)
            frame.present(bound(old), old.items)
            sealed = true
            play(a)
            val playing = page()
            sameCatalog(old, playing)
            inPacket = true
            try {
                assertFalse(frame.host.publish(bound(playing)))
                assertEquals(4, frame.host.packet(byteArrayOf(), playing.items).first().toInt())
            } finally { inPacket = false }
            frame.present(bound(playing), playing.items)
            sealed = false // Teardown is outside the playback publication budget.
            playing
        } }
        val before = invalidations
        play(a.copy())
        transport.value = transport.value.copy(positionMillis = 500)
        idle()
        assertEquals(before, invalidations)
        assertEquals(playing, page())
        play(b)
        assertEquals(setOf(row(a).id, row(b).id), changedRows(playing, page()))
    }

    @Test fun bindingRevisionStillAdvancesForOwnerCatalogAndOtherPresentationChanges() = fixture {
        val publications = mutableListOf(page())
        fun publish() {
            val updated = page()
            assertNotEquals(publications.last(), updated)
            assertEquals(updated, page())
            publications += updated
        }
        tap(row(a).id, "select"); publish()
        tap("library.selection.clear"); publish()
        menu(a, "info"); publish()
        tap(page().item("cancel").id); publish()
        menu(b, "rename"); publish()
        tap(page().item("cancel").id); publish()
        openMountedTrim(b); publish()
        assertTrue(screen.back()); publish()
        closeDetail(); publish()
        val old = publications.last().window
        catalog = listOf(b)
        refresh(); publish()
        assertNotEquals(old.revision, publications.last().window.revision)
    }
}
