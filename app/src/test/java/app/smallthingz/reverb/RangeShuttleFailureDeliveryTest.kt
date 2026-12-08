package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFineSeekGesture
import android.app.Application
import android.os.Looper
import android.widget.FrameLayout
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.util.ReflectionHelpers

/** Open the ordinary Home page on a retained PCM lease. Observe the existing failure handlers
 * while still delivering to the page, including its real error sheet and lifecycle collector. */
abstract class RangeShuttleHomeFixture : HomeRecorderFixture() {
    internal fun mountHome(snapshot: ReverbService.TimelineSnapshot, failures: MutableList<Throwable>,
                           releaseFailures: MutableList<Throwable>): NativeHomeRangePreview {
        val mount = FrameLayout(activity)
        activity.setContentView(mount)
        val service = recorder()
        connect(service)
        val callbacks = Shadow.extract<HomeClearServiceShadow>(service)
        callbacks.reads.last().state(1, false, ReverbService.BufferSlot.ONE_SHOT, 1f, 192_000L,
            0f, 0L, true, false, true, RetentionMode.TIME, false)
        screen.action("home.range.one", "")
        assertEquals(ReverbService.BufferSlot.ONE_SHOT, callbacks.snapshotSlots.single())
        callbacks.snapshotReply(snapshot)
        val draft = ReflectionHelpers.getField<Any>(screen, "draft")
        assertSame(snapshot, ReflectionHelpers.getField<Any>(draft, "snapshot"))
        val content = ReflectionHelpers.getField<NativeHomeRangeContent>(draft, "content")
        RangeViewSlots.mount(mount, content.id, 0, 0, 240, 96)
        assertTrue(content.fineInputReady)
        val preview = ReflectionHelpers.getField<NativeHomeRangePreview>(draft, "preview")
        val deliver = ReflectionHelpers.getField<(Throwable?) -> Unit>(preview, "failed")
        val observe: (Throwable?) -> Unit = { error ->
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            failures += checkNotNull(error)
            deliver(error)
        }
        ReflectionHelpers.setField(preview, "failed", observe)
        val player = audio(preview)
        val report = ReflectionHelpers.getField<(Throwable) -> Unit>(player, "onTrackReleaseFailure")
        val recordRelease: (Throwable) -> Unit = { error -> releaseFailures += error; report(error) }
        ReflectionHelpers.setField(player, "onTrackReleaseFailure", recordRelease)
        main.idle()
        return preview
    }

    internal fun begin(rate: Float): NativeFineSeekGesture =
        checkNotNull(screen.page().items.single { it.kind == "fine-seek" }.fineSeek?.begin?.invoke(rate))

    internal fun audio(preview: NativeHomeRangePreview): TimelineAudioPreviewController =
        ReflectionHelpers.getField(preview, "player")

    internal fun awaitWorker(player: TimelineAudioPreviewController) {
        ReflectionHelpers.getField<ExecutorService>(player, "executor").submit {}.get(5, TimeUnit.SECONDS)
    }

    internal fun assertPinReleased(pin: ReverbService.TimelineSnapshot) {
        val deadline = HostTestDeadline(5_000)
        while (deadline.hasTimeLeft()) {
            try { pin.channelCount } catch (_: IllegalStateException) { return }
            Thread.sleep(1)
        }
        fail("Home did not release the retired snapshot")
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, PreviewBoundaryTrackShadow::class, HomeClearServiceShadow::class,
        RangeMathLoaderShadow::class, RangeMathRasterShadow::class, InlineRangeLayersShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService", "app.smallthingz.reverb.ReverbAndroidRuntime",
        "app.smallthingz.nativecomponents.reverb.NativeLibraryRaster", "app.smallthingz.nativecomponents.reverb.RangeLayers"])
