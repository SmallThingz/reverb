package app.smallthingz.reverb

import android.app.Application
import android.os.Looper
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAudioTrack

/** Old-compatible Range API oracle: unexpected shuttle errors use its existing failure callback. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, PreviewBoundaryTrackShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class RangeShuttleFailureDeliveryTest {
    @Test fun rangeStartupWriteFailureReachesExistingPreviewHandlerExactlyOnce() = fixture(1) { state, errors ->
        state.beginFineAdjust(1f)
        awaitWorker(state)
        assertTrue("Failure delivery belongs to main", errors.isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, errors.size)
        assertTrue(errors.single() is IOException)
        assertEquals("Audio shuttle write failed: -2", errors.single().message)
        assertFalse(PreviewBoundaryTrackShadow.single().events.any { it.first == "play" })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, errors.size)
    }

    @Test fun rangeWriteFailureAfterPlayStillReportsOnceWithoutARecoveryCallback() = fixture(2) { state, errors ->
        state.beginFineAdjust(1f)
        awaitWorker(state)
        assertEquals(1, PreviewBoundaryTrackShadow.single().events.count { it.first == "play" })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, errors.size)
        assertTrue(errors.single() is IOException)
        assertEquals("Audio shuttle write failed: -2", errors.single().message)
    }

    @Test fun queuedRangeFailureIsSuppressedAfterPauseLifecycleLossOrClose() {
        for (cancel in listOf<(RangeExportEditorState) -> Unit>(
            { it.pausePreview() }, { it.setPlaybackAllowed(false) }, { it.close() },
        )) fixture(1) { state, errors ->
            state.beginFineAdjust(1f)
            awaitWorker(state) // The failure has posted; main has not delivered it.
            cancel(state)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(errors.isEmpty())
        }
    }

    @Test fun contractionEpochChangeAndNormalGestureEndDoNotReportPlaybackFailure() =
        fixture(0, blockFirstWrite = true) { state, errors ->
            state.beginFineAdjust(1f)
            assertTrue(PreviewBoundaryTrackShadow.writeEntered.await(5, TimeUnit.SECONDS))
            state.fineAdjust(.4f)
            state.updateFineAdjustShuttle(1f)
            PreviewBoundaryTrackShadow.allowWriteReturn.countDown()
            assertTrue(PreviewBoundaryTrackShadow.played.await(5, TimeUnit.SECONDS))
            assertEquals(1, PreviewBoundaryTrackShadow.instances().size)
            state.endFineAdjust()
            awaitWorker(state)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(errors.isEmpty())
        }

    private fun controller(state: RangeExportEditorState) = RangeExportEditorState::class.java
        .getDeclaredField("previewController").apply { isAccessible = true }.get(state) as TimelineAudioPreviewController

    private fun awaitWorker(state: RangeExportEditorState) {
        val worker = TimelineAudioPreviewController::class.java.getDeclaredField("executor")
            .apply { isAccessible = true }.get(controller(state)) as ExecutorService
        worker.submit {}.get(5, TimeUnit.SECONDS)
    }

    private fun fixture(failWriteAt: Int, blockFirstWrite: Boolean = false,
                        test: (RangeExportEditorState, List<Throwable>) -> Unit) {
        check(ServiceStateOsShadow.fixtureRoot == null)
        val root = Files.createTempDirectory("range-shuttle-failure-")
        val cleanup = PreviewFixtureCleanup()
        val errors = CopyOnWriteArrayList<Throwable>()
        val releaseFailures = CopyOnWriteArrayList<Throwable>()
        var state: RangeExportEditorState? = null
        var store: PersistentAudioChunkStore? = null
        var snapshot: ReverbService.TimelineSnapshot? = null
        var initialized = false
        var drained = true
        try {
            JournalHostIoShadow.reset()
            ServiceStateOsShadow.fixtureRoot = root
            PreviewBoundaryTrackShadow.reset(blockFirstWrite)
            initialized = true
            PreviewBoundaryTrackShadow.maximumWrite = Int.MAX_VALUE
            PreviewBoundaryTrackShadow.failWriteAt = failWriteAt
            ShadowAudioTrack.setMinBufferSize(256)
            val ownedStore = PersistentAudioChunkStore(File(root.toFile(), "chunks"),
                overwriteOldest = false, directorySync = {}).also { store = it }
            ownedStore.configure(RetentionMode.SIZE, 2_000_000L, 96_000, 1, PcmSampleFormat.PCM_16)
            val pcm = ByteArray(192_000) { (if (it % 2 == 0) 0x20 else 0x03).toByte() }
            assertEquals(pcm.size, ownedStore.append(pcm, 0, pcm.size))
            ownedStore.sealActiveChunk()
            val retained = ReverbService.TimelineSnapshot(checkNotNull(ownedStore.acquireRange(0.0, 1.0)))
                .also { snapshot = it }
            val editor = RangeExportEditorState(1f,
                onPreviewReleaseFailure = { releaseFailures += it },
                onPreviewFailure = { errors += it }).also { state = it }
            editor.attachSnapshot(retained)
            test(editor, errors)
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            if (initialized) {
                PreviewBoundaryTrackShadow.allowWriteReturn.countDown()
                PreviewBoundaryTrackShadow.allowResizeReturn.countDown()
            }
            state?.let {
                if (!cleanup.attempt { it.close() }) drained = false
                if (!cleanup.stopWorkers(controller(it))) drained = false
            }
            cleanup.attempt { shadowOf(Looper.getMainLooper()).idle() }
            releaseFailures.forEach(cleanup::record)
            if (drained) {
                if (initialized) PreviewBoundaryTrackShadow.instances().forEach { track ->
                    cleanup.attempt { assertEquals(1, track.events.count { it.first == "release" }) }
                }
                cleanup.attempt { snapshot?.close() }
                cleanup.attempt { store?.close() }
                cleanup.attempt { JournalHostIoShadow.finishFixture()?.let { throw it } }
                ServiceStateOsShadow.fixtureRoot = null
                if (cleanup.failure == null) cleanup.attempt { check(root.toFile().deleteRecursively()) }
            } else cleanup.record(AssertionError("Retained live-owner fixture at $root"))
        }
        cleanup.throwIfFailed()
    }
}
