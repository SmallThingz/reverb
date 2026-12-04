package app.smallthingz.reverb.nativeui

import android.app.Application
import android.widget.FrameLayout
import android.widget.TextView
import app.smallthingz.reverb.*
import java.io.DataInputStream
import java.io.IOException
import java.util.IdentityHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryProgressWorkTest {
    private val job = PendingSave("progress-work", "Saving", 1000, 2000, SavePhase.SAVING, 0f)
    private val second = job.copy(id = "progress-work-second", displayName = "Second", startedAtMillis = 999)
    private val jobId = "save-job:" + job.id
    private val secondId = "save-job:" + second.id
    private val retry = "save-jobs-retry"
    private val recovery = "save-job-recovery"
    private val locations = mutableListOf<RecordingEntity>()

    private fun fixture(count: Int, seed: Boolean = true, start: Boolean = true,
                        test: LibraryScreenFixture.() -> Unit) {
        DurableSaveJobs.recovered()
        try {
            if (seed) DurableSaveJobs.publish(job)
            LibraryScreenFixture(rowIo = Dispatchers.Main.immediate, describeLocation = { _, row ->
                locations += row
                row.id
            }).use {
                it.catalog = List(count) { i -> it.recording("Track-$i") }
                if (start) {
                    it.start()
                    val size = it.page().window.slots.size
                    if (size > 0) it.show(0, minOf(32, size))
                }
                it.test()
            }
        } finally {
            for (owned in listOf(job, second)) {
                if (DurableSaveJobs.state.value.any { it.id == owned.id && it.publishedRecordingId != null })
                    DurableSaveJobs.publish(owned)
                DurableSaveJobs.remove(owned.id)
            }
            DurableSaveJobs.recovered()
        }
    }

    private val NativePage.window get() = checkNotNull(libraryWindow)
    private fun NativePage.summaries() = items.filter { it.kind.startsWith("library-recording") }
    private fun NativePage.item(id: String) = items.single { it.id == id }
    private fun NativePage.field(suffix: String) = items.single { it.id.endsWith(".$suffix") }
    private fun LibraryScreenFixture.publish(next: PendingSave) {
        DurableSaveJobs.publish(next)
        idle()
    }
    private fun LibraryScreenFixture.show(first: Int, end: Int): NativePage {
        val current = page().window
        current.request(current.revision, first, end)
        return page().also {
            assertEquals(first, it.window.first)
            assertEquals(end, it.window.endExclusive)
        }
    }
    private fun LibraryScreenFixture.percent(sample: Float): String {
        val context = host.activity
        return context.getString(R.string.save_job_progress, context.getString(R.string.save_job_materializing),
            (sample * 100).toInt())
    }
    private fun LibraryScreenFixture.play(record: RecordingEntity?) {
        transport.value = if (record == null) RecordingPlaybackState() else RecordingPlaybackState(
            recording = record, prepared = true, playing = true, wantsPlayback = true, durationMillis = 2000)
        idle()
    }

    // Observe the screen's own finished section entries and lookup table. Packet equality alone
    // cannot detect rebuilding both and throwing the equal result away in WindowState.replace.
    private fun NativeLibraryScreen.field(name: String) = javaClass.getDeclaredField(name).apply { isAccessible = true }
    private fun NativeLibraryScreen.stored(name: String): Any = field(name).get(this)
    private class RecordingLookups(index: Map<String, Any>) : Map<String, Any> by index {
        private val source = index
        var reads = 0
        override fun get(key: String): Any? {
            reads++
            return source[key]
        }
    }
    @Suppress("UNCHECKED_CAST")
    private fun LibraryScreenFixture.sections() = screen.stored("sections") as List<LibraryListItem>
    private fun LibraryScreenFixture.finished() = sections().filter {
        it is LibraryListItem.Header || it is LibraryListItem.Recording
    }

    // Pass through the real screen's descriptors, preserving reference changes between frames.
    // This also exposes descriptor traversal by the measured position/restore path.
    private class Packets {
        val host = NativeLibraryWindowHost()
        var reads = 0
        var replacements = 0
        private var submitted: List<NativeLibrarySlot>? = null
        private val observations = IdentityHashMap<List<NativeLibrarySlot>, List<NativeLibrarySlot>>()

        // The wire encoder recognizes a retained finished segment by reference. Preserve
        // that boundary and observe the actual source list only when the encoder reads it.
        private fun observe(slots: List<NativeLibrarySlot>): List<NativeLibrarySlot> = observations.getOrPut(slots) {
            if (slots is NativeLibrarySegments<NativeLibrarySlot>) {
                NativeLibrarySegments(observe(slots.prefix), observe(slots.finished))
            } else object : AbstractList<NativeLibrarySlot>() {
                override val size get() = slots.size
                override fun get(index: Int) = slots[index].also { reads++ }
            }
        }

        private fun DataInputStream.checkKinds(slots: List<NativeLibrarySlot>) {
            assertEquals(slots.size, readInt())
            for (slot in slots) {
                val kind = when (slot.kind) {
                    "heading" -> 1
                    "text", "edit" -> 2
                    "library-range" -> 3
                    else -> 0
                }
                assertEquals(slot.id, kind, readUnsignedByte())
            }
        }

        fun send(page: NativePage): Int {
            val window = checkNotNull(page.libraryWindow)
            val slots = window.slots
            host.publish(window.copy(slots = observe(slots)))
            val bytes = host.packet(byteArrayOf(), page.items)
            val mode = DataInputStream(bytes.inputStream()).use { input ->
                val mode = input.readUnsignedByte()
                when (mode) {
                    1 -> assertSame(submitted, slots)
                    2 -> {
                        replacements++
                        input.checkKinds(slots)
                    }
                    3 -> {
                        val previous = submitted as NativeLibrarySegments<NativeLibrarySlot>
                        val next = slots as NativeLibrarySegments<NativeLibrarySlot>
                        assertSame(previous.finished, next.finished)
                        assertEquals(previous.prefix.size, input.readInt())
                        input.checkKinds(next.prefix)
                    }
                    else -> fail("Unexpected catalog packet mode $mode")
                }
                for (item in page.items) {
                    assertEquals(item.id, window.itemRows[item.id]?.plus(1) ?: 0, input.readInt())
                }
                assertEquals(-1, input.read())
                mode
            }
            host.presented()
            submitted = slots
            return mode
        }
    }

    @Test fun progressTopologyGuardRejectsOtherStateAndCatalogChanges() = fixture(100) {
        val target = catalog.first()
        val id = row(target).id
        val initial = page()
        val packets = Packets()
        assertEquals(2, packets.send(initial))
        val initialJob = initial.item(jobId)
        val saving = host.activity.getString(R.string.save_job_materializing)
        assertEquals(SavePhase.SAVING, initialJob.saveJobPhase)
        assertEquals(saving, initialJob.saveJobStatus)
        val posted = invalidations
        publish(job.copy(progress = .1f))
        val progress = page()
        assertEquals(initialJob.copy(value = percent(.1f)), progress.item(jobId))
        assertEquals(initial.items.filterNot { it.id == jobId }, progress.items.filterNot { it.id == jobId })
        assertEquals(1, packets.send(progress))
        assertEquals(posted + 1, invalidations)
        publish(job.copy(progress = .101f))
        assertEquals(progress, page())
        assertEquals(posted + 1, invalidations)

        // Each transition arrives together with a new percentage, before sampling the page.
        var step = 11
        fun simultaneous(change: () -> Unit): NativePage {
            val before = page()
            change()
            val sample = step++ / 100f
            publish(job.copy(progress = sample))
            val after = page()
            assertEquals(percent(sample), after.item(jobId).value)
            assertNotEquals(before.copy(items = before.items.filterNot { it.id == jobId }),
                after.copy(items = after.items.filterNot { it.id == jobId }))
            return after
        }
        assertEquals("library-recording-selected", simultaneous { tap(id, "select") }.item(id).kind)
        tap("library.selection.clear")
        val beforeLock = page()
        val lock = checkNotNull(recordingMutations.tryBegin(target.id))
        try {
            val sample = step++ / 100f
            publish(job.copy(progress = sample))
            assertEquals(percent(sample), page().item(jobId).value)
            assertTrue(beforeLock.item(id).enabled)
            assertFalse(page().item(id).enabled)
        } finally { recordingMutations.finish(lock) }
        assertTrue(page().item(id).enabled)
        assertEquals(id, simultaneous { tap(id, "long-press") }.anchoredMenu?.anchorId)
        val info = simultaneous { tap("$id.info") }
        assertEquals(LibraryDetailMode.INFO, info.detailTarget?.mode)
        assertEquals(host.activity.getString(R.string.recording_details_loading), info.field("location").value)
        tap(page().field("cancel").id)
        assertEquals("edit", simultaneous { menu(target, "rename") }.field("name-edit").kind)
        val rename = CompletableDeferred<RecordingEntity?>()
        renameRecording = { _, _, _ -> rename.await() }
        try {
            assertFalse(simultaneous { tap(page().field("save").id) }.field("name-edit").enabled)
        } finally { rename.complete(null); idle() }
        tap(page().field("cancel").id)
        assertTrue(simultaneous { play(target) }.item(id).value.startsWith(host.activity.getString(R.string.recording_playback_playing)))
        val expanded = simultaneous { tap(id) }
        assertEquals(details.single().id, expanded.items.single { it.kind == "library-range" }.id)
        val owner = details.single()
        val mounts = FrameLayout(host.activity)
        host.activity.setContentView(mounts)
        mounts.addView(owner.view)
        try {
            assertTrue(owner.view.isAttachedToWindow && owner.view.isShown)
            assertEquals("edit", simultaneous { tap(page().field("trim").id) }.field("end").kind)
            assertTrue(owner.trimming)
            assertTrue(screen.back())
            assertFalse(owner.trimming)
            assertFalse(owner.closed)
            assertSame(owner, details.single())
            assertSame(mounts, owner.view.parent)
            assertEquals(owner.id, page().items.single { it.kind == "library-range" }.id)
            tap(page().field("collapse").id)
            assertTrue(owner.closed)
        } finally { mounts.removeView(owner.view) }
        assertFalse(owner.view.isAttachedToWindow)
        val undo = simultaneous { menu(target, "delete") }.field("undo")
        assertTrue(undo.value.contains(target.displayName))
        tap(undo.id)

        publish(job.copy(displayName = "New title", progress = .5f))
        assertEquals("New title", page().item(jobId).label)
        // Equal visible captions can describe different phases. The renderer uses both
        // semantic fields, and a duration change must reach the underlying pending entry.
        val reporting = job.copy(displayName = "New title", progress = .5f, error = "Waiting for storage")
        publish(reporting)
        val statusChanged = page().item(jobId)
        assertEquals(SavePhase.SAVING, statusChanged.saveJobPhase)
        assertEquals(reporting.error, statusChanged.saveJobStatus)
        assertEquals(host.activity.getString(R.string.save_job_progress, "Waiting for storage", 50), statusChanged.value)
        val recovering = reporting.copy(phase = SavePhase.RECOVERING)
        publish(recovering)
        val phaseChanged = page().item(jobId)
        assertEquals(statusChanged.copy(saveJobPhase = SavePhase.RECOVERING), phaseChanged)
        val longer = recovering.copy(durationMillis = 3456)
        publish(longer)
        assertEquals(phaseChanged, page().item(jobId))
        assertEquals(longer, sections().filterIsInstance<LibraryListItem.Pending>().single { it.save.id == job.id }.save)
        publish(job.copy(phase = SavePhase.FAILED, error = "Encoder failed"))
        var shown = show(0, 20)
        val failed = shown.item(jobId)
        assertEquals(SavePhase.FAILED, failed.saveJobPhase)
        assertEquals("Encoder failed", failed.saveJobStatus)
        assertEquals("Encoder failed", failed.value)
        assertTrue(shown.item(retry).enabled)
        val gate = CompletableDeferred<List<RecordingEntity>>()
        scanGate = gate
        tap("library.refresh")
        val priorEvents = AppFeedbackCenter.events.value
        try {
            gate.completeExceptionally(IOException("Catalog unavailable"))
            idle()
            publish(job.copy(progress = .6f))
            shown = show(0, 20)
            assertTrue(shown.item("library-catalog-recovery").label.contains("Catalog unavailable"))
            assertTrue(shown.item(retry).enabled)
        } finally {
            AppFeedbackCenter.events.value.filterNot { it in priorEvents }.forEach { AppFeedbackCenter.acknowledge(it.id) }
        }
        scanGate = null
        catalog = listOf(target.copy(displayName = "Renamed.wav")) + catalog.drop(1)
        tap("library.refresh")
        assertEquals("Renamed.wav", page().item(id).label)
        play(null)
        screen.stop()
        val stopped = invalidations
        publish(job.copy(progress = .7f))
        screen.action(id, "select")
        assertEquals(stopped, invalidations)
        start()
        assertEquals(percent(.7f), show(0, 20).item(jobId).value)
        assertEquals("library-recording", page().item(id).kind)
    }

    @Test fun thirtyProgressDeliveriesDoNotTouchFinishedCatalogAtAnySizeVisibleOrHidden() {
        val repeatedWork = mutableListOf<String>()
        for (count in listOf(0, 100, 1000)) for (visible in listOf(true, false)) fixture(count) {
            val selected = catalog.firstOrNull()?.let { row(it).id }
            if (selected != null) tap(selected, "select")
            // Sample progress after the Activity visibility transition has settled.
            val scansBefore = scans
            if (!visible) owner.pause().stop()
            try {
                idle()
                val initial = page()
                val packets = Packets()
                assertEquals(2, packets.send(initial))
                val slotCount = count + (if (count > 0) 1 else 0) + 1
                assertEquals(slotCount, packets.reads)
                assertEquals(slotCount, initial.window.slots.size)
                val entries = sections()
                assertEquals(count, entries.count { it is LibraryListItem.Recording })
                // Count lookups from the actual screen publication as well as descriptor reads
                // from the packet. A bounded packet can still recompute every finished caption.
                @Suppress("UNCHECKED_CAST")
                val index = RecordingLookups(screen.stored("byId") as Map<String, Any>)
                screen.field("byId").set(screen, index)
                val hydrated = initial.items.filterNot { it.id == jobId }
                repeat(30) { n ->
                    val sample = (n + 1) / 31f
                    val before = invalidations
                    publish(job.copy(progress = sample))
                    val next = page()
                    assertEquals(before + 1, invalidations)
                    assertEquals(percent(sample), next.item(jobId).value)
                    assertEquals(hydrated, next.items.filterNot { it.id == jobId })
                    assertSame(entries, sections())
                    assertSame(index, screen.stored("byId"))
                    assertSame(initial.window.slots, next.window.slots)
                    assertEquals(initial.window, next.window)
                    assertEquals(1, packets.send(next))
                }
                if (index.reads != 0) repeatedWork += "$count recordings, visible=$visible: ${index.reads} finished-row lookups"
                assertEquals(1, packets.replacements)
                assertEquals(slotCount, packets.reads)
            } finally { if (!visible) owner.restart().start().resume() }
            val latest = page()
            assertEquals(percent(30 / 31f), latest.item(jobId).value)
            assertEquals(listOfNotNull(selected), latest.summaries().filter { it.kind == "library-recording-selected" }.map { it.id })
            assertEquals(scansBefore, scans)
        }
        assertTrue(repeatedWork.joinToString("\n"), repeatedWork.isEmpty())
    }

    @Test fun offscreenPendingHolderReturnsWithLatestProgressWithoutFinishedRebuild() = fixture(100) {
        publish(job.copy(progress = .1f))
        val top = page()
        assertEquals(percent(.1f), top.item(jobId).value)
        val packets = Packets()
        packets.send(top)
        val away = show(20, 30)
        assertFalse(away.window.itemRows.containsKey(jobId))
        assertEquals(10, away.summaries().size)
        val entries = sections()
        val index = screen.stored("byId")
        val scansBefore = scans
        val rows = away.window.slots.map { it.id }
        packets.send(away)
        // Known mixed row extents stand in for the renderer's measured packet.
        val starts = IntArray(rows.size + 1) { 120 + it * 62 + (if (it > 0) 8 else 0) }
        packets.host.measured(starts, 0, 0)
        val y = checkNotNull(packets.host.restoreY(rows, 20, 11, false))
        val afterMeasurement = packets.reads
        repeat(30) { n ->
            publish(job.copy(progress = (n + 1) / 31f))
            val current = page()
            assertEquals(away, current)
            assertEquals(1, packets.send(current))
            assertArrayEquals(intArrayOf(20, 11), packets.host.position(rows, y, false))
            assertSame(entries, sections())
            assertSame(index, screen.stored("byId"))
        }
        val returned = show(0, 10)
        assertEquals(percent(30 / 31f), returned.item(jobId).value)
        assertEquals(0, returned.window.itemRows.getValue(jobId))
        assertEquals(1, packets.send(returned))
        assertEquals(scansBefore, scans)
        assertEquals("Scrolled progress traversed a previously measured catalog", afterMeasurement, packets.reads)
    }

    @Test fun progressPreservesScrolledAnchorAndInlineLeaseButRealChangesStillDiff() = fixture(100) {
        val before = page()
        val target = catalog[10]
        val id = row(target).id
        val at = before.window.itemRows.getValue(id)
        show(at, at + 12)
        menu(target, "info")
        val info = checkNotNull(page().libraryInfo)
        val anchor = TextView(host.activity).apply { tag = page().field("location").id }
        host.activity.setContentView(anchor)
        assertTrue(anchor.isAttachedToWindow)
        assertTrue(anchor.isShown)
        assertEquals(android.view.View.VISIBLE, anchor.windowVisibility)
        assertEquals("Location lookups before Info.mount", 0, locations.size)
        info.mount(anchor)
        idle()
        assertEquals("Location lookups after Info.mount", 1, locations.size)
        assertSame(target, locations.single())
        val expanded = page()
        assertEquals(target.id, expanded.field("location").value)
        val packets = Packets()
        packets.send(expanded)
        val slots = expanded.window.slots
        val ids = slots.map { it.id }
        fun geometry(size: Int, detailIndex: Int) = IntArray(size + 1) {
            100 + 60 * it + if (it > detailIndex) 240 else 0
        }
        packets.host.measured(geometry(slots.size, at), 0, 0)
        val y = checkNotNull(packets.host.restoreY(ids, at, 17, false))
        val afterMeasurement = packets.reads
        val scansBefore = scans
        repeat(30) { n ->
            publish(job.copy(progress = (n + 1) / 31f))
            val current = page()
            assertEquals(expanded, current)
            assertEquals(1, packets.send(current))
            assertArrayEquals(intArrayOf(at, 17), packets.host.position(ids, y, false))
            val live = checkNotNull(current.libraryInfo)
            assertSame(info, live)
            live.mount(anchor)
            assertEquals(listOf(target), locations)
        }
        assertEquals(scansBefore, scans)
        val repeatedDescriptorReads = packets.reads - afterMeasurement
        tap(page().field("cancel").id)
        assertNull(page().libraryInfo)
        info.mount(anchor)
        idle()
        assertEquals(listOf(target), locations)
        publish(job.copy(phase = SavePhase.FAILED, error = "Retry"))
        assertEquals(retry, page().window.slots.first().id)
        publish(job)
        publish(second)
        assertEquals(listOf(jobId, secondId), page().window.slots.take(2).map { it.id })
        publish(second.copy(startedAtMillis = job.startedAtMillis + 1))
        assertEquals(listOf(secondId, jobId), page().window.slots.take(2).map { it.id })
        val old = finished()
        val enriched = catalog.first().copy(displayName = "Enriched.wav")
        catalog = listOf(enriched) + catalog.drop(1)
        val beforeRefresh = scans
        tap("library.refresh")
        assertEquals(beforeRefresh + 1, scans)
        val changed = finished().filterIsInstance<LibraryListItem.Recording>().first()
        assertNotSame(old.filterIsInstance<LibraryListItem.Recording>().first(), changed)
        assertSame(enriched, changed.recording)

        DurableSaveJobs.remove(second.id)
        val output = recording("Published")
        catalog = listOf(output) + catalog
        publish(job.copy(publishedRecordingId = output.id, publishedRecordingIdentity = output.fileIdentity))
        assertFalse(finished().filterIsInstance<LibraryListItem.Recording>().any { it.recording.id == output.id })
        assertTrue(page().window.slots.any { it.id == jobId })
        DurableSaveJobs.remove(job.id)
        idle()
        val handoff = page()
        val recordings = finished().filterIsInstance<LibraryListItem.Recording>()
        assertFalse(handoff.window.slots.any { it.id == jobId })
        assertEquals(101, recordings.size)
        assertEquals(1, recordings.count { it.recording.id == output.id })
        val newIds = handoff.window.slots.map { it.id }
        val index = newIds.indexOf(id)
        assertTrue(index >= 0)
        packets.send(handoff)
        val nextStarts = geometry(newIds.size, newIds.size)
        val correctedY = packets.host.measured(nextStarts, 0, y) ?: y
        assertArrayEquals(intArrayOf(index, 17), packets.host.position(newIds, correctedY, false))
        assertEquals("Progress revisited finished descriptors for an unchanged measured anchor", 0, repeatedDescriptorReads)
    }

    @Test fun pendingStructureReusesFinishedEntriesAndInvalidatesOnlyTheBoundaryHeader() = fixture(1000, seed = false) {
        val initial = page()
        val entries = finished()
        val slots = initial.window.slots
        assertEquals(1001, slots.size)
        assertEquals("heading", slots.first().kind)
        val index = screen.stored("byId")
        val packets = Packets()
        assertEquals(2, packets.send(initial))
        assertEquals(slots.size, packets.reads)
        val scansBefore = scans
        val gaps = mutableListOf<String>()
        fun verify(stage: String, vararg prefix: String) {
            val shown = page()
            val current = shown.window.slots
            val actual = current.dropLast(slots.size).map { it.id }
            if (actual != prefix.toList()) gaps += "$stage prefix $actual, expected ${prefix.toList()}"
            assertEquals(slots.map { it.id }, current.takeLast(slots.size).map { it.id })
            val finished = finished()
            assertEquals(entries.size, finished.size)
            val rebuilt = entries.indices.count { entries[it] !== finished[it] }
            val newSlots = current.takeLast(slots.size)
            val recreated = slots.indices.count { slots[it] !== newSlots[it] }
            if (rebuilt != 0 || recreated != 0) gaps += "$stage rebuilt $rebuilt finished entries and $recreated descriptors"
            if (screen.stored("byId") !== index) gaps += "$stage replaced the recording lookup table"
            val priorReads = packets.reads
            val mode = packets.send(shown)
            if (mode != 3) gaps += "$stage sent packet mode $mode for a prefix replacement"
            val read = packets.reads - priorReads
            if (read != actual.size) gaps += "$stage read $read descriptors for a prefix of ${actual.size}"
        }
        publish(job)
        verify("insert", jobId)
        publish(job.copy(phase = SavePhase.FAILED, error = "Failure"))
        verify("failed", retry, jobId)
        DurableSaveJobs.recovered("Unavailable")
        publish(job)
        verify("recovery", recovery, retry, jobId)
        DurableSaveJobs.recovered()
        publish(second)
        verify("two jobs", jobId, secondId)
        publish(second.copy(startedAtMillis = 1001))
        verify("reorder", secondId, jobId)
        val scrolled = show(62, 72)
        val anchor = scrolled.window.slots[62].id
        assertEquals(slots[60].id, anchor)
        DurableSaveJobs.remove(second.id)
        DurableSaveJobs.remove(job.id)
        idle()
        verify("remove")
        val returned = page().window
        assertEquals(60, returned.first)
        assertEquals(anchor, returned.slots[returned.first].id)
        if (scans != scansBefore) gaps += "prefix changes started ${scans - scansBefore} extra catalog scans"
        assertTrue(gaps.joinToString("\n"), gaps.isEmpty())
    }

    @Test fun playingOnlyChangesRefreshAffectedCachedRowsWithoutRebindingUnrelatedRows() = fixture(100, seed = false) {
        val targets = catalog.take(3)
        val initial = show(1, 4)
        val ids = initial.summaries().map { it.id }
        assertEquals(targets.map { it.displayName }, initial.summaries().map { it.label })
        val packets = Packets()
        packets.send(initial)
        val scansBefore = scans
        var prior = initial
        for ((playing, affected) in listOf(0 to setOf(ids[0]), 1 to setOf(ids[0], ids[1]), -1 to setOf(ids[1]))) {
            val cached = show(40, 43)
            assertEquals(1, packets.send(cached))
            play(targets.getOrNull(playing))
            assertEquals(cached.items, page().items)
            val next = show(1, 4)
            val changed = next.summaries().filter { it != prior.item(it.id) }.map { it.id }
            assertEquals(affected.size, changed.size)
            assertEquals(affected, changed.toSet())
            for ((i, id) in ids.withIndex()) {
                val metadata = initial.item(id).value
                val caption = if (i == playing) host.activity.getString(R.string.recording_playback_playing) + " · " + metadata else metadata
                assertEquals(caption, next.item(id).value)
            }
            assertSame(initial.window.slots, next.window.slots)
            assertEquals(1, packets.send(next))
            prior = next
        }
        assertEquals(1, packets.replacements)
        assertEquals(initial.window.slots.size, packets.reads)
        assertEquals(scansBefore, scans)
    }

    @Test fun waveformProofRefreshesOnlyTheExpandedCachedHolder() = fixture(100, seed = false, start = false) {
        val target = catalog.first()
        val proof = CompletableDeferred<List<RecordingEntity>>()
        scanGate = proof
        play(target)
        start()
        val owner = details.single()
        owner.loadingWaveform = false
        val waiting = show(40, 43)
        val packets = Packets()
        packets.send(waiting)
        assertEquals(3, waiting.summaries().size)
        assertTrue(owner.waveformReads.isEmpty())
        assertNull(waiting.detailTarget)
        assertFalse(waiting.editorsReady)
        assertEquals(1, waiting.window.itemRows[owner.id])
        assertTrue(waiting.window.first > 1)
        val mounts = FrameLayout(host.activity)
        host.activity.setContentView(mounts)
        mounts.addView(owner.view)
        assertTrue(owner.view.isAttachedToWindow)
        assertTrue(owner.waveformReads.isEmpty())
        mounts.removeView(owner.view)
        assertFalse(owner.view.isAttachedToWindow)
        proof.complete(catalog)
        idle()
        val detachedReads = owner.waveformReads.toList()
        val unrelated = TextView(host.activity).apply { text = waiting.summaries().first().label }
        mounts.addView(unrelated)
        assertTrue(unrelated.isAttachedToWindow)
        packets.send(page())
        val readsWithOnlyNeighbor = owner.waveformReads.toList()
        mounts.addView(owner.view)
        try {
            idle()
            assertTrue(owner.view.isAttachedToWindow)
            val verified = page()
            assertEquals(listOf(target), owner.waveformReads)
            assertEquals(LibraryDetailMode.PLAYBACK, verified.detailTarget?.mode)
            assertTrue(verified.editorsReady)
            assertEquals(waiting.summaries(), verified.summaries())
            assertSame(waiting.window.slots, verified.window.slots)
            assertEquals(1, packets.send(verified))
            for (first in listOf(1, 70, 1)) {
                val current = show(first, first + 3)
                assertSame(owner, details.single())
                assertEquals(1, current.window.itemRows[owner.id])
                assertEquals(listOf(target), owner.waveformReads)
                assertEquals(1, packets.send(current))
            }
            assertEquals(waiting.window.slots.size, packets.reads)
            tap(page().field("collapse").id)
            assertTrue(owner.closed)
        } finally { mounts.removeView(owner.view) }
        assertFalse(owner.view.isAttachedToWindow)
        assertFalse(page().items.any { it.id == owner.id })
        assertTrue(starts.isEmpty())
        assertEquals("Catalog proof admitted a read while the expanded owner was detached", emptyList<RecordingEntity>(), detachedReads)
        assertEquals("Mounting an unrelated row admitted a waveform", emptyList<RecordingEntity>(), readsWithOnlyNeighbor)
    }
}