@LooperMode(LooperMode.Mode.PAUSED)
class RangeShuttleFailureDeliveryTest : RangeShuttleHomeFixture() {
    @Test fun rangeStartupWriteFailureReachesExistingPreviewHandlerExactlyOnce() = fixture(1) { state, errors ->
        begin(1f)
        awaitWorker(audio(state))
        assertTrue("Failure delivery belongs to main", errors.isEmpty())
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, errors.size)
        assertTrue(errors.single() is IOException)
        assertEquals("Audio shuttle write failed: -2", errors.single().message)
        assertEquals(actionableErrorMessage(activity, activity.getString(R.string.audio_preview_failed), errors.single()),
            screen.page().sheet?.message)
        assertFalse(PreviewBoundaryTrackShadow.single().events.any { it.first == "play" })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, errors.size)
    }

    @Test fun rangeWriteFailureAfterPlayStillReportsOnceWithoutARecoveryCallback() = fixture(2) { state, errors ->
        begin(1f)
        awaitWorker(audio(state))
        assertEquals(1, PreviewBoundaryTrackShadow.single().events.count { it.first == "play" })
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, errors.size)
        assertTrue(errors.single() is IOException)
        assertEquals("Audio shuttle write failed: -2", errors.single().message)
        assertEquals(actionableErrorMessage(activity, activity.getString(R.string.audio_preview_failed), errors.single()),
            screen.page().sheet?.message)
    }

    @Test fun queuedRangeFailureIsSuppressedAfterPauseLifecycleLossOrClose() {
        // Keep the main queue paused after the worker exits. The production StateFlow
        // collector also has to revoke a draft when Library claims normal playback.
        for (loss in listOf("pause", "lifecycle", "close", "playback")) fixture(1) { state, errors ->
            val playback = if (loss == "playback") Robolectric.buildService(RecordingPlaybackService::class.java).get() else null
            val gesture = begin(1f)
            awaitWorker(audio(state))
            assertTrue(errors.isEmpty())
            when (loss) {
                "pause" -> state.pause()
                "lifecycle" -> controller.pause()
                "close" -> screen.action("draft.cancel", "")
                "playback" -> {
                    val service = checkNotNull(playback)
                    val previous = RecordingPlayback.state.value
                    RecordingPlayback.attach(service)
                    try {
                        RecordingPlayback.publish(service, previous.copy(wantsPlayback = true))
                        assertFalse(gesture.shuttle(1f, 0f))
                    } finally {
                        RecordingPlayback.publish(service, previous)
                        RecordingPlayback.detach(service)
                    }
                }
            }
            try {
                main.idle()
                assertTrue(loss, errors.isEmpty())
            } finally { if (loss == "lifecycle") controller.resume() }
        }
    }

    @Test fun contractionEpochChangeAndNormalGestureEndDoNotReportPlaybackFailure() =
        fixture(0, blockFirstWrite = true) { state, errors ->
            val gesture = begin(1f)
            assertTrue(PreviewBoundaryTrackShadow.writeEntered.await(5, TimeUnit.SECONDS))
            assertTrue(gesture.commit(.4f, 0f))
            assertTrue(gesture.shuttle(1f, 0f))
            PreviewBoundaryTrackShadow.allowWriteReturn.countDown()
            assertTrue(PreviewBoundaryTrackShadow.played.await(5, TimeUnit.SECONDS))
            assertEquals(1, PreviewBoundaryTrackShadow.instances().size)
            assertTrue(gesture.finish())
            awaitWorker(audio(state))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(errors.isEmpty())
        }

    private fun fixture(failWriteAt: Int, blockFirstWrite: Boolean = false,
                        test: (NativeHomeRangePreview, List<Throwable>) -> Unit) {
        check(ServiceStateOsShadow.fixtureRoot == null)
        val root = Files.createTempDirectory("range-shuttle-failure-")
        val cleanup = PreviewFixtureCleanup()
        val errors = CopyOnWriteArrayList<Throwable>()
        val releaseFailures = CopyOnWriteArrayList<Throwable>()
        var state: NativeHomeRangePreview? = null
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
            val editor = mountHome(retained, errors, releaseFailures).also { state = it }
            test(editor, errors)
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            if (initialized) {
                PreviewBoundaryTrackShadow.allowWriteReturn.countDown()
                PreviewBoundaryTrackShadow.allowResizeReturn.countDown()
            }
            if (!cleanup.attempt { screen.stop() }) drained = false
            state?.let { if (!cleanup.stopWorkers(audio(it))) drained = false }
            cleanup.attempt { shadowOf(Looper.getMainLooper()).idle() }
            releaseFailures.forEach(cleanup::record)
            if (drained) {
                if (initialized) PreviewBoundaryTrackShadow.instances().forEach { track ->
                    cleanup.attempt { assertEquals(1, track.events.count { it.first == "release" }) }
                }
                cleanup.attempt { snapshot?.let { if (state == null) it.close() else assertPinReleased(it) } }
                cleanup.attempt { store?.close() }
                cleanup.attempt { JournalHostIoShadow.finishFixture()?.let { throw it } }
                ServiceStateOsShadow.fixtureRoot = null
                if (cleanup.failure == null) cleanup.attempt { check(root.toFile().deleteRecursively()) }
            } else cleanup.record(AssertionError("Retained live-owner fixture at $root"))
        }
        cleanup.throwIfFailed()
    }
}
