package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.PlaybackPositionAnchor
import app.smallthingz.nativecomponents.reverb.LibraryDetailMode
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.io.File
import java.time.Duration

private typealias Fixture = PlaybackStateLibraryFixture

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryPlaybackStateTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val a = recording("a")
    private val b = recording("b")
    private val both = listOf(a, b)

    private fun recording(name: String): RecordingEntity {
        val directory = getSavedRecordingsDirectory(app)
        return RecordingEntity(File(directory, "$name.wav").absolutePath, "$name.wav", "audio/wav",
            1L, 2_000L, 192_044L, "PCM", RecordingStorageType.FILE, directory.absolutePath, "identity-$name",
            createdAtMillis = 1L, lastSeenAtMillis = 1L)
    }

    private fun playing(row: RecordingEntity) = RecordingPlaybackState(recording = row, prepared = true,
        playing = true, wantsPlayback = true, positionMillis = 400, durationMillis = 2_000)

    private fun supersedingStates() = listOf(playing(a).copy(generation = 1),
        playing(a).copy(transportIntentRevision = 1), playing(a).copy(playing = false, wantsPlayback = true),
        playing(b), playing(a.copy(fileIdentity = "replacement")))

    private class NotificationFixture(rows: List<RecordingEntity>,
        plan: suspend (Context, List<RecordingEntity>) -> RecordingDeletionPlan = RecordingDeletionConsent::planDeletion,
        prompt: (List<RecordingDeletionConsentTarget>) -> Deferred<Unit> = RecordingDeletionConsent::enqueueImmediate,
    ) : Fixture(rows, plan = plan, prompt = prompt) {
        val consumed = mutableListOf<String>()
        init { open() }

        fun request(token: String, target: RecordingEntity) {
            val before = scans
            holdScan()
            screen.openSavedRecording(RecordingPlaybackRequest(token, target.id, target.storageType, target.fileIdentity)) {
                consumed += token
            }
            idle()
            assertEquals(before + 1, scans)
        }

        fun detachedNotificationStart(target: RecordingEntity): PlaybackStateLibraryFixture.Opened {
            val detail = assertControls(target)
            assertFalse(detail.view.isAttachedToWindow)
            takeStart(target)
            noStart()
            return detail
        }
    }

    // Use the screen's accepted deletion boundary when Info already owns the page or an opening
    // intent is waiting for metadata. Dispatching a menu gesture would cancel that intent first.
    private fun Fixture.deleteAcceptedRow(target: RecordingEntity) {
        val live = ReflectionHelpers.getField<Map<String, Any>>(screen, "byId").getValue(target.id)
        screen.javaClass.getDeclaredMethod("delete", List::class.java).apply { isAccessible = true }
            .invoke(screen, listOf(live))
        idle()
    }

    @Test fun verifiedNotificationExpandsNewRowOnceAndRejectsReusedIdentity() =
        NotificationFixture(listOf(a)).use { f ->
            assertEquals(listOf(a), f.records)
            assertTrue(f.owner.get().window.decorView.hasWindowFocus())
            f.request("new", b)
            f.noStart()
            f.finishScan(both)
            val opened = f.detachedNotificationStart(b)
            assertSame(opened, requireNotNull(f.screen.currentDetailBack()).detail)
            f.assertControlsOnly(b)
            f.dateChanged()
            assertSame(opened, f.assertControls(b))
            assertEquals(listOf("new"), f.consumed)
            f.noStart()

            f.request("unchanged", b)
            f.finishScan(both)
            f.takeStart(b)
            assertSame(opened, f.assertControls(b))
            f.request("replaced", b)
            f.finishScan(listOf(a, b.copy(fileIdentity = "replacement")))
            assertTrue(opened.detail.closed)
            f.assertNoControls()
            assertEquals(listOf("new", "unchanged", "replaced"), f.consumed)
            assertEquals(listOf(b, b), f.launches)
            f.noStart()
        }

    @Test fun verifiedNotificationReplacesInfoWithRequestedControlsOnFocusReturn() =
        NotificationFixture(both).use { f ->
            f.menu(a, "info")
            f.assertInfo(a)
            f.onInvalidate = {
                if (f.opened?.row == b) {
                    val page = f.page()
                    assertNull(page.libraryInfo)
                    assertTrue(page.items.none { it.id.endsWith(".location") || it.id.endsWith(".name-edit") })
                    assertEquals(LibraryDetailMode.PLAYBACK, page.detailTarget?.mode)
                    assertTrue(ReflectionHelpers.getField<Boolean>(f.screen, "active"))
                }
            }
            f.focus(false)
            f.request("focus-deferred", b)
            f.finishScan(both)
            f.assertInfo(a)
            f.noStart()
            assertTrue(f.consumed.isEmpty())

            f.focus(true)
            val opened = f.detachedNotificationStart(b)
            assertSame(opened, requireNotNull(f.screen.currentDetailBack()).detail)
            f.assertControlsOnly(b)
            f.dateChanged()
            assertSame(opened, f.assertControls(b))
            assertEquals(listOf("focus-deferred"), f.consumed)
            assertEquals(listOf(b), f.launches)
            f.noStart()

            f.menu(a, "info")
            f.request("stale-with-info", b)
            f.finishScan(listOf(a, b.copy(fileIdentity = "replacement")))
            f.assertInfo(a)
            assertEquals(listOf("focus-deferred", "stale-with-info"), f.consumed)
            assertEquals(listOf(b), f.launches)
            f.noStart()
        }

    @Test
    @Config(shadows = [PlaybackSessionOsShadow::class])
    fun directDeleteBlocksMatchingNotificationFromPlanningThroughUndo() {
        PlaybackConsentMedia(app, b, writable = true).use { media ->
            val target = media.row
            val rows = listOf(a, target)
            assertFalse(requiresMediaWriteConsent(media.context, target))
            assertEquals(target, runBlocking { RecordingRepository.snapshotDeletionConsentTarget(media.context, target) }?.recording)
            val classified = CompletableDeferred<RecordingDeletionPlan>()
            val gate = CompletableDeferred<Unit>()
            NotificationFixture(rows, plan = { _, selected ->
                assertEquals(listOf(target), selected)
                val plan = RecordingDeletionConsent.planDeletion(media.context, selected)
                classified.complete(plan)
                gate.await()
                plan
            }, prompt = { error("Writable row unexpectedly requested consent") }).use { f ->
                try {
                    f.menu(a, "info")
                    f.deleteAcceptedRow(target)
                    f.awaitOwner("Writable deletion classification") { classified.isCompleted }
                    val plan = runBlocking { classified.await() }
                    assertEquals(listOf(target), plan.undo)
                    assertTrue(plan.prompt.isEmpty())
                    f.request("direct", target)
                    f.finishScan(rows)
                    f.assertInfo(a)
                    assertTrue(f.consumed.isEmpty())
                    f.noStart()
                    assertTrue(gate.complete(Unit))
                    f.idle()
                    assertTrue(f.page().items.single { it.id.endsWith(".undo") }.enabled)
                    assertFalse(target in f.records)
                    assertEquals(listOf("direct"), f.consumed)
                    f.assertInfo(a)
                    assertTrue(f.launches.isEmpty())
                    f.noStart()
                } finally {
                    gate.complete(Unit)
                    f.idle()
                    f.page().items.singleOrNull { it.id.endsWith(".undo") }?.let { f.tap(it.id) }
                }
            }
        }
    }

    @Test
    @Config(shadows = [PlaybackSessionOsShadow::class])
    fun promptDeleteWaitsForSettlementAndFreshNotificationScan() {
        val unrelatedStarts = mutableListOf<List<RecordingEntity>>()
        val unrelatedCompletions = mutableListOf<List<String>>()
        for (survives in listOf(true, false)) PlaybackConsentMedia(app, b).use { media ->
            val target = media.row
            val rows = listOf(a, target)
            assertTrue(requiresMediaWriteConsent(media.context, target))
            val classified = CompletableDeferred<RecordingDeletionPlan>()
            val gate = CompletableDeferred<Unit>()
            var receipt: Deferred<Unit>? = null
            var launch: RecordingDeletionConsentLaunch? = null
            fun claim() = runBlocking { withTimeout(5000L) {
                RecordingDeletionConsent.changes.mapNotNull { RecordingDeletionConsent.claim(app) }.first()
            } }
            NotificationFixture(rows, plan = { _, selected ->
                assertEquals(listOf(target), selected)
                val plan = RecordingDeletionConsent.planDeletion(media.context, selected)
                classified.complete(plan)
                gate.await()
                plan
            }, prompt = { targets ->
                assertEquals(listOf(target), targets.map { it.recording })
                RecordingDeletionConsent.enqueueImmediate(targets).also { receipt = it }
            }).use { f ->
                try {
                    f.menu(a, "info")
                    f.deleteAcceptedRow(target)
                    f.awaitOwner("Foreign MediaStore classification") { classified.isCompleted }
                    val plan = runBlocking { classified.await() }
                    assertTrue(plan.undo.isEmpty())
                    assertEquals(target, plan.prompt.single().recording)
                    f.request("unrelated", a)
                    f.finishScan(rows)
                    // Check both consent outcomes even if classification incorrectly blocks A.
                    unrelatedStarts += f.launches.toList()
                    unrelatedCompletions += f.consumed.toList()
                    val unrelatedStarted = f.launches.isNotEmpty()
                    if (unrelatedStarted) {
                        f.detachedNotificationStart(a)
                        RecordingPlayback.stop(a)
                    }
                    f.request("prompt", target)
                    f.finishScan(rows)
                    if (unrelatedStarted) f.assertControls(a) else f.assertInfo(a)
                    assertEquals(unrelatedCompletions.last(), f.consumed)
                    f.noStart()
                    assertTrue(gate.complete(Unit))
                    f.idle()
                    // Classification disables row actions. Re-enter Info as soon as the consent
                    // receipt owns the hold, while the matching request is still pending.
                    if (unrelatedStarted) f.control("info")
                    f.assertInfo(a)
                    assertTrue(RecordingDeletionConsent.holdsPlayback(target))
                    assertFalse(RecordingDeletionConsent.holdsPlayback(a))
                    assertFalse(requireNotNull(receipt).isCompleted)
                    launch = claim()
                    assertEquals(plan.prompt, requireNotNull(launch).targets)
                    assertEquals(listOf(listOf(android.net.Uri.parse(target.id))), media.requests)
                    f.assertInfo(a)
                    assertEquals(unrelatedCompletions.last(), f.consumed)
                    f.noStart()

                    f.holdScan()
                    val scans = f.scans
                    val waiter = requireNotNull(ReflectionHelpers.getField<Job?>(f.screen, "promptWaiter"))
                    RecordingDeletionConsent.finish(app, requireNotNull(launch).token, granted = !survives)
                    runBlocking { withTimeout(5000L) { requireNotNull(receipt).await() } }
                    // The process completion can start a scan before the screen releases its hold.
                    // Wait for the screen's receipt callback before supplying the fresh result.
                    f.awaitOwner("Library did not release its prompt and start a fresh scan") {
                        waiter.isCompleted && f.scans > scans
                    }
                    assertEquals(unrelatedCompletions.last(), f.consumed)
                    f.noStart()
                    val survivor = media.catalogRow()
                    assertEquals(survives, media.payloadPresent)
                    assertEquals(target.takeIf { survives }, survivor)
                    f.finishScan(listOfNotNull(a, survivor))
                    if (survives) f.detachedNotificationStart(target) else f.assertInfo(a)
                    assertEquals(unrelatedCompletions.last() + "prompt", f.consumed)
                    assertEquals(unrelatedStarts.last() + listOfNotNull(survivor), f.launches)
                    f.noStart()
                } finally {
                    gate.complete(Unit)
                    f.idle()
                    receipt?.takeUnless { it.isCompleted }?.let { pending ->
                        RecordingDeletionConsent.finish(app, (launch ?: claim()).token, granted = false)
                        runBlocking { withTimeout(5000L) { pending.await() } }
                        f.idle()
                    }
                }
            }
        }
        assertEquals(List(2) { listOf("unrelated") }, unrelatedCompletions)
        assertEquals(List(2) { listOf(a) }, unrelatedStarts)
    }

    @Test fun verifiedNotificationWaitsForRenameAndRechecksAfterItsTerminal() =
        NotificationFixture(both).use { f ->
            val result = CompletableDeferred<RecordingEntity?>()
            f.rename = { _, row, name ->
                assertEquals(a, row)
                assertEquals("Renamed", name)
                result.await()
            }
            f.menu(a, "rename")
            f.request("rename-deferred", b)
            f.finishScan(both)
            assertEquals(a.id, f.screen.saveState().getString("id"))
            assertEquals(LibraryDetailMode.RENAME, f.page().detailTarget?.mode)
            assertTrue(f.page().items.single { it.id.endsWith(".name-edit") }.enabled)
            f.assertNoControls()
            assertTrue(f.consumed.isEmpty() && f.launches.isEmpty())
            f.noStart()

            val renamed = a.copy(displayName = "Renamed.wav")
            f.control("name-edit", "Renamed")
            f.holdScan()
            val scans = f.scans
            try {
                f.control("save")
                assertFalse(f.page().items.single { it.id.endsWith(".save") }.enabled)
            } finally {
                assertTrue(result.complete(renamed))
            }
            f.idle()
            assertTrue(f.scans > scans)
            assertTrue(renamed in f.records)
            assertNull(f.page().detailTarget)
            f.assertNoControls()
            assertTrue(f.consumed.isEmpty())
            f.noStart()

            f.finishScan(listOf(renamed, b))
            f.detachedNotificationStart(b)
            assertEquals(listOf("rename-deferred"), f.consumed)
            assertEquals(listOf(b), f.launches)
        }

    private fun indicator(f: Fixture, row: RecordingEntity) =
        f.row(row).value.startsWith(app.getString(R.string.recording_playback_playing) + " · ")

    @Test fun indicatorFollowsActualPlayingRatherThanPendingTransportIntent() = Fixture(both).use { f ->
        f.open()
        f.emit(playing(a).copy(playing = false, wantsPlayback = true))
        assertFalse(indicator(f, a))
        f.assertNoControls()
        f.emit(playing(a).copy(wantsPlayback = false))
        assertTrue(indicator(f, a))
        f.assertNoControls()
        val catalog = f.sections
        f.emit(playing(b))
        assertFalse(indicator(f, a))
        assertTrue(indicator(f, b))
        assertSame(catalog, f.sections)
        f.emit(playing(b).copy(playing = false, wantsPlayback = true))
        assertFalse(indicator(f, b))
        assertSame(catalog, f.sections)
    }

    @Test fun positionAndTransportMetadataTicksDoNotPublishRowsOrRebuildCatalog() = Fixture(listOf(a), playing(a)).use { f ->
        f.open()
        val opened = f.assertControlsOnly(a)
        val count = f.publications
        val catalog = f.sections
        val slots = f.window().slots
        val scans = f.scans
        repeat(50) { tick ->
            f.emit(playing(a.copy(displayName = "updated label", lastSeenAtMillis = 99L)).copy(
                positionMillis = tick + 1, durationMillis = 3_000, transportIntentRevision = tick.toLong(),
                wantsPlayback = tick % 2 == 0,
                playbackAnchor = PlaybackPositionAnchor(tick + 1, tick.toLong(), true, 3_000, 1L, a.id)))
        }
        assertEquals(50, opened.samples.last().positionMillis)
        assertEquals(count, f.publications)
        assertSame(catalog, f.sections)
        assertSame(slots, f.window().slots)
        assertEquals(scans, f.scans)
        assertSame(opened, f.assertControls(a))
    }

    @Test fun hiddenPauseAndSourceSwitchDoNotPublishButReopenUsesLatestServiceState() = Fixture(both, playing(a)).use { f ->
        f.open()
        f.hide()
        val before = f.publications
        f.emit(playing(a).copy(playing = false, wantsPlayback = false))
        assertEquals(before, f.publications)
        f.emit(playing(b))
        assertEquals(before, f.publications)
        f.open()
        val current = f.assertControlsOnly(b)
        assertEquals(playing(b), current.samples.last())
        assertEquals(app.getString(R.string.player_pause), f.page().items.single { it.id.endsWith(".play") }.label)

        f.hide()
        val beforePause = f.publications
        f.emit(playing(b).copy(playing = false, wantsPlayback = true))
        assertEquals(beforePause, f.publications)
        f.open()
        f.assertNoControls()
        assertFalse(indicator(f, b))
    }

    @Test fun reopenSamplesLatestServiceStateBeforeQueuedCollectorDelivery() = Fixture(both, playing(a)).use { f ->
        f.open()
        f.hide()
        f.holdObserver()
        f.emit(playing(b))
        f.beginOpen()
        assertTrue(indicator(f, b))
        assertFalse(indicator(f, a))
        f.assertNoControls()
        f.finishCheap()
        val restored = f.assertControlsOnly(b)
        f.releaseObserver()
        assertSame(restored, f.assertControls(b))
        assertEquals(playing(b), restored.samples.last())
        f.noStart()
    }

    @Test fun hideAndReopenPublishesFreshOwnerWithGrantAlreadySpentAndNeverStartsService() =
        Fixture(listOf(a), playing(a)).use { f ->
            val published = mutableSetOf<String>()
            f.onInvalidate = {
                f.opened?.let { opened ->
                    assertEquals(a.id, opened.row.id)
                    assertTrue(opened.detail.seeks.isEmpty())
                    f.noStart()
                    published += opened.id
                }
            }
            f.open()
            val original = f.assertControlsOnly(a)
            val oldBack = requireNotNull(f.screen.currentDetailBack())
            assertSame(original, oldBack.detail)
            f.hide()
            assertTrue(original.detail.closed)
            assertNull(f.screen.currentDetailBack())
            assertTrue(indicator(f, a))
            f.assertNoControls()
            assertEquals(playing(a), RecordingPlayback.state.value)

            f.open()
            val restored = f.assertControls(a)
            assertNotSame(original, restored)
            assertEquals(setOf(original.id, restored.id), published)
            f.screen.commitDetailBack(oldBack)
            assertSame(restored, f.opened)
            f.attach(restored)
            val ended = playing(a).copy(playing = false, wantsPlayback = false, positionMillis = 2_000)
            f.emit(ended)
            assertEquals(app.getString(R.string.player_play), f.page().items.single { it.id.endsWith(".play") }.label)
            f.detach(restored)
            f.attach(restored)
            f.completeDetail(restored)
            assertSame(restored, f.assertControlsOnly(a))
            assertEquals(ended, RecordingPlayback.state.value)
            f.hide()
            f.open()
            f.assertNoControls()
        }

    @Test fun manualCollapsePersistsForSameOpenButNextOpenRestoresPlayingControls() = Fixture(listOf(a), playing(a)).use { f ->
        f.open()
        f.control("collapse")
        f.emit(playing(a).copy(positionMillis = 800))
        f.screen.start()
        f.idle()
        f.assertNoControls()
        assertTrue(indicator(f, a))
        f.hide()
        f.open()
        assertEquals(a, f.assertControlsOnly(a).row)
    }

    @Test fun pausedPendingEndedAndStoppedPlaybackNeverRestoreOnReopen() {
        for (state in listOf(playing(a).copy(playing = false, wantsPlayback = false, positionMillis = 500),
            playing(a).copy(playing = false, wantsPlayback = true, prepared = false),
            playing(a).copy(playing = false, wantsPlayback = false, positionMillis = 2_000),
            RecordingPlaybackState())) Fixture(listOf(a), playing(a)).use { f ->
            f.open()
            f.assertControlsOnly(a)
            f.hide()
            f.emit(state)
            f.open()
            assertEquals(state, RecordingPlayback.state.value)
            f.assertNoControls()
            assertFalse(indicator(f, a))
            f.noStart()
        }
    }

    @Test fun reopenRequiresExactIdStorageNonblankIdentityAndSize() {
        val mismatches = listOf(a.copy(id = b.id), a.copy(storageType = RecordingStorageType.DOCUMENT),
            a.copy(fileIdentity = "replacement"), a.copy(fileIdentity = ""), a.copy(fileIdentity = "   "),
            a.copy(sizeBytes = a.sizeBytes + 1))
        for (candidate in mismatches) Fixture(listOf(a), playing(candidate)).use { f ->
            f.open()
            assertEquals(listOf(a), f.records)
            f.assertNoControls()
            assertFalse(indicator(f, a))
            f.noStart()
        }
        for (identity in listOf("", "   ")) {
            val unidentified = a.copy(fileIdentity = identity)
            Fixture(listOf(unidentified), playing(unidentified)).use { f ->
                f.open()
                assertEquals(unidentified, f.records.single())
                f.assertNoControls()
                f.noStart()
            }
        }
    }

    @Test fun catalogOnlyMetadataChangesStillRestoreMatchingPlayback() {
        val renamed = a.copy(displayName = "new label", lastSeenAtMillis = 900L)
        Fixture(listOf(renamed), playing(a)).use { f ->
            f.open()
            assertEquals(renamed, f.assertControlsOnly(renamed).row)
        }
    }

    @Test fun sameIdReplacementPlaybackPublishesNewIdentityWithoutCatalogWork() = Fixture(listOf(a), playing(a)).use { f ->
        f.open()
        val catalog = f.sections
        val slots = f.window().slots
        val scans = f.scans
        val opened = f.assertControls(a)
        var count = f.publications
        for (replacement in listOf(a.copy(fileIdentity = "replacement"), a.copy(sizeBytes = a.sizeBytes + 1),
            a.copy(storageType = RecordingStorageType.DOCUMENT))) {
            f.emit(playing(replacement))
            assertEquals(++count, f.publications)
            assertEquals(replacement, opened.samples.last().recording)
            assertEquals(app.getString(R.string.player_play), f.page().items.single { it.id.endsWith(".play") }.label)
            assertSame(catalog, f.sections)
            assertSame(slots, f.window().slots)
            assertEquals(scans, f.scans)
        }
    }

    /** Give the reopening screen real retained rows while its next metadata read is suspended. */
    private fun Fixture.beginPlayingReopen() {
        open()
        hide()
        emit(playing(a))
        beginOpen()
    }

    @Test fun userActionsBeforeReopenReadCompletesKeepTheirOwnPresentation() {
        for (action in listOf("collapse", "rename", "info", "menu", "selection", "trim", "expand")) {
            Fixture(both).use { f ->
                f.beginPlayingReopen()
                val id = f.row(b).id
                when (action) {
                    "collapse" -> f.screen.back()
                    "rename", "info", "trim" -> f.menu(b, action)
                    "menu" -> f.tap(id, "long-press")
                    "selection" -> f.tap(id, "select")
                    "expand" -> f.tap(id)
                }
                f.finishCheap()
                f.finishScan()
                when (action) {
                    "rename" -> {
                        assertEquals(b.id, f.screen.saveState().getString("id"))
                        assertEquals(LibraryDetailMode.RENAME, f.page().detailTarget?.mode)
                    }
                    "info" -> f.assertInfo(b)
                    "menu" -> assertEquals(id, f.page().anchoredMenu?.anchorId)
                    "selection" -> assertEquals(listOf(id), f.page().items.filter { it.kind == "library-recording-selected" }.map { it.id })
                    "trim" -> assertTrue(f.assertControls(b).trimming)
                    "expand" -> {
                        val manual = f.assertControls(b)
                        assertFalse(manual.view.isAttachedToWindow)
                        f.noStart()
                        f.attach(manual)
                        f.takeStart(b)
                    }
                }
                assertEquals(action, if (action in listOf("trim", "expand")) b.id else null, f.opened?.row?.id)
                when (action) {
                    "rename", "info", "trim" -> f.control("cancel")
                    "menu" -> f.tap(requireNotNull(f.page().anchoredMenu?.dismissId))
                    "selection" -> f.tap("library.selection.clear")
                }
                f.emit(playing(a).copy(positionMillis = 850))
                assertNotEquals("Dismissing $action restored the opening row", a.id, f.opened?.row?.id)
                f.noStart()
            }
        }
    }

    @Test fun newlyHydratedPlayingRowSurvivesReconciliationOfPreviousVisibleCatalog() {
        for (previous in listOf(listOf(b), listOf(a.copy(fileIdentity = "old-revision"), b))) {
            Fixture(previous).use { f ->
                f.beginPlayingReopen()
                assertEquals(previous.toSet(), f.records.toSet())
                f.assertNoControls()
                var published = 0
                f.onInvalidate = {
                    f.opened?.let {
                        assertEquals(a, it.row)
                        assertTrue(it.detail.seeks.isEmpty())
                        f.noStart()
                        published++
                    }
                }
                f.finishCheap(both)
                assertTrue(published > 0)
                assertEquals("identity-a", f.records.single { it.id == a.id }.fileIdentity)
                val opened = f.assertControlsOnly(a)
                f.finishScan(both)
                assertSame(opened, f.assertControls(a))
            }
        }
    }

    @Test fun manualCollapseBeforeHydrationWinsEvenWhenCatalogReconciliationAddsPlayingRow() =
        Fixture(listOf(b)).use { f ->
            f.beginPlayingReopen()
            f.assertNoControls()
            f.screen.back()
            f.finishCheap(both)
            assertTrue(a in f.records)
            f.assertNoControls()
            f.finishScan(both)
            f.emit(playing(a).copy(positionMillis = 900))
            f.assertNoControls()
        }

    @Test fun restoredControlsRequestOneKeyedRevealAfterTheirPublication() = Fixture(listOf(a), playing(a)).use { f ->
        repeat(2) { visit ->
            f.beginOpen()
            f.finishCheap()
            val opened = f.assertControlsOnly(a)
            val window = f.window()
            val key = window.slots.single { it.kind == "library-recording" }.id
            assertEquals(visit, f.placements.size)
            f.finishScan()
            assertEquals("A scan completion is not a viewport frame", visit, f.placements.size)
            val published = f.page()
            assertEquals(key, requireNotNull(published.detailTarget).key + ".open")
            assertEquals(opened.id, published.items.single { it.kind == "library-range" }.id)
            assertEquals(List(visit + 1) { key to 0 }, f.placements)
            f.page()
            f.dateChanged()
            f.emit(playing(a).copy(positionMillis = 950))
            f.page()
            assertEquals(visit + 1, f.placements.size)
            f.noStart()
            f.hide()
        }
    }

    @Test fun revealRechecksLivePlaybackIdentityAndUserCancellationBeforeConsumption() {
        for (reason in listOf("pause", "source", "identity", "size", "storage", "scroll", "collapse", "hide")) {
            Fixture(both, playing(a)).use { f ->
                f.beginOpen()
                f.finishCheap()
                val opened = f.assertControls(a)
                val beforeFrame = f.window()
                f.holdObserver()
                f.finishScan()
                assertTrue(f.placements.isEmpty())
                val delivered = opened.samples.size
                when (reason) {
                    "pause" -> f.emit(playing(a).copy(playing = false, wantsPlayback = true))
                    "source" -> f.emit(playing(b))
                    "identity" -> f.emit(playing(a.copy(fileIdentity = "replacement")))
                    "size" -> f.emit(playing(a.copy(sizeBytes = a.sizeBytes + 1)))
                    "storage" -> f.emit(playing(a.copy(storageType = RecordingStorageType.DOCUMENT)))
                    "scroll" -> beforeFrame.onUserScroll()
                    "collapse" -> assertTrue(f.screen.back())
                    "hide" -> f.hide()
                }
                assertEquals(delivered, opened.samples.size)
                f.page()
                assertTrue("Stale reveal after $reason", f.placements.isEmpty())
                f.emit(playing(a))
                f.page()
                assertTrue("Rejected reveal retried after $reason", f.placements.isEmpty())
                f.releaseObserver()
                f.page()
                assertTrue(f.placements.isEmpty())
            }
        }
    }

    @Test fun userScrollBeforeHydrationCancelsRestoreWithoutChangingTransport() = Fixture(listOf(b)).use { f ->
        f.beginPlayingReopen()
        f.window().onUserScroll()
        f.finishCheap(both)
        f.finishScan(both)
        f.showAll()
        assertTrue(a in f.records)
        assertTrue(indicator(f, a))
        assertEquals(playing(a), RecordingPlayback.state.value)
        f.assertNoControls()
        assertTrue(f.placements.isEmpty())
        f.noStart()
    }

    @Test fun openingTransportSupersessionBeforeHydrationNeverRestoresEitherSource() {
        for (next in supersedingStates()) Fixture(both, playing(a)).use { f ->
            f.holdObserver()
            f.beginOpen()
            f.emit(next)
            f.finishCheap()
            f.assertNoControls()
            f.finishScan()
            f.assertNoControls()
            assertTrue(f.details.isEmpty())
            assertTrue(f.placements.isEmpty())
            assertEquals(next, RecordingPlayback.state.value)
            f.noStart()
        }
    }

    @Test fun cheapCatalogMissRetainsOpeningIntentThroughFirstAuthoritativeResult() = Fixture(listOf(b), playing(a)).use { f ->
        f.beginOpen()
        f.finishCheap()
        f.assertNoControls()
        assertTrue(f.placements.isEmpty())
        f.emit(playing(a).copy(positionMillis = 900))
        f.dateChanged()
        f.assertNoControls()
        f.finishScan(both)
        val opened = f.assertControlsOnly(a)
        val key = requireNotNull(f.page().detailTarget).key + ".open"
        assertEquals(opened.row, a)
        assertEquals(listOf(key to 0), f.placements)
        f.page()
        assertEquals(1, f.placements.size)
    }

    @Test fun collapseOrScrollAfterCheapMissCancelsAuthoritativeRecovery() {
        for (scroll in listOf(false, true)) Fixture(listOf(b), playing(a)).use { f ->
            f.beginOpen()
            f.finishCheap()
            f.assertNoControls()
            if (scroll) f.window().onUserScroll() else f.screen.back()
            f.finishScan(both)
            assertTrue(a in f.records)
            f.assertNoControls()
            assertTrue(f.placements.isEmpty())
            f.noStart()
        }
    }

    @Test fun transportSupersessionAfterCheapMissCancelsAuthoritativeRecovery() {
        for (next in supersedingStates()) Fixture(emptyList(), playing(a)).use { f ->
            f.beginOpen()
            f.finishCheap()
            f.assertNoControls()
            f.emit(next)
            val current = requireNotNull(next.recording)
            f.finishScan(listOf(current))
            f.showAll()
            assertEquals(current, f.records.single())
            assertEquals(current.displayName, f.row(current).label)
            f.assertNoControls()
            assertTrue(f.placements.isEmpty())
            f.noStart()
        }
    }

    @Test fun firstAuthoritativeMissOrFailureRetiresOpeningIntentBeforeLaterCatalogArrival() {
        for (failed in listOf(false, true)) Fixture(listOf(b), playing(a)).use { f ->
            f.beginOpen()
            f.finishCheap()
            f.assertNoControls()
            if (failed) f.failScan() else f.finishScan(listOf(b))
            f.assertNoControls()
            f.holdScan()
            // A user action would itself cancel restoration, masking a stale opening intent.
            val scans = f.scans
            f.screen.restoreState(Bundle())
            f.idle()
            assertEquals(scans + 1, f.scans)
            f.finishScan(both)
            assertTrue(a in f.records)
            f.assertNoControls()
            assertTrue(f.placements.isEmpty())
            f.noStart()
        }
    }

    @Test fun pendingDeletionNeverRestoresEvenIfPlaybackSnapshotHasNotCaughtUp() {
        val stopped = mutableListOf<RecordingEntity>()
        Fixture(both, stop = { stopped += it }).use { f ->
            f.beginPlayingReopen()
            f.deleteAcceptedRow(a)
            try {
                // Classification may restart the in-flight metadata read; both scans await the same gate.
                f.finishCheap()
                f.finishScan()
                assertEquals(listOf(a), stopped)
                assertEquals(playing(a), RecordingPlayback.state.value)
                assertTrue(f.page().items.single { it.id.endsWith(".undo") }.enabled)
                assertFalse(a in f.records)
                f.assertNoControls()
            } finally {
                f.page().items.singleOrNull { it.id.endsWith(".undo") }?.let { f.tap(it.id) }
                stopped.forEach(RecordingPlayback::stop)
            }
        }
    }

    @Test fun deletedCatalogRowAndReusedIdCannotRestoreStalePlaybackOnReopen() {
        for (replacement in listOf<RecordingEntity?>(null, a.copy(fileIdentity = "replacement"))) {
            Fixture(both, playing(a)).use { f ->
                f.open()
                val first = f.assertControlsOnly(a)
                f.hide()
                f.catalog = listOfNotNull(replacement, b)
                f.open()
                assertTrue(first.detail.closed)
                assertEquals(replacement, f.records.singleOrNull { it.id == a.id })
                assertTrue(b in f.records)
                f.assertNoControls()
                f.noStart()
            }
        }
    }

    @Test fun mutationAndLocalBusyOwnershipSuppressRestoreWithoutDeferredExpansion() {
        for (global in listOf(false, true)) Fixture(both).use { f ->
            val result = CompletableDeferred<RecordingEntity?>()
            val token = if (global) requireNotNull(recordingMutations.tryBegin(a.id)) else null
            try {
                if (!global) {
                    f.open()
                    f.rename = { _, row, _ -> assertEquals(b, row); result.await() }
                    f.menu(b, "rename")
                    f.control("name-edit", "renamed")
                    f.control("save")
                    assertFalse(f.page().items.single { it.id.endsWith(".save") }.enabled)
                    f.hide()
                    // Reopen without a saved editor. The still-running local commit is the only blocker.
                    f.screen.restoreState(Bundle())
                }
                f.emit(playing(a))
                f.open()
                f.assertNoControls()
                if (token != null) recordingMutations.finish(token)
                else assertTrue(result.complete(b.copy(displayName = "renamed.wav")))
                f.idle()
                f.assertNoControls()
                f.noStart()
                f.hide()
                f.open()
                f.assertControlsOnly(a)
            } finally {
                result.complete(null)
                token?.let(recordingMutations::finish)
                f.idle()
            }
        }
    }

    @Test fun automaticControlsWaitForCurrentActivationWaveformProofButManualExpansionDoesNot() {
        val cached = a.copy(waveformData = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { .4f }),
            waveformRevision = recordingWaveformRevision(a))
        withPlaybackFileCatalog(app, listOf(cached)) { dao ->
            assertEquals(cached, runBlocking { dao.findById(a.id) })
            Fixture(listOf(cached), playing(cached)).use { f ->
                repeat(2) { visit ->
                    f.beginOpen()
                    val metadata = runBlocking { RecordingRepository.listKnownMetadata(app) }
                    assertEquals("Cheap catalog on visit $visit", listOf(a), metadata)
                    f.finishCheap(metadata)
                    val opened = f.assertControlsOnly(cached)
                    assertTrue("Cheap read on visit $visit authorized waveform IO", opened.detail.waveformReads.isEmpty())
                    assertEquals(a, f.records.single { it.id == a.id })
                    assertTrue(opened.row.waveformData.isEmpty())
                    f.finishScan(listOf(cached))
                    assertSame(opened, f.assertControls(cached))
                    assertEquals(listOf(true), opened.automaticReads)
                    assertEquals(listOf(cached), opened.detail.waveformReads)
                    assertEquals(cached, f.records.single { it.id == a.id })
                    f.hide()
                }
            }
        }

        Fixture(listOf(a)).use { f ->
            f.beginOpen()
            f.finishCheap()
            f.tap(f.row(a).id)
            val manual = f.assertControls(a)
            assertEquals(listOf(false), manual.automaticReads)
            assertEquals(listOf(a), manual.detail.waveformReads)
            f.noStart()
            f.attach(manual)
            f.takeStart(a)
            f.completeDetail(manual)
            f.noStart()
        }
    }

    @Test
    @Config(shadows = [JournalHostIoShadow::class])
    fun successfulForegroundDeleteRetainsOnlyCurrentRevisionSurvivorWaveform() {
        val target = recording("delete-target")
        val corrupt = recording("corrupt-survivor")
        val directory = File(target.directoryId)
        val createdDirectory = directory.mkdirs()
        assertTrue(directory.isDirectory)
        assertFalse(File(target.id).exists())
        assertEquals(directory.absolutePath, File(target.id).parent)
        val waveform = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { .4f })
        fun cached(row: RecordingEntity) = row.copy(waveformData = waveform, waveformRevision = recordingWaveformRevision(row))
        val survivor = cached(a)
        val previous = cached(b)
        val invalid = cached(corrupt).copy(waveformData = waveform.dropLast(1) + "?")
        val renamed = a.copy(displayName = "renamed-survivor.wav")
        val replacement = b.copy(displayName = "replacement.wav", fileIdentity = "replacement-b")
        val active = listOf(target, survivor, previous, invalid)
        val durable = listOf(renamed, cached(replacement), invalid)
        val readiness = ReflectionHelpers.getStaticField<MutableStateFlow<DurableSaveJobs.Readiness>>(
            DurableSaveJobs::class.java, "mutableReadiness")
        val priorReadiness = readiness.value
        val priorRoot = ServiceStateOsShadow.fixtureRoot
        try {
            ServiceStateOsShadow.fixtureRoot = directory.canonicalFile.toPath()
            DurableSaveJobs.recovered()
            withPlaybackFileCatalog(app, active) { dao ->
                var receipt: Deferred<RecordingDeletionBatchResult>? = null
                Fixture(active, submit = { context, selected ->
                    assertEquals(listOf(target), selected)
                    check(receipt == null)
                    RecordingRepository.deleteInBackground(context, selected).also { receipt = it }
                }).use { f ->
                    f.beginOpen()
                    val cheap = runBlocking { RecordingRepository.listKnownMetadata(app) }
                    assertEquals("Initial metadata projection", setOf(target, a, b, corrupt), cheap.toSet())
                    f.finishCheap(cheap)
                    val authoritative = runBlocking { dao.listAll() }
                    assertEquals("Authoritative catalog before deletion", active.toSet(), authoritative.toSet())
                    f.finishScan(authoritative)
                    assertTrue(ReflectionHelpers.getField<Boolean>(f.screen, "loaded"))
                    assertEquals(active.toSet(), f.records.toSet())
                    f.menu(target, "delete")
                    assertTrue(f.page().items.single { it.id.endsWith(".undo") }.enabled)
                    assertNull(receipt)
                    // The selected file and catalog entry are both gone when the real Undo deadline
                    // expires. Repository deletion must still prove durable absence of these bytes.
                    runBlocking { dao.applyChanges(durable, listOf(target.id)) }
                    f.readKnown = RecordingRepository::listKnownMetadata
                    f.holdScan()
                    val deadline = requireNotNull(ReflectionHelpers.getField<Job?>(f.screen, "deadline"))
                    val expiresAt = requireNotNull(ReflectionHelpers.getField<Long?>(f.screen, "deadlineUptime"))
                    val remaining = expiresAt - SystemClock.uptimeMillis()
                    assertTrue("Expected a scheduled foreground Undo deadline", expiresAt < Long.MAX_VALUE && remaining > 0L)
                    val barriers = JournalHostIoShadow.directorySyncAttempts
                    f.main.idleFor(Duration.ofMillis(remaining - 1))
                    assertNull(receipt)
                    f.main.idleFor(Duration.ofMillis(1))
                    val result = runBlocking { withTimeout(5000L) { requireNotNull(receipt).await() } }
                    assertEquals(listOf(true), result.outcomes)
                    assertFalse(result.cleanupFailed)
                    assertTrue(JournalHostIoShadow.directorySyncAttempts > barriers)
                    f.awaitOwner("Foreground Undo settlement") { deadline.isCompleted }
                    val metadata = runBlocking {
                        assertNull(dao.findById(target.id))
                        assertEquals(durable.toSet(), dao.listAll().toSet())
                        RecordingRepository.listKnownMetadata(app)
                    }
                    assertEquals(setOf(renamed, replacement, corrupt), metadata.toSet())
                    // A later storage scan could establish new waveform authority. Inspect the
                    // completed foreground transaction while that independent scan is still held.
                    assertTrue(ReflectionHelpers.getField<Boolean>(f.screen, "loaded"))
                    assertNull(ReflectionHelpers.getField<String?>(f.screen, "catalogFailure"))
                    assertTrue(f.page().items.none { it.id.endsWith(".undo") })
                    assertEquals(setOf(a.id, b.id, corrupt.id), f.records.map { it.id }.toSet())
                    val expected = setOf(replacement, corrupt, survivor.copy(displayName = renamed.displayName))
                    val published = f.records.toSet()
                    val admitted = published.map { row ->
                        f.tap(f.row(row).id)
                        val input = f.assertControls(row).detail.waveformReads.single()
                        f.control("collapse")
                        f.noStart()
                        input
                    }
                    assertEquals("Current metadata and revision-trusted survivor waveforms", expected, published)
                    assertEquals("Waveform inputs admitted by the Library", expected, admitted.toSet())
                }
            }
        } finally {
            readiness.value = priorReadiness
            ServiceStateOsShadow.fixtureRoot = priorRoot
            if (createdDirectory) assertTrue(directory.delete())
        }
    }

    @Test fun failedAuthoritativeRefreshDoesNotAdmitAutomaticWaveform() = Fixture(listOf(a), playing(a)).use { f ->
        f.beginOpen()
        f.finishCheap()
        val opened = f.assertControls(a)
        assertTrue(opened.detail.waveformReads.isEmpty())
        f.failScan()
        assertNotNull(ReflectionHelpers.getField<String?>(f.screen, "catalogFailure"))
        assertSame(opened, f.assertControlsOnly(a))
        assertTrue(opened.detail.waveformReads.isEmpty())
    }
}
