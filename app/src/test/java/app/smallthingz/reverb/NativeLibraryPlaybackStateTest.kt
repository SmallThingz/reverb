package app.smallthingz.reverb

import android.app.Activity
import android.app.Application
import android.content.Context
import android.view.View
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper
import smallthingz.ui.runtime.MonotonicFrameClock
import smallthingz.ui.util.closePreservingPrimaryFailure
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeLibraryPlaybackStateTest {
    private val a = recording("a")
    private val b = recording("b")

    @Test fun delayedPullSurvivesSilentRequestsButNotRetirementOrAStaleScan() {
        val scans = mutableListOf<CompletableDeferred<List<RecordingEntity>>>()
        Fixture(listOf(a), refreshRecordings = {
            CompletableDeferred<List<RecordingEntity>>().also { scans.add(it) }.await()
        }).use { f ->
            f.open()
            f.controller.refresh()
            f.controller.refresh(showSpinner = false)
            f.settle()
            assertTrue(scans.isEmpty())
            assertTrue(f.latest.isRefreshing)
            f.hide()
            assertFalse(f.latest.isRefreshing)
            f.open()
            assertFalse(f.admitFirstRefresh())
            f.controller.refresh()
            f.settle()
            assertEquals(1, scans.size)
            f.hide()
            f.open()
            f.controller.refresh()
            f.controller.refresh(showSpinner = false)
            f.settle()
            assertTrue(f.admitFirstRefresh())
            f.controller.refresh()
            f.settle()
            assertEquals(1, scans.size)
            scans.first().complete(listOf(b))
            f.settle()
            assertEquals(2, scans.size)
            assertEquals(listOf(a), f.latest.recordings)
            assertTrue(f.latest.isRefreshing)
            scans.last().complete(listOf(a, b))
            f.settle()
            assertEquals(listOf(a, b), f.latest.recordings)
            assertFalse(f.latest.isRefreshing)
        }
    }

    @Test fun verifiedNotificationExpandsNewRowOnceAndRejectsReusedIdentity() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup()
        try {
            val host = object : View(activity.get()) { override fun hasWindowFocus() = true }
            activity.get().setContentView(host)
            var scan = CompletableDeferred<List<RecordingEntity>>()
            Fixture(listOf(a), host = host, refreshRecordings = { scan.await() }).use { f ->
                f.lifecycle.currentState = Lifecycle.State.RESUMED
                f.open()
                assertEquals(listOf(a), f.latest.recordings)
                assertTrue(f.controller.navigationAllowed())
                // The fixture holds the first frame. Admit the real refresh queue without the startup delay.
                f.admitFirstRefresh()
                val completed = mutableListOf<RecordingEntity?>()
                var starts = 0
                fun request(token: String, rows: List<RecordingEntity>) {
                    scan = CompletableDeferred()
                    f.controller.requestPlayback(RecordingPlaybackRequest(token, b.id, b.storageType, b.fileIdentity),
                        beforePlayback = { starts++ }, finished = { completed.add(it) })
                    f.settle()
                    assertTrue(scan.complete(rows))
                    f.settle()
                }
                fun takeStart(): RecordingPlayback.Start {
                    val intent = checkNotNull(shadowOf(f.context).nextStartedService)
                    assertEquals(RecordingPlaybackService::class.java.name, intent.component?.className)
                    return checkNotNull(RecordingPlayback.takeStart(
                        intent.getLongExtra(RecordingPlaybackService.EXTRA_REQUEST, -1)))
                }
                request("new", listOf(a, b))
                assertEquals(b, takeStart().recording)
                val expanded = checkNotNull(f.latest.list.expandedOwner)
                assertEquals(b.id, expanded.recordingId)
                assertNoAutoStart(expanded)
                f.controller.dateFormattingChanged()
                f.settle()
                assertSame(expanded, f.latest.list.expandedOwner)
                assertEquals(listOf(b), completed)
                assertNull(shadowOf(f.context).nextStartedService)

                request("unchanged", listOf(a, b))
                assertEquals(b, takeStart().recording)
                assertSame(expanded, f.latest.list.expandedOwner)
                request("replaced", listOf(a, b.copy(fileIdentity = "replacement")))
                assertNull(f.latest.list.expandedOwner)
                assertEquals(listOf(b, b, null), completed)
                assertEquals(2, starts)
                assertNull(shadowOf(f.context).nextStartedService)
            }
        } finally {
            RecordingPlayback.stop(b)
            activity.pause().stop().destroy()
        }
    }

    @Test fun verifiedNotificationReplacesInfoWithRequestedControlsOnFocusReturn() =
        NotificationFixture(listOf(a, b), b).use { f ->
            f.library.controller.info(a)
            f.library.settle()
            assertEquals(a, f.library.latest.infoRecording)
            f.library.onPublish = { presentation ->
                if (presentation.list.expandedOwner?.recordingId == b.id) {
                    assertNull(presentation.infoRecording)
                    assertNull(presentation.list.infoRecordingId)
                    assertNull(presentation.list.renameRecordingId)
                    assertTrue(presentation.list.screenActive)
                }
            }

            f.setWindowFocus(false)
            f.request("focus-deferred")
            f.completeRefresh(listOf(a, b))
            assertEquals(a, f.library.latest.infoRecording)
            assertNull(f.library.latest.list.expandedOwner)
            f.assertNoStart()
            assertTrue(f.completed.isEmpty())

            f.setWindowFocus(true)
            assertEquals(b, f.takeStart().recording)
            val expanded = checkNotNull(f.library.latest.list.expandedOwner)
            assertEquals(b.id, expanded.recordingId)
            assertTrue(f.library.controller.isCurrentPlaybackOwner(expanded))
            assertNoAutoStart(expanded)
            f.library.controller.dateFormattingChanged()
            f.library.settle()
            assertSame(expanded, f.library.latest.list.expandedOwner)
            assertEquals(listOf(b), f.completed)
            assertEquals(1, f.starts)
            f.assertNoStart()

            f.library.controller.info(a)
            f.library.settle()
            f.request("stale-with-info")
            f.completeRefresh(listOf(a, b.copy(fileIdentity = "replacement")))
            assertEquals(a, f.library.latest.infoRecording)
            assertNull(f.library.latest.list.expandedOwner)
            assertEquals(listOf(b, null), f.completed)
            assertEquals(1, f.starts)
            f.assertNoStart()
        }

    @Test fun directDeleteBlocksMatchingNotificationFromPlanningThroughUndo() {
        val target = b.copy(id = "content://media/external/audio/media/42", storageType = RecordingStorageType.MEDIASTORE,
            directoryId = MEDIA_STORE_DIRECTORY_ID)
        val rows = listOf(a, target)
        val plan = CompletableDeferred<RecordingDeletionPlan>()
        NotificationFixture(rows, target, plan = { _, selected ->
            assertEquals(listOf(target), selected)
            plan.await()
        }).use { f ->
            f.library.controller.info(a)
            f.library.controller.deleteRecordings(listOf(target))
            f.request("direct", target)
            f.completeRefresh(rows)
            assertEquals(a, f.library.latest.infoRecording)
            assertTrue(f.completed.isEmpty())
            f.assertNoStart()

            assertTrue(plan.complete(RecordingDeletionPlan(listOf(target), emptyList())))
            f.library.settle()
            assertNotNull(f.library.latest.undo)
            assertEquals(listOf<RecordingEntity?>(null), f.completed)
            assertEquals(a, f.library.latest.infoRecording)
            f.assertNoStart()
        }
    }

    @Test fun promptDeleteWaitsForSettlementAndFreshNotificationScan() {
        val target = b.copy(id = "content://media/external/audio/media/42", storageType = RecordingStorageType.MEDIASTORE,
            directoryId = MEDIA_STORE_DIRECTORY_ID)
        val rows = listOf(a, target)
        for (survives in listOf(true, false)) {
            val plan = CompletableDeferred<RecordingDeletionPlan>()
            val settled = CompletableDeferred<Unit>()
            val promptTarget = RecordingDeletionConsentTarget(target,
                PendingDeletionIntent(target.id, target.sizeBytes, "01".repeat(32), false))
            NotificationFixture(rows, target, plan = { _, _ -> plan.await() }, prompt = {
                assertEquals(listOf(promptTarget), it)
                settled
            }).use { f ->
                f.library.controller.deleteRecordings(listOf(target))
                f.request("unrelated", a)
                f.completeRefresh(rows)
                assertEquals(a, f.takeStart().recording)
                RecordingPlayback.stop(a)
                f.library.controller.info(a)
                f.request("prompt", target)
                f.completeRefresh(rows)
                assertTrue(plan.complete(RecordingDeletionPlan(emptyList(), listOf(promptTarget))))
                f.library.settle()
                assertEquals(listOf(a), f.completed)
                assertEquals(a, f.library.latest.infoRecording)
                f.assertNoStart()

                f.holdRefresh()
                assertTrue(settled.complete(Unit))
                f.library.settle()
                assertEquals(listOf(a), f.completed)
                f.assertNoStart()
                f.completeRefresh(if (survives) rows else listOf(a))
                if (survives) {
                    assertEquals(target, f.takeStart().recording)
                    assertNull(f.library.latest.infoRecording)
                } else {
                    assertEquals(a, f.library.latest.infoRecording)
                }
                assertEquals(listOf(a, target.takeIf { survives }), f.completed)
                f.assertNoStart()
            }
        }
    }

    @Test fun verifiedNotificationWaitsForRenameAndRechecksAfterItsTerminal() =
        NotificationFixture(listOf(a, b), b).use { f ->
            f.library.controller.rename(a)
            f.library.settle()
            f.request("rename-deferred")
            f.completeRefresh(listOf(a, b))
            assertEquals(a, f.library.latest.renameRecording)
            assertEquals(a.id, f.library.latest.list.renameRecordingId)
            assertNull(f.library.latest.list.expandedOwner)
            assertTrue(f.completed.isEmpty())
            assertEquals(0, f.starts)
            f.assertNoStart()

            val renamed = a.copy(displayName = "Renamed.wav")
            f.holdRefresh()
            f.library.controller.renamed(a, renamed)
            f.library.settle()
            assertTrue(f.library.latest.recordings.contains(renamed))
            assertNull(f.library.latest.renameRecording)
            assertNull(f.library.latest.list.expandedOwner)
            assertTrue(f.completed.isEmpty())
            f.assertNoStart()

            f.completeRefresh(listOf(renamed, b))
            assertEquals(b, f.takeStart().recording)
            assertEquals(b.id, f.library.latest.list.expandedOwner?.recordingId)
            assertEquals(listOf(b), f.completed)
            assertEquals(1, f.starts)
            f.assertNoStart()
        }

    @Test fun indicatorFollowsActualPlayingRatherThanPendingTransportIntent() = Fixture(listOf(a, b)).use { f ->
        f.open()
        f.emit(playing(a).copy(playing = false, wantsPlayback = true))
        assertNull(f.latest.list.playingRecording)
        assertNull(f.latest.list.expandedOwner)

        f.emit(playing(a).copy(wantsPlayback = false))
        assertEquals(a, f.latest.list.playingRecording)
        assertNull("Playback starting during an open session must not expand a row", f.latest.list.expandedOwner)
        val catalog = f.latest.list.items
        f.emit(playing(b))
        assertEquals(b, f.latest.list.playingRecording)
        assertSame(catalog, f.latest.list.items)

        f.emit(playing(b).copy(playing = false, wantsPlayback = true))
        assertNull(f.latest.list.playingRecording)
        assertSame(catalog, f.latest.list.items)
    }

    @Test fun positionAndTransportMetadataTicksDoNotPublishRowsOrRebuildCatalog() = Fixture(listOf(a), playing(a)).use { f ->
        f.open()
        val publications = f.publications.size
        val catalog = f.latest.list.items
        val owner = f.latest.list.expandedOwner
        repeat(50) { tick ->
            f.emit(playing(a.copy(displayName = "updated label", lastSeenAtMillis = 99L)).copy(
                positionMillis = tick + 1,
                durationMillis = 3_000,
                transportIntentRevision = tick.toLong(),
                wantsPlayback = tick % 2 == 0,
                playbackAnchor = PlaybackPositionAnchor(tick + 1, tick.toLong(), true, 3_000, 1L, a.id),
            ))
        }
        assertEquals(publications, f.publications.size)
        assertSame(catalog, f.latest.list.items)
        assertSame(owner, f.latest.list.expandedOwner)
    }

    @Test fun hiddenPauseAndSourceSwitchDoNotPublishButReopenUsesLatestServiceState() = Fixture(listOf(a, b), playing(a)).use { f ->
        f.open()
        f.hide()
        val hiddenPublications = f.publications.size
        f.emit(playing(a).copy(playing = false, wantsPlayback = false))
        assertEquals("Hidden pause must not publish Library rows", hiddenPublications, f.publications.size)
        f.emit(playing(b))
        assertEquals("Hidden source switch must not publish Library rows", hiddenPublications, f.publications.size)
        f.open()
        assertEquals(b, f.latest.list.playingRecording)
        assertEquals(b.id, f.latest.list.expandedOwner?.recordingId)
        assertNoAutoStart(checkNotNull(f.latest.list.expandedOwner))

        f.hide()
        val beforePause = f.publications.size
        f.emit(playing(b).copy(playing = false, wantsPlayback = true))
        assertEquals(beforePause, f.publications.size)
        f.open()
        assertNull(f.latest.list.playingRecording)
        assertNull(f.latest.list.expandedOwner)
    }

    @Test fun reopenSamplesLatestServiceStateBeforeQueuedCollectorDelivery() = Fixture(listOf(a, b), playing(a)).use { f ->
        f.open()
        f.hide()
        f.setPlaybackWithoutDelivery(playing(b))
        f.beginOpen()
        ShadowLooper.idleMainLooper()
        assertEquals(b, f.latest.list.playingRecording)
        assertNull(f.latest.list.expandedOwner)
        f.finishOpen()
        assertEquals(b.id, f.latest.list.expandedOwner?.recordingId)
        assertNoAutoStart(checkNotNull(f.latest.list.expandedOwner))
    }

    @Test fun hideAndReopenPublishesFreshOwnerWithGrantAlreadySpentAndNeverStartsService() = Fixture(listOf(a), playing(a)).use { f ->
        var publishedOwners = 0
        f.onPublish = { presentation ->
            presentation.list.expandedOwner?.let { owner ->
                publishedOwners++
                assertEquals(a.id, owner.recordingId)
                assertNoAutoStart(owner)
            }
        }
        val ordinaryPlayback = RecordingPlayback.state.value
        f.open()
        val original = checkNotNull(f.latest.list.expandedOwner)
        assertTrue(f.controller.isCurrentPlaybackOwner(original))
        f.hide()
        assertNull(f.latest.list.expandedOwner)
        assertFalse(f.controller.isCurrentPlaybackOwner(original))
        assertEquals(a, f.latest.list.playingRecording)

        f.open()
        val restored = checkNotNull(f.latest.list.expandedOwner)
        assertNotSame(original, restored)
        assertTrue(publishedOwners >= 2)
        assertTrue(f.controller.isCurrentPlaybackOwner(restored))

        // Completion after restoration, followed by a recycled row binding, cannot replay audio.
        f.emit(playing(a).copy(playing = false, wantsPlayback = false, positionMillis = 2_000))
        assertNull(f.latest.list.playingRecording)
        assertSame(restored, f.latest.list.expandedOwner)
        assertNoAutoStart(restored)
        assertEquals(ordinaryPlayback, RecordingPlayback.state.value)
        assertNull(shadowOf(f.context).nextStartedService)
        assertFalse(RecordingPlayback.hasPendingStart())
        f.hide()
        f.open()
        assertNull(f.latest.list.expandedOwner)
    }

    @Test fun manualCollapsePersistsForSameOpenButNextOpenRestoresPlayingControls() = Fixture(listOf(a), playing(a)).use { f ->
        f.open()
        f.controller.collapse()
        f.settle()
        f.emit(playing(a).copy(positionMillis = 800))
        f.controller.bind(f.input.copy(active = true))
        f.settle()
        assertNull(f.latest.list.expandedOwner)
        assertEquals(a, f.latest.list.playingRecording)
        f.hide()
        f.open()
        assertEquals(a.id, f.latest.list.expandedOwner?.recordingId)
        assertNoAutoStart(checkNotNull(f.latest.list.expandedOwner))
    }

    @Test fun pausedPendingEndedAndStoppedPlaybackNeverRestoreOnReopen() {
        for (state in listOf(
            playing(a).copy(playing = false, wantsPlayback = false, positionMillis = 500),
            playing(a).copy(playing = false, wantsPlayback = true, prepared = false),
            playing(a).copy(playing = false, wantsPlayback = false, positionMillis = 2_000),
            RecordingPlaybackState(),
        )) Fixture(listOf(a), playing(a)).use { f ->
            f.open()
            f.hide()
            f.emit(state)
            f.open()
            assertNull("Must not restore $state", f.latest.list.expandedOwner)
            assertNull(f.latest.list.playingRecording)
        }
    }

    @Test fun reopenRequiresExactIdStorageNonblankIdentityAndSize() {
        val mismatches = listOf(
            a.copy(id = b.id),
            a.copy(storageType = RecordingStorageType.DOCUMENT),
            a.copy(fileIdentity = "replacement"),
            a.copy(fileIdentity = ""),
            a.copy(fileIdentity = "   "),
            a.copy(sizeBytes = a.sizeBytes + 1),
        )
        for (candidate in mismatches) Fixture(listOf(a), playing(candidate)).use { f ->
            f.open()
            assertEquals(listOf(a), f.latest.recordings)
            assertNull("Must not restore mismatching playback source $candidate", f.latest.list.expandedOwner)
        }
        for (identity in listOf("", "   ")) {
            val unidentified = a.copy(fileIdentity = identity)
            Fixture(listOf(unidentified), playing(unidentified)).use { f ->
                f.open()
                assertNull("Even equal blank identities cannot restore", f.latest.list.expandedOwner)
            }
        }
    }

    @Test fun catalogOnlyMetadataChangesStillRestoreMatchingPlayback() {
        val renamed = a.copy(displayName = "new label", lastSeenAtMillis = 900L)
        Fixture(listOf(renamed), playing(a)).use { f ->
            f.open()
            assertEquals(renamed.id, f.latest.list.expandedOwner?.recordingId)
            assertNoAutoStart(checkNotNull(f.latest.list.expandedOwner))
        }
    }

    @Test fun sameIdReplacementPlaybackPublishesNewIdentityWithoutCatalogWork() = Fixture(listOf(a), playing(a)).use { f ->
        f.open()
        val catalog = f.latest.list.items
        var count = f.publications.size
        for (replacement in listOf(a.copy(fileIdentity = "replacement"), a.copy(sizeBytes = a.sizeBytes + 1),
            a.copy(storageType = RecordingStorageType.DOCUMENT))) {
            f.emit(playing(replacement))
            assertEquals(++count, f.publications.size)
            assertEquals(replacement, f.latest.list.playingRecording)
            assertSame(catalog, f.latest.list.items)
        }
    }

    @Test fun userActionsBeforeReopenReadCompletesKeepTheirOwnPresentation() {
        for (action in listOf("collapse", "rename", "info", "menu", "selection", "trim", "expand")) {
            Fixture(listOf(a, b), playing(a)).use { f ->
                f.beginOpen()
                when (action) {
                    "collapse" -> f.controller.collapse()
                    "rename" -> f.controller.rename(b)
                    "info" -> f.controller.info(b)
                    "menu" -> f.controller.longClick(b)
                    "selection" -> f.controller.toggleSelection(b)
                    "trim" -> f.controller.trim(b)
                    "expand" -> f.controller.activate(b)
                }
                f.finishOpen()
                when (action) {
                    "rename" -> assertEquals(b.id, f.latest.renameRecording?.id)
                    "info" -> assertEquals(b.id, f.latest.infoRecording?.id)
                    "menu" -> assertEquals(b.id, f.latest.menuRecording?.id)
                    "selection" -> assertEquals(setOf(b.id), f.latest.list.selectedIds)
                    "trim" -> assertEquals(b.id, f.latest.list.trimRequestRecordingId)
                }
                assertEquals(action, if (action in listOf("trim", "expand")) b.id else null,
                    f.latest.list.expandedOwner?.recordingId)
                when (action) {
                    "rename" -> f.controller.dismissRename()
                    "info" -> f.controller.dismissInfo()
                    "menu" -> f.controller.dismissMenu()
                    "selection" -> f.controller.clearSelection()
                    "trim" -> f.controller.trimRequestConsumed(b.id)
                }
                f.emit(playing(a).copy(positionMillis = 850))
                assertNotEquals("Dismissing $action must not resurrect deferred restoration", a.id,
                    f.latest.list.expandedOwner?.recordingId)
            }
        }
    }

    @Test fun newlyHydratedPlayingRowSurvivesReconciliationOfPreviousVisibleCatalog() {
        for (previousRows in listOf(listOf(b), listOf(a.copy(fileIdentity = "old-revision"), b))) {
            Fixture(previousRows, playing(a)).use { f ->
                assertEquals(previousRows.map { it.id }, f.latest.recordings.map { it.id })
                f.replaceCatalog(listOf(a, b))
                var restoredPublications = 0
                f.onPublish = { presentation ->
                    presentation.list.expandedOwner?.let {
                        restoredPublications++
                        assertEquals(a.id, it.recordingId)
                        assertNoAutoStart(it)
                    }
                }
                f.beginOpen()
                // Deliver the active publication before admitting the catalog-read coroutine.
                ShadowLooper.idleMainLooper()
                assertNull("Retained metadata alone cannot restore before hydration", f.latest.list.expandedOwner)
                f.finishOpen()
                assertEquals(a.id, f.latest.list.expandedOwner?.recordingId)
                assertEquals("identity-a", f.latest.recordings.single { it.id == a.id }.fileIdentity)
                assertTrue(restoredPublications > 0)
                f.settle()
                assertEquals(a.id, f.latest.list.expandedOwner?.recordingId)
            }
        }
    }

    @Test fun manualCollapseBeforeHydrationWinsEvenWhenCatalogReconciliationAddsPlayingRow() =
        Fixture(listOf(b), playing(a)).use { f ->
            f.replaceCatalog(listOf(a, b))
            f.beginOpen()
            ShadowLooper.idleMainLooper()
            assertNull(f.latest.list.expandedOwner)
            f.controller.collapse()
            f.finishOpen()
            assertTrue(f.latest.recordings.any { it.id == a.id })
            assertNull(f.latest.list.expandedOwner)
            f.emit(playing(a).copy(positionMillis = 900))
            assertNull(f.latest.list.expandedOwner)
        }

    @Test fun restoredControlsRequestOneKeyedRevealAfterTheirPublication() = Fixture(listOf(a), playing(a)).use { f ->
        val reveals = mutableListOf<String>()
        f.onPublish = { presentation ->
            f.controller.takePlaybackRestoreReveal()?.let { id ->
                assertEquals(id, presentation.list.expandedOwner?.recordingId)
                assertTrue(presentation.recordings.any { it.id == id })
                assertNoAutoStart(checkNotNull(presentation.list.expandedOwner))
                reveals.add(id)
            }
        }
        f.open()
        assertEquals(listOf(a.id), reveals)
        assertNull(f.controller.takePlaybackRestoreReveal())
        f.controller.dateFormattingChanged()
        f.settle()
        f.emit(playing(a).copy(positionMillis = 950))
        assertEquals(listOf(a.id), reveals)
        f.hide()
        f.open()
        assertEquals(listOf(a.id, a.id), reveals)
    }

    @Test fun revealRechecksLivePlaybackIdentityAndUserCancellationBeforeConsumption() {
        for (reason in listOf("pause", "source", "identity", "size", "storage", "scroll", "collapse", "hide")) {
            Fixture(listOf(a, b), playing(a)).use { f ->
                f.open()
                assertEquals(a.id, f.latest.list.expandedOwner?.recordingId)
                when (reason) {
                    "pause" -> f.setPlaybackWithoutDelivery(playing(a).copy(playing = false, wantsPlayback = true))
                    "source" -> f.setPlaybackWithoutDelivery(playing(b))
                    "identity" -> f.setPlaybackWithoutDelivery(playing(a.copy(fileIdentity = "replacement")))
                    "size" -> f.setPlaybackWithoutDelivery(playing(a.copy(sizeBytes = a.sizeBytes + 1)))
                    "storage" -> f.setPlaybackWithoutDelivery(playing(a.copy(storageType = RecordingStorageType.DOCUMENT)))
                    "scroll" -> f.controller.cancelPlaybackRestore()
                    "collapse" -> f.controller.collapse()
                    "hide" -> f.hide()
                }
                // Deliberately do not drain the flow collector: viewport admission reads live state.
                assertNull("Stale reveal must be rejected after $reason", f.controller.takePlaybackRestoreReveal())
                f.setPlaybackWithoutDelivery(playing(a))
                assertNull("Rejected reveal cannot be retried after $reason", f.controller.takePlaybackRestoreReveal())
            }
        }
    }

    @Test fun userScrollBeforeHydrationCancelsRestoreWithoutChangingTransport() = Fixture(listOf(b), playing(a)).use { f ->
        f.replaceCatalog(listOf(a, b))
        f.beginOpen()
        f.controller.cancelPlaybackRestore()
        f.finishOpen()
        assertTrue(f.latest.recordings.any { it.id == a.id })
        assertEquals(a, f.latest.list.playingRecording)
        assertNull(f.latest.list.expandedOwner)
        assertNull(f.controller.takePlaybackRestoreReveal())
    }

    @Test fun openingTransportSupersessionBeforeHydrationNeverRestoresEitherSource() {
        for (next in listOf(
            playing(a).copy(generation = 1),
            playing(a).copy(transportIntentRevision = 1),
            playing(a).copy(playing = false, wantsPlayback = true),
            playing(b),
            playing(a.copy(fileIdentity = "replacement")),
        )) Fixture(listOf(a, b), playing(a)).use { f ->
            f.beginOpen()
            f.setPlaybackWithoutDelivery(next)
            f.finishOpen()
            assertNull("Opening intent was superseded by $next", f.latest.list.expandedOwner)
            assertNull(f.controller.takePlaybackRestoreReveal())
        }
    }

    @Test fun cheapCatalogMissRetainsOpeningIntentThroughFirstAuthoritativeResult() = Fixture(listOf(b), playing(a)).use { f ->
        f.open()
        assertNull(f.latest.list.expandedOwner)
        assertNull(f.controller.takePlaybackRestoreReveal())
        f.emit(playing(a).copy(positionMillis = 900))
        f.controller.dateFormattingChanged()
        f.settle()
        assertNull(f.latest.list.expandedOwner)
        f.publishRefreshResult(listOf(a, b))
        assertEquals(a.id, f.latest.list.expandedOwner?.recordingId)
        assertNoAutoStart(checkNotNull(f.latest.list.expandedOwner))
        assertEquals(a.id, f.controller.takePlaybackRestoreReveal())
        assertNull(f.controller.takePlaybackRestoreReveal())
    }

    @Test fun collapseOrScrollAfterCheapMissCancelsAuthoritativeRecovery() {
        for (scroll in listOf(false, true)) Fixture(listOf(b), playing(a)).use { f ->
            f.open()
            assertNull(f.latest.list.expandedOwner)
            if (scroll) f.controller.cancelPlaybackRestore() else f.controller.collapse()
            f.publishRefreshResult(listOf(a, b))
            assertTrue(f.latest.recordings.any { it.id == a.id })
            assertNull(f.latest.list.expandedOwner)
            assertNull(f.controller.takePlaybackRestoreReveal())
        }
    }

    @Test fun transportSupersessionAfterCheapMissCancelsAuthoritativeRecovery() {
        for (next in listOf(
            playing(a).copy(generation = 1),
            playing(a).copy(transportIntentRevision = 1),
            playing(a).copy(playing = false, wantsPlayback = true),
            playing(b),
            playing(a.copy(fileIdentity = "replacement")),
        )) Fixture(emptyList(), playing(a)).use { f ->
            f.open()
            assertNull(f.latest.list.expandedOwner)
            f.emit(next)
            f.publishRefreshResult(listOf(checkNotNull(next.recording)))
            assertEquals(next.recording, f.latest.recordings.single())
            assertNull("Late catalog recovery cannot restore superseded opening transport $next", f.latest.list.expandedOwner)
            assertNull(f.controller.takePlaybackRestoreReveal())
        }
    }

    @Test fun firstAuthoritativeMissOrFailureRetiresOpeningIntentBeforeLaterCatalogArrival() {
        for (result in listOf<List<RecordingEntity>?>(listOf(b), null)) Fixture(listOf(b), playing(a)).use { f ->
            f.open()
            assertNull(f.latest.list.expandedOwner)
            // The successful miss deliberately retains identical rows, exercising the terminal
            // boundary even when visible-catalog identity/equality has not changed.
            f.publishRefreshResult(result)
            assertNull(f.latest.list.expandedOwner)
            f.controller.bind(f.input.copy(active = true, initialRecordings = listOf(a, b)))
            f.settle()
            assertTrue(f.latest.recordings.any { it.id == a.id })
            assertNull("The first authoritative ${if (result == null) "failure" else "miss"} ended restoration", f.latest.list.expandedOwner)
            assertNull(f.controller.takePlaybackRestoreReveal())
        }
    }

    @Test fun pendingDeletionNeverRestoresEvenIfPlaybackSnapshotHasNotCaughtUp() = Fixture(listOf(a, b), playing(a)).use { f ->
        f.beginOpen()
        f.controller.deleteRecordings(listOf(a))
        f.finishOpen()
        assertFalse(f.latest.recordings.any { it.id == a.id })
        assertNull(f.latest.list.expandedOwner)
    }

    @Test fun deletedCatalogRowAndReusedIdCannotRestoreStalePlaybackOnReopen() {
        for (replacement in listOf<RecordingEntity?>(null, a.copy(fileIdentity = "replacement"))) {
            Fixture(listOf(a, b), playing(a)).use { f ->
                f.open()
                f.hide()
                f.replaceCatalog(listOfNotNull(replacement, b))
                f.open()
                assertEquals(replacement, f.latest.recordings.singleOrNull { it.id == a.id })
                assertTrue(f.latest.recordings.any { it.id == b.id })
                assertNull(f.latest.list.expandedOwner)
            }
        }
    }

    @Test fun mutationAndLocalBusyOwnershipSuppressRestoreWithoutDeferredExpansion() {
        for (global in listOf(false, true)) Fixture(listOf(a), playing(a)).use { f ->
            val token = if (global) checkNotNull(recordingMutations.tryBegin(a.id)) else null
            try {
                if (!global) f.controller.localBusy(a.id, true)
                f.open()
                assertNull(f.latest.list.expandedOwner)
                if (token != null) recordingMutations.finish(token) else f.controller.localBusy(a.id, false)
                f.settle()
                assertNull("Finishing mutation during the same open must not expand", f.latest.list.expandedOwner)
                f.hide()
                f.open()
                assertEquals(a.id, f.latest.list.expandedOwner?.recordingId)
            } finally {
                token?.let(recordingMutations::finish)
            }
        }
    }

    @Test fun automaticControlsWaitForCurrentActivationWaveformProofButManualExpansionDoesNot() {
        val cached = a.copy(waveformData = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { .4f }),
            waveformRevision = recordingWaveformRevision(a))
        Fixture(listOf(cached), playing(cached)).use { f ->
            f.open()
            val owner = checkNotNull(f.latest.list.expandedOwner)
            assertTrue(owner.automaticRestore)
            assertNoAutoStart(owner)
            assertFalse("Cheap catalog hydration does not authorize waveform IO", f.latest.list.waveformReadAllowed)
            assertTrue(f.latest.recordings.single().waveformData.isEmpty())
            f.publishRefreshResult(listOf(cached))
            assertSame(owner, f.latest.list.expandedOwner)
            assertTrue(f.latest.list.waveformReadAllowed)
            assertEquals(cached.waveformData, f.latest.recordings.single().waveformData)
            f.hide()
            f.open()
            assertFalse("An earlier activation's proof cannot authorize this reopen", f.latest.list.waveformReadAllowed)
            assertNoAutoStart(checkNotNull(f.latest.list.expandedOwner))
        }
        Fixture(listOf(a)).use { f ->
            f.open()
            f.controller.activate(a)
            f.settle()
            assertFalse(checkNotNull(f.latest.list.expandedOwner).automaticRestore)
            assertTrue("Existing manual expansion keeps its waveform admission", f.latest.list.waveformReadAllowed)
        }
    }

    @Test
    @Config(shadows = [JournalHostIoShadow::class])
    fun successfulForegroundDeleteRetainsOnlyCurrentRevisionSurvivorWaveform() {
        val previousRoot = ServiceStateOsShadow.fixtureRoot
        val target = recording("delete-target")
        val directory = File(target.directoryId)
        val createdDirectory = directory.mkdirs()
        assertTrue(directory.isDirectory)
        assertFalse(File(target.id).exists())
        assertEquals(directory.absolutePath, File(target.id).parent)
        val waveform = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.4f })
        val survivor = a.copy(waveformData = waveform, waveformRevision = recordingWaveformRevision(a))
        val catalogSurvivor = a.copy(displayName = "renamed-survivor.wav")
        val corrupt = recording("corrupt-survivor")
        val corruptCache = corrupt.copy(
            waveformData = waveform.dropLast(1) + "?",
            waveformRevision = recordingWaveformRevision(corrupt),
        )
        val previous = b.copy(waveformData = waveform, waveformRevision = recordingWaveformRevision(b))
        val replacement = b.copy(fileIdentity = "replacement-b", displayName = "replacement.wav")
        val catalogReplacement = replacement.copy(
            waveformData = waveform,
            waveformRevision = recordingWaveformRevision(replacement),
        )
        @Suppress("UNCHECKED_CAST")
        val saveReadiness = DurableSaveJobs::class.java.getDeclaredField("mutableReadiness")
            .apply { isAccessible = true }.get(DurableSaveJobs) as MutableStateFlow<DurableSaveJobs.Readiness>
        val previousReadiness = saveReadiness.value
        ServiceStateOsShadow.fixtureRoot = directory.canonicalFile.toPath()
        try {
            // This fixture uses a plain Application, so startup recovery never publishes readiness.
            DurableSaveJobs.recovered()
            val activeRows = listOf(target, survivor, previous, corruptCache)
            Fixture(activeRows).use { f ->
                f.open()
                f.publishRefreshResult(activeRows)
                assertTrue("Expected a loaded presentation after catalog and save recovery",
                    f.latest.hasLoaded)
                assertEquals(survivor, f.latest.recordings.single { it.id == survivor.id })
                assertEquals(corruptCache, f.latest.recordings.single { it.id == corrupt.id })

                f.controller.deleteRecordings(listOf(target))
                f.settle()
                assertNotNull(f.latest.undo)
                // Model a target already removed before commit. Production foreground settlement
                // checks durable absence in the repository and takes its successful catalog path.
                f.replaceCatalog(listOf(catalogSurvivor, catalogReplacement, corruptCache))
                runBlocking { f.controller.finalizeDeletions() }
                f.settle()

                assertTrue(f.latest.hasLoaded)
                assertFalse(f.latest.loadFailed)
                val rows = f.latest.recordings.associateBy { it.id }
                assertEquals(setOf(survivor.id, replacement.id, corrupt.id), rows.keys)
                assertEquals(replacement, rows[replacement.id])
                assertEquals("An exact revision cannot retain malformed data", corrupt, rows[corrupt.id])
                assertEquals("The current metadata keeps the exact survivor's trusted waveform",
                    survivor.copy(displayName = catalogSurvivor.displayName), rows[survivor.id])
            }
        } finally {
            saveReadiness.value = previousReadiness
            ServiceStateOsShadow.fixtureRoot = previousRoot
            if (createdDirectory) assertTrue(directory.delete())
        }
    }

    @Test fun failedAuthoritativeRefreshDoesNotAdmitAutomaticWaveform() = Fixture(listOf(a), playing(a)).use { f ->
        f.open()
        val owner = checkNotNull(f.latest.list.expandedOwner)
        assertFalse(f.latest.list.waveformReadAllowed)
        f.publishRefreshResult(null)
        assertSame(owner, f.latest.list.expandedOwner)
        assertFalse(f.latest.list.waveformReadAllowed)
        assertNoAutoStart(owner)
    }

    private fun assertNoAutoStart(owner: InlinePlaybackRowOwner) {
        val row = InlinePlayerBookkeeping()
        var seeks = 0
        assertFalse(submitInlinePlaybackAutoStart(row, owner, prepared = true,
            lifecycleResumed = true, blocked = false) { seeks++; row.requestSeek(0, owner) })
        assertEquals(0, seeks)
        assertFalse(row.seeks.pending)
        assertNull(row.seekResumeOwner)
    }

    private fun playing(recording: RecordingEntity) = RecordingPlaybackState(recording = recording,
        prepared = true, playing = true, wantsPlayback = true, positionMillis = 400, durationMillis = 2_000)

    private fun recording(name: String): RecordingEntity {
        val directory = getSavedRecordingsDirectory(RuntimeEnvironment.getApplication())
        return RecordingEntity(File(directory, "$name.wav").absolutePath, "$name.wav", "audio/wav",
            1L, 2_000L, 192_044L, "PCM", RecordingStorageType.FILE, directory.absolutePath, "identity-$name",
            createdAtMillis = 1L, lastSeenAtMillis = 1L)
    }

    internal class NotificationFixture(
        rows: List<RecordingEntity>,
        private val target: RecordingEntity,
        plan: suspend (Context, List<RecordingEntity>) -> RecordingDeletionPlan = RecordingDeletionConsent::planDeletion,
        prompt: (List<RecordingDeletionConsentTarget>) -> kotlinx.coroutines.Deferred<Unit> = RecordingDeletionConsent::enqueueImmediate,
        ownsCatalog: Boolean = true,
    ) : AutoCloseable {
        private val activity = Robolectric.buildActivity(Activity::class.java).setup().visible()
        private var focused = true
        private val host = object : View(activity.get()) {
            override fun hasWindowFocus() = focused
        }
        private var scan = CompletableDeferred<List<RecordingEntity>>()
        val library: Fixture
        val completed = mutableListOf<RecordingEntity?>()
        var starts = 0
            private set

        init {
            activity.get().setContentView(host)
            library = Fixture(rows, host = host, refreshRecordings = { scan.await() }, plan = plan, prompt = prompt,
                ownsCatalog = ownsCatalog)
            library.lifecycle.currentState = Lifecycle.State.RESUMED
            library.open()
            assertTrue(library.controller.navigationAllowed())
            // Keep the startup frame parked, as in the new-row test. Subsequent requests use the real refresh queue.
            library.admitFirstRefresh()
        }

        fun setWindowFocus(value: Boolean) {
            focused = value
            activity.windowFocusChanged(value)
            library.settle()
            assertEquals(value, library.controller.navigationAllowed())
        }

        fun holdRefresh() { scan = CompletableDeferred() }

        fun request(token: String, selected: RecordingEntity = target) =
            request(RecordingPlaybackRequest(token, selected.id, selected.storageType, selected.fileIdentity))

        fun request(saved: RecordingPlaybackRequest) {
            holdRefresh()
            library.controller.requestPlayback(saved,
                beforePlayback = { starts++ },
                finished = { completed.add(it) },
            )
            library.settle()
        }

        fun completeRefresh(rows: List<RecordingEntity>) {
            assertTrue(scan.complete(rows))
            library.settle()
        }

        fun takeStart(): RecordingPlayback.Start {
            val intent = checkNotNull(shadowOf(library.context).nextStartedService)
            assertEquals(RecordingPlaybackService::class.java.name, intent.component?.className)
            return checkNotNull(RecordingPlayback.takeStart(
                intent.getLongExtra(RecordingPlaybackService.EXTRA_REQUEST, -1)))
        }

        fun assertNoStart() { assertNull(shadowOf(library.context).nextStartedService) }

        override fun close() {
            try {
                library.close()
            } finally {
                RecordingPlayback.stop(target)
                activity.pause().stop().destroy()
            }
        }
    }

    internal class Fixture(
        rows: List<RecordingEntity>,
        initialPlayback: RecordingPlaybackState = RecordingPlaybackState(),
        host: View? = null,
        refreshRecordings: suspend (Context) -> List<RecordingEntity> = RecordingRepository::refresh,
        plan: suspend (Context, List<RecordingEntity>) -> RecordingDeletionPlan = RecordingDeletionConsent::planDeletion,
        prompt: (List<RecordingDeletionConsentTarget>) -> kotlinx.coroutines.Deferred<Unit> = RecordingDeletionConsent::enqueueImmediate,
        private val ownsCatalog: Boolean = true,
    ) : LifecycleOwner, AutoCloseable {
        private val previousFeedback = AppFeedbackCenter.events.value.toList()
        override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.STARTED }
        val context: Application = RuntimeEnvironment.getApplication()
        private val dispatcher = OwnerDispatcher()
        private val parent = CoroutineScope(dispatcher)
        private val parentJob = checkNotNull(parent.coroutineContext[Job])
        private val frames = HeldFrames()
        private val playback = MutableStateFlow(initialPlayback)
        private val deletionReceipt = CompletableDeferred<RecordingDeletionBatchResult>()
        private val dao = RecordingDatabase.getInstance(context).recordingDao()
        val input = NativeLibraryInput(false, rows, NativeLibraryCallbacks())
        val publications = mutableListOf<NativeLibraryPresentation>()
        var onPublish: (NativeLibraryPresentation) -> Unit = {}
        val latest: NativeLibraryPresentation get() = publications.last()
        val controller: NativeLibraryController

        init {
            if (ownsCatalog) replaceCatalog(rows)
            controller = NativeLibraryController(context, host ?: View(context), this, parent, frames, null, input,
                submitBackgroundDeletion = { _, _ -> deletionReceipt }, playbackState = playback, refreshRecordings = refreshRecordings,
                planDeletion = plan, enqueueDeletionPrompt = prompt,
                publish = { onPublish(it); publications.add(it) })
            settle()
        }

        fun replaceCatalog(rows: List<RecordingEntity>) = runBlocking {
            val retainedIds = rows.map { it.id }.toSet()
            dao.applyChanges(rows, dao.listAll().map { it.id }.filterNot { it in retainedIds })
            assertEquals("Fixture rows must survive real catalog decoding", rows.toSet(), dao.listAll().toSet())
        }

        fun admitFirstRefresh(): Boolean = NativeLibraryController::class.java.getDeclaredMethod("admitFirstRefresh")
            .apply { isAccessible = true }.invoke(controller) as Boolean

        fun publishRefreshResult(rows: List<RecordingEntity>?) {
            // Seed only the completed scanner result while its first frame remains parked. The
            // real queued deliver() still reconciles visible rows, validates opening transport,
            // spends the auto-start grant, and publishes. This does not test repository scanning.
            val type = NativeLibraryController::class.java
            if (rows != null) type.getDeclaredMethod("setRecordings", List::class.java)
                .apply { isAccessible = true }.invoke(controller, rows)
            type.getDeclaredMethod("finishScan", java.lang.Boolean.TYPE)
                .apply { isAccessible = true }.invoke(controller, rows != null)
            controller.dateFormattingChanged()
            settle()
        }

        fun beginOpen() { controller.bind(input.copy(active = true)) }
        fun finishOpen() {
            // The real catalog read runs on IO. Drain only owner continuations until it reaches
            // the held first frame; no scan, 250 ms refresh timer, or provider work is admitted.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (frames.pending.get() == 0) {
                dispatcher.drain()
                if (frames.pending.get() != 0) break
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Library catalog read did not reach its first frame" }
                checkNotNull(dispatcher.tasks.poll(remaining, TimeUnit.NANOSECONDS)) {
                    "Library catalog read did not resume its owner"
                }.run()
            }
            settle()
        }
        fun open() { beginOpen(); finishOpen() }
        fun hide() { controller.bind(input); settle(); assertEquals(0, frames.pending.get()) }
        fun setPlaybackWithoutDelivery(state: RecordingPlaybackState) { playback.value = state }
        fun emit(state: RecordingPlaybackState) { playback.value = state; settle() }
        fun settle() {
            repeat(20) {
                dispatcher.drain()
                ShadowLooper.idleMainLooper()
                if (dispatcher.tasks.isEmpty()) return
            }
            error("Library owner did not settle within twenty dispatch turns")
        }
        override fun close() {
            var failure: Throwable? = null
            fun cleanup(action: () -> Unit) {
                failure = closePreservingPrimaryFailure(failure, action)
            }
            cleanup { controller.close() }
            cleanup { parent.cancel() }
            cleanup { deletionReceipt.cancel() }
            cleanup(::awaitOwnerCompletion)
            if (parentJob.isCompleted) {
                cleanup(::acknowledgeOwnedFeedback)
                if (ownsCatalog) {
                    cleanup {
                        runBlocking { dao.applyChanges(emptyList(), dao.listAll().map { it.id }) }
                        RecordingDatabase.resetAfterCorruption()
                    }
                }
            }
            failure?.let { throw it }
        }

        private fun awaitOwnerCompletion() {
            // NativeLibraryController's scope is a child of this exact fixture Job. Cancellation
            // can still be returning from IO; an empty dispatcher queue alone is not completion.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (!parentJob.isCompleted) {
                settle()
                if (parentJob.isCompleted) break
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) {
                    "Library owner did not complete: parent=$parentJob; children=${parentJob.children.toList()}; " +
                        "queued=${dispatcher.tasks.size}; feedback=${AppFeedbackCenter.events.value}"
                }
                dispatcher.tasks.poll(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(10)), TimeUnit.NANOSECONDS)?.run()
            }
            settle()
            assertEquals("Library fixture retained a frame waiter after owner completion", 0, frames.pending.get())
        }

        private fun acknowledgeOwnedFeedback() {
            val previousIds = previousFeedback.map { it.id }.toSet()
            val ownedIds = AppFeedbackCenter.events.value.map { it.id }.filterNot { it in previousIds }.toSet()
            // Rejected notification requests publish real feedback without a feedback host in
            // this fixture. Retire only its new events after the controller owner has completed.
            for (ignored in ownedIds) {
                val head = AppFeedbackCenter.events.value.firstOrNull() ?: break
                if (head.id !in ownedIds) break
                AppFeedbackCenter.acknowledge(head.id)
            }
            check(AppFeedbackCenter.events.value.none { it.id in ownedIds }) {
                "Library feedback remains behind a foreign queue head; unrelated feedback was preserved; " +
                    "previousFeedback=$previousFeedback; ownedIds=$ownedIds; " +
                    "currentFeedback=${AppFeedbackCenter.events.value}; parent=$parentJob"
            }
            assertEquals("Library cleanup must preserve the exact pre-fixture feedback queue",
                previousFeedback, AppFeedbackCenter.events.value)
        }
    }

    private class OwnerDispatcher : CoroutineDispatcher() {
        val tasks = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.add(block) }
        fun drain() { while (true) (tasks.poll() ?: return).run() }
    }

    private class HeldFrames : MonotonicFrameClock {
        val pending = AtomicInteger()
        override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = suspendCancellableCoroutine { continuation ->
            pending.incrementAndGet()
            continuation.invokeOnCancellation { pending.decrementAndGet() }
        }
    }
}
