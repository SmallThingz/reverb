package app.smallthingz.reverb

import android.app.Application
import android.media.AudioTrack
import android.os.Looper
import android.widget.FrameLayout
import androidx.lifecycle.lifecycleScope
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAudioTrack
import org.robolectric.util.ReflectionHelpers

/** Drive the native Home gesture and the Library prepared WAV transport through AudioTrack. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, RangeTransportTrackShadow::class, HomeClearServiceShadow::class,
        RangeMathLoaderShadow::class, RangeMathRasterShadow::class, InlineRangeLayersShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService", "app.smallthingz.reverb.ReverbAndroidRuntime",
        "app.smallthingz.nativecomponents.reverb.NativeLibraryRaster", "app.smallthingz.nativecomponents.reverb.RangeLayers"])
@LooperMode(LooperMode.Mode.PAUSED)
class RangeShuttleTransportTest : RangeShuttleHomeFixture() {

    @Test fun observationsTagPositiveThenZeroCountersWithNewTransportEpoch() =
        homeFixture(editEnd = false) { state ->
            val gesture = begin(1f)
            reached(RangeTransportTrackShadow.oldWriteEntered)
            RangeTransportTrackShadow.allowOldWrite.countDown()
            assertTrue(RangeTransportTrackShadow.played.tryAcquire(5, TimeUnit.SECONDS))
            val preview = audio(state)
            fun observeWhen(predicate: (PreviewTrackObservation) -> Boolean): PreviewTrackObservation {
                val deadline = HostTestDeadline(5_000)
                while (deadline.hasTimeLeft()) {
                    preview.observeTrack()?.let { if (predicate(it)) return it }
                    Thread.sleep(2L)
                }
                throw AssertionError("Expected transport observation was not published")
            }
            val before = observeWhen { it.playbackHeadFrames > 0L }
            // An empty interval deliberately prevents re-prime from hiding the reset-to-zero.
            // This tests the controller's interval API, not editor minimum-duration policy.
            preview.updateShuttle(.5, 1f, .5, .5)
            val empty = observeWhen { it.transportEpoch > before.transportEpoch }
            assertSame(before.identity, empty.identity)
            assertEquals(before.epoch, empty.epoch)
            assertEquals(before.transportEpoch + 1L, empty.transportEpoch)
            assertEquals(0L, empty.playbackHeadFrames)
            assertEquals(0L, empty.acceptedWriteFrames)
            // Reopening the interval preserves this transport and must advance from zero.
            preview.updateShuttle(.5, 1f, .5, 1.0)
            assertTrue(RangeTransportTrackShadow.played.tryAcquire(5, TimeUnit.SECONDS))
            val resumed = observeWhen { it.playbackHeadFrames > 0L }
            assertSame(before.identity, resumed.identity)
            assertEquals(empty.transportEpoch, resumed.transportEpoch)
            assertTrue(resumed.acceptedWriteFrames >= resumed.playbackHeadFrames)
            assertEquals(1, RangeTransportTrackShadow.tracks.size)
            assertTrue(gesture.finish())
        }

    @Test fun movingStartForwardReusesTrackAndFlushesLateOldWriteBeforeNewSelectionPlays() =
        contractingGesture(editEnd = false, rate = 1f)

    @Test fun movingEndBackwardReusesTrackAndDiscardsOldReverseTailBeforeNewSelectionPlays() =
        contractingGesture(editEnd = true, rate = -1f)

    private fun contractingGesture(editEnd: Boolean, rate: Float) = homeFixture(editEnd) {
        val endpoint = if (editEnd) "range.end" else "range.start"
        screen.action(endpoint, if (editEnd) "1.0" else "0.0")
        val gesture = begin(rate)
        reached(RangeTransportTrackShadow.oldWriteEntered)
        val track = RangeTransportTrackShadow.tracks.single()
        assertEquals(96_000, track.platformTrack.sampleRate)
        repeat(40) {
            assertTrue(gesture.commit(rate * .01f, 0f))
            assertTrue(gesture.shuttle(rate, 0f))
        }
        assertEquals(if (editEnd) .6f else .4f,
            screen.page().items.single { it.id == endpoint }.value.toFloat(), .00001f)
        reached(RangeTransportTrackShadow.paused)
        assertTrue(track.playedQueues.isEmpty())
        RangeTransportTrackShadow.allowOldWrite.countDown()
        assertTrue("Latest selection must re-prime", RangeTransportTrackShadow.played.tryAcquire(5, TimeUnit.SECONDS))
        assertEquals("Contraction must reuse the physical track", 1, RangeTransportTrackShadow.tracks.size)
        assertSame(track, RangeTransportTrackShadow.tracks.single())
        assertEquals("Held contractions coalesce into one reset", 1, track.flushes)
        assertEquals(1, track.playedQueues.size)
        assertBoundedPcm(track.playedQueues.single())
        assertTrue(track.events.indexOf("pause") < track.events.indexOf("old-write-return"))
        assertTrue(track.events.indexOf("old-write-return") < track.events.indexOf("flush"))
        assertTrue(track.events.indexOf("flush") < track.events.indexOf("play"))

        // Exercise another contraction after reset/playing, not only the coalesced startup.
        assertTrue(gesture.commit(rate * .02f, 0f))
        assertTrue(gesture.shuttle(rate, 0f))
        assertTrue("A second reset must re-prime", RangeTransportTrackShadow.played.tryAcquire(5, TimeUnit.SECONDS))
        assertSame(track, RangeTransportTrackShadow.tracks.single())
        assertEquals(2, track.flushes)
        assertBoundedPcm(track.playedQueues.last())
        assertTrue(gesture.finish())
    }

    @Test fun cancellationWhileResetWaitsForOldWriteNeverReprimesOrResumes() {
        for (loss in listOf("gesture end", "pause", "lifecycle", "close")) homeFixture(editEnd = false) { state ->
            val gesture = begin(1f)
            reached(RangeTransportTrackShadow.oldWriteEntered)
            assertTrue(gesture.commit(.4f, 0f))
            assertTrue(gesture.shuttle(1f, 0f))
            reached(RangeTransportTrackShadow.paused)
            when (loss) {
                "gesture end" -> assertTrue(gesture.finish())
                "pause" -> state.pause()
                "lifecycle" -> controller.pause()
                "close" -> screen.action("draft.cancel", "")
            }
            try {
                RangeTransportTrackShadow.allowOldWrite.countDown()
                gesture.shuttle(1f, 0f)
                screen.stop()
                assertTrue(PreviewFixtureCleanup().stopWorkers(audio(state)))
                assertFalse(state.playing)
                assertEquals(1, RangeTransportTrackShadow.tracks.size)
                assertTrue(RangeTransportTrackShadow.tracks.single().playedQueues.isEmpty())
            } finally { if (loss == "lifecycle") controller.resume() }
        }
    }

    @Test fun directionReversalStillRetiresPhysicalOwnerAndNeverPlaysItsLateWrite() =
        homeFixture(editEnd = false) {
            val gesture = begin(1f)
            reached(RangeTransportTrackShadow.oldWriteEntered)
            assertTrue(gesture.shuttle(-1f, .5f))
            reached(RangeTransportTrackShadow.paused)
            RangeTransportTrackShadow.allowOldWrite.countDown()
            assertTrue(RangeTransportTrackShadow.played.tryAcquire(5, TimeUnit.SECONDS))
            assertEquals(2, RangeTransportTrackShadow.tracks.size)
            assertTrue(RangeTransportTrackShadow.tracks.first().playedQueues.isEmpty())
            assertTrue(gesture.finish())
        }

    @Test fun trimContractionResetFailureRecoversSameGestureExactlyOnce() {
        resetFailureRecovery("current")
        recoverMountedTrimPreview()
        rejectedLibraryHandoff(cancelled = false)
    }

    @Test fun cancellationAfterResetFailurePostsRecoverySuppressesItsDelivery() {
        resetFailureRecovery("cancel-after-post")
        rejectedLibraryHandoff(cancelled = true)
    }

    @Test fun reversalDuringResetFailureCannotRecoverTheReplacedGesture() =
        resetFailureRecovery("reverse-before-failure")

    private fun recoverMountedTrimPreview() {
        val failure = IllegalStateException("trim flush failed")
        libraryFixture(expectedResetFailure = failure) { range, owner ->
            RangeTransportTrackShadow.allowOldWrite.countDown()
            range.togglePreview()
            assertTrue(RangeTransportTrackShadow.played.tryAcquire(5, TimeUnit.SECONDS))
            // Keep the ordinary preview's completion queued. The trim gesture takes
            // over an audible preview and therefore has a real obligation to resume.
            assertTrue(range.previewPlaying)
            val gesture = checkNotNull(range.beginFineSeek(1f) { true })
            awaitMainCondition { RangeTransportTrackShadow.played.availablePermits() == 1 }
            val shuttle = RangeTransportTrackShadow.tracks.last()
            assertFalse(range.previewPlaying)
            RangeTransportTrackShadow.resetFailure = failure
            RangeTransportTrackShadow.failureAt = "flush"
            assertTrue(gesture.commit(.3f, 0f))
            assertEquals(400, range.start)
            assertTrue(gesture.shuttle(1f, 0f))
            reached(RangeTransportTrackShadow.failureEntered)
            RangeTransportTrackShadow.allowFailure.countDown()
            awaitWorker(owner)
            assertTrue(range.gestureActive)
            awaitMainCondition { RangeTransportTrackShadow.played.availablePermits() == 2 }
            assertFalse(range.gestureActive)
            assertFalse(gesture.finish())
            main.idle()
            assertEquals(3, RangeTransportTrackShadow.tracks.size)
            assertEquals(1, shuttle.playedQueues.size)
            assertEquals(1, RangeTransportTrackShadow.tracks.last().playedQueues.size)
        }
    }

    /** Fail the real trim owner's main-thread handoff after the worker has primed PCM.
     * A callback exception retires the gesture through Library recovery. Cancellation
     * belongs to the input owner and must not synthesize that recovery callback. */
    private fun rejectedLibraryHandoff(cancelled: Boolean) = libraryFixture { range, owner ->
        val input = Job()
        var failHandoff = false
        var attempted = 0
        var handoffLooper: Looper? = null
        var primed = false
        try {
            val gesture = checkNotNull(range.beginFineSeek(1f) {
                if (failHandoff) {
                    failHandoff = false
                    attempted++
                    primed = RangeTransportTrackShadow.tracks.single().queuedPcm().isNotEmpty()
                    handoffLooper = Looper.myLooper()
                    input.ensureActive()
                    throw IllegalStateException("Library handoff rejected")
                }
                true
            })
            reached(RangeTransportTrackShadow.oldWriteEntered)
            val track = RangeTransportTrackShadow.tracks.single()
            if (cancelled) input.cancel()
            failHandoff = true
            RangeTransportTrackShadow.allowOldWrite.countDown()
            awaitMainCondition { attempted == 1 }
            awaitWorker(owner)
            main.idle()
            assertEquals(1, attempted)
            assertSame(Looper.getMainLooper(), handoffLooper)
            assertTrue(primed)
            assertTrue("Rejected handoff must stay silent", track.playedQueues.isEmpty())
            assertEquals("Only the failed handoff should run Library recovery", cancelled, range.gestureActive)
            gesture.cancel()
            main.idle()
            assertFalse(range.gestureActive)
            assertFalse(range.previewPlaying)
            assertEquals(1, attempted)
        } finally { input.cancel() }
    }

    private fun resetFailureRecovery(interruption: String) {
        for (stage in listOf("pause", "flush")) {
            val failure = IllegalStateException("injected reset $stage failure")
            libraryFixture(expectedResetFailure = failure) { range, owner ->
                val recording = range.row
                var started = 0
                var recovered = 0
                RangeTransportTrackShadow.allowOldWrite.countDown()
                // Null ordinaryAuthority is the real Library trim route. Its callback is
                // still required when an already-audible, resume-intending trim fails.
                owner.startRecordingShuttle(activity, recording,
                    atSeconds = .1, rate = 1f, fromSeconds = .1, untilSeconds = .9,
                    onStarted = { started++ }, onFailureAfterStart = { recovered++ })
                awaitMainCondition { RangeTransportTrackShadow.played.availablePermits() == 1 }
                assertEquals(1, started)
                val oldTrack = RangeTransportTrackShadow.tracks.single()
                RangeTransportTrackShadow.failureAt = stage
                RangeTransportTrackShadow.resetFailure = failure
                owner.updateShuttle(.4, 1f, .4, .9)
                reached(RangeTransportTrackShadow.failureEntered)
                if (interruption == "reverse-before-failure") {
                    owner.updateShuttle(.6, -1f, .4, .9)
                }
                RangeTransportTrackShadow.allowFailure.countDown()
                if (interruption == "reverse-before-failure") {
                    awaitMainCondition { RangeTransportTrackShadow.played.availablePermits() == 2 }
                    assertEquals(2, started)
                    assertEquals(2, RangeTransportTrackShadow.tracks.size)
                    owner.stop()
                }
                // The worker posts recovery before exiting. Keep main paused until the
                // barrier, so cancellation-after-post deterministically wins delivery.
                awaitWorker(owner)
                if (interruption == "cancel-after-post") owner.stop()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(if (interruption == "current") 1 else 0, recovered)
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals("Recovery must not duplicate", if (interruption == "current") 1 else 0, recovered)
                assertEquals("Failed old owner must not replay", 1, oldTrack.playedQueues.size)
            }
        }
    }

    @Test fun delayedNonunityResetPrimesStaleCommandOnSameTrackWithoutRepeatingHandoff() =
        withClockedLibrary { range, owner, now ->
            var started = 0
            RangeTransportTrackShadow.allowOldWrite.countDown()
            owner.startRecordingShuttle(activity, range.row,
                atSeconds = .1, rate = 2f, fromSeconds = .1, untilSeconds = .9,
                onStarted = { started++ }, onFailureAfterStart = { fail("Unexpected shuttle recovery") })
            awaitMainCondition { RangeTransportTrackShadow.played.availablePermits() == 1 }
            assertEquals(1, started)
            val track = RangeTransportTrackShadow.tracks.single()
            assertExcludedSentinel(track.playedQueues.single())
            RangeTransportTrackShadow.holdNextFlush = true
            owner.updateShuttle(.4, 2f, .4, .9)
            reached(RangeTransportTrackShadow.flushEntered)
            // Command and clock are aligned: publication was at zero; the native
            // reset is held until it is well past the 24 ms projection window.
            now.set(100_000_000L)
            RangeTransportTrackShadow.allowFlush.countDown()
            awaitMainCondition { RangeTransportTrackShadow.played.availablePermits() == 2 }
            assertSame(track, RangeTransportTrackShadow.tracks.single())
            assertEquals(1, track.flushes)
            assertEquals("Re-prime must not repeat Library handoff", 1, started)
            assertBoundedPcm(track.playedQueues.last())
        }

    @Test fun staleNonunityReprimeRejectsPendingOldHandoffAndDeliversReplacementOnce() =
        withClockedLibrary { range, owner, now ->
            var started = 0
            owner.startRecordingShuttle(activity, range.row,
                atSeconds = .1, rate = 2f, fromSeconds = .1, untilSeconds = .9,
                onStarted = { started++ }, onFailureAfterStart = { fail("Unexpected shuttle recovery") })
            reached(RangeTransportTrackShadow.oldWriteEntered)
            main.idle() // Drain unrelated work while the first write is still held.
            RangeTransportTrackShadow.allowOldWrite.countDown()
            val deadline = HostTestDeadline(5_000)
            while (main.isIdle && deadline.hasTimeLeft()) Thread.sleep(1L)
            assertFalse("Initial handoff must be queued without main dispatch", main.isIdle)
            assertEquals(0, started)
            val track = RangeTransportTrackShadow.tracks.single()
            assertTrue(track.playedQueues.isEmpty())
            assertExcludedSentinel(track.queuedPcm())
            RangeTransportTrackShadow.holdNextFlush = true
            owner.updateShuttle(.4, 2f, .4, .9)
            reached(RangeTransportTrackShadow.flushEntered)
            now.set(100_000_000L)
            RangeTransportTrackShadow.allowFlush.countDown()
            // FIFO main delivery: the first task is still the initial handoff. It
            // must reject its old epoch even if a replacement callback is now queued.
            main.runOneTask()
            assertEquals("Old queued handoff must not act", 0, started)
            assertTrue("Old primed PCM must never play", track.playedQueues.isEmpty())
            awaitMainCondition { RangeTransportTrackShadow.played.availablePermits() == 1 }
            assertSame(track, RangeTransportTrackShadow.tracks.single())
            assertEquals(1, track.flushes)
            assertEquals(1, started)
            assertBoundedPcm(track.playedQueues.single())
            main.idle()
            assertEquals("Only the replacement may hand off", 1, started)
        }

    private fun assertExcludedSentinel(bytes: ByteArray) {
        val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var loud = false
        while (pcm.remaining() >= 2) {
            val sample = pcm.short.toInt()
            loud = loud || kotlin.math.abs(sample) > 1_234
        }
        assertTrue("Initial PCM must contain the distinguishable excluded prefix", loud)
    }

    private fun awaitMainCondition(reached: () -> Boolean) {
        val deadline = HostTestDeadline(5_000)
        while (!reached() && deadline.hasTimeLeft()) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(1L)
        }
        assertTrue("Main/worker handoff did not complete", reached())
    }

    private fun trimRecording(sentinelPrefix: Boolean = false): RecordingEntity {
        val root = checkNotNull(ServiceStateOsShadow.fixtureRoot)
        val file = root.resolve("trim.wav").toFile()
        val frames = 96_000
        val wav = ByteBuffer.allocate(44 + frames * 2).order(ByteOrder.LITTLE_ENDIAN)
        fun tag(value: String) { value.forEach { wav.put(it.code.toByte()) } }
        tag("RIFF"); wav.putInt(36 + frames * 2); tag("WAVE"); tag("fmt "); wav.putInt(16)
        wav.putShort(1); wav.putShort(1); wav.putInt(96_000); wav.putInt(192_000)
        wav.putShort(2); wav.putShort(16); tag("data"); wav.putInt(frames * 2)
        repeat(frames) { frame ->
            wav.putShort((if (sentinelPrefix && frame < 33_600) 30_000 else 1_234).toShort())
        }
        file.writeBytes(wav.array())
        return RecordingEntity(id = file.absolutePath, displayName = file.name, mimeType = "audio/wav",
            startedAtMillis = 1L, durationMillis = 1_000L, sizeBytes = file.length(), codecSummary = "PCM",
            storageType = RecordingStorageType.FILE, directoryId = root.toString(), fileIdentity = resolveFileIdentity(file),
            createdAtMillis = 1L, lastSeenAtMillis = 1L)
    }

    private fun assertBoundedPcm(bytes: ByteArray) {
        assertTrue("Re-prime must contain real PCM", bytes.isNotEmpty())
        val pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var nonzero = false
        while (pcm.remaining() >= 2) {
            val sample = pcm.short.toInt()
            // Excluded initial-source PCM is 30000. Current source PCM is 1234;
            // entrance taper may lower it, but no old queued PCM or tail may survive.
            assertTrue("Excluded source/tail survived reset: $sample", sample in -1234..1234)
            nonzero = nonzero || sample != 0
        }
        assertTrue(nonzero)
    }

    private fun reached(latch: CountDownLatch) = assertTrue(latch.await(5, TimeUnit.SECONDS))

    private fun withClockedLibrary(test: (NativeLibraryRange, TimelineAudioPreviewController, AtomicLong) -> Unit) {
        val now = AtomicLong()
        libraryFixture(sentinelPrefix = true) { range, owner ->
            // Control only elapsed transport time. The range keeps its own prepared reader and controller.
            ReflectionHelpers.setField(owner, "shuttleNowNanos", now::get)
            test(range, owner, now)
        }
    }

    private fun libraryFixture(expectedResetFailure: Throwable? = null, sentinelPrefix: Boolean = false,
                               test: (NativeLibraryRange, TimelineAudioPreviewController) -> Unit) =
        tracksFixture(expectedResetFailure) {
            val row = trimRecording(sentinelPrefix)
            val range = NativeLibraryRange(activity, row, row.id, activity.lifecycleScope, {}, { failures += it })
            closeOwner = range::close
            val player = ReflectionHelpers.getField<TimelineAudioPreviewController>(range, "preview")
            owner = player
            val host = FrameLayout(activity)
            activity.setContentView(host)
            RangeViewSlots.mount(host, range.id, 0, 0, 240, 96)
            range.restoreTrim(100, 900)
            awaitMainCondition { range.prepared }
            assertEquals(100, range.start)
            assertEquals(900, range.end)
            test(range, player)
        }

    private fun homeFixture(editEnd: Boolean, test: (NativeHomeRangePreview) -> Unit) = tracksFixture {
        val root = checkNotNull(ServiceStateOsShadow.fixtureRoot)
        val store = PersistentAudioChunkStore(File(root.toFile(), "chunks"), overwriteOldest = false, directorySync = {})
        closeStore = store::close
        val pcm = ByteBuffer.allocate(96_000 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(96_000) { frame ->
            val excluded = if (editEnd) frame >= 58_560 else frame < 37_440
            pcm.putShort((if (excluded) 30_000 else 1_234).toShort())
        }
        store.configure(RetentionMode.SIZE, 2_000_000L, 96_000, 1, PcmSampleFormat.PCM_16)
        assertEquals(pcm.capacity(), store.append(pcm.array(), 0, pcm.capacity()))
        store.sealActiveChunk()
        val pin = ReverbService.TimelineSnapshot(checkNotNull(store.acquireRange(0.0, 1.0)))
        closePin = pin::close
        closeOwner = screen::stop
        val preview = mountHome(pin, failures, failures)
        closePin = { assertPinReleased(pin) }
        owner = audio(preview)
        test(preview)
    }

    private class TrackRun {
        val failures = CopyOnWriteArrayList<Throwable>()
        var owner: TimelineAudioPreviewController? = null
        var closeOwner: () -> Unit = {}
        var closePin: () -> Unit = {}
        var closeStore: () -> Unit = {}
    }

    private fun unblockTracks() {
        RangeTransportTrackShadow.allowOldWrite.countDown()
        RangeTransportTrackShadow.allowFailure.countDown()
        RangeTransportTrackShadow.allowFlush.countDown()
    }

    private fun tracksFixture(expectedResetFailure: Throwable? = null,
                              test: TrackRun.() -> Unit) {
        check(ServiceStateOsShadow.fixtureRoot == null)
        val root = Files.createTempDirectory("range-transport-")
        val cleanup = PreviewFixtureCleanup()
        val run = TrackRun()
        RangeTransportTrackShadow.reset()
        try {
            JournalHostIoShadow.reset()
            ServiceStateOsShadow.fixtureRoot = root
            ShadowAudioTrack.setMinBufferSize(256)
            run.test()
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            unblockTracks()
            val closed = cleanup.attempt(run.closeOwner)
            val drained = run.owner?.let(cleanup::stopWorkers) ?: true
            cleanup.attempt { main.idle() }
            if (expectedResetFailure != null) cleanup.attempt {
                assertEquals("Report the original reset failure once", 1, run.failures.count { it === expectedResetFailure })
            }
            run.failures.filterNot { it === expectedResetFailure }.forEach(cleanup::record)
            if (closed && drained) {
                for (track in RangeTransportTrackShadow.tracks) cleanup.attempt {
                    assertEquals("One terminal release per physical track", 1, track.events.count { it == "release" })
                }
                cleanup.attempt(run.closePin)
                cleanup.attempt(run.closeStore)
                cleanup.attempt { JournalHostIoShadow.finishFixture()?.let { throw it } }
                ServiceStateOsShadow.fixtureRoot = null
                if (cleanup.failure == null) cleanup.attempt { check(root.toFile().deleteRecursively()) }
            } else cleanup.record(AssertionError("Retained live-owner fixture at $root"))
        }
        cleanup.throwIfFailed()
    }
}

@Implements(AudioTrack::class)
class RangeTransportTrackShadow : ShadowAudioTrack() {
    @RealObject lateinit var platformTrack: AudioTrack
    val events = CopyOnWriteArrayList<String>()
    val playedQueues = CopyOnWriteArrayList<ByteArray>()
    private val queue = ByteArrayOutputStream()
    @Volatile var flushes = 0
    private var consumedFrames = 0
    fun queuedPcm(): ByteArray = synchronized(queue) { queue.toByteArray() }

    @Implementation fun setStartThresholdInFrames(value: Int): Int = value
    @Implementation fun setVolume(value: Float): Int {
        if (!tracks.contains(this)) tracks += this
        return AudioTrack.SUCCESS
    }
    @Implementation fun write(bytes: ByteArray, offset: Int, size: Int, mode: Int): Int {
        val old = firstWrite.tryAcquire()
        if (old) {
            oldWriteEntered.countDown()
            check(allowOldWrite.await(10, TimeUnit.SECONDS))
        }
        synchronized(queue) { queue.write(bytes, offset, size); consumedFrames += size / 2 }
        events += if (old) "old-write-return" else "write-return"
        return size
    }
    @Implementation override fun play() {
        playedQueues += synchronized(queue) { queue.toByteArray() }
        events += "play"
        played.release()
    }
    private fun failResetAt(stage: String) {
        if (failureAt != stage) return
        val failure = checkNotNull(resetFailure)
        failureAt = null // Terminal cleanup's retry can succeed.
        failureEntered.countDown()
        check(allowFailure.await(10, TimeUnit.SECONDS))
        throw failure
    }
    @Implementation fun pause() { events += "pause"; paused.countDown(); failResetAt("pause") }
    @Implementation override fun flush() {
        failResetAt("flush")
        if (holdNextFlush) {
            holdNextFlush = false
            flushEntered.countDown()
            check(allowFlush.await(10, TimeUnit.SECONDS))
        }
        synchronized(queue) { queue.reset(); consumedFrames = 0 }
        flushes++
        events += "flush"
    }
    @Implementation fun release() { events += "release" }
    @Implementation override fun getPlaybackHeadPosition(): Int = synchronized(queue) { consumedFrames }

    companion object {
        val tracks = CopyOnWriteArrayList<RangeTransportTrackShadow>()
        lateinit var oldWriteEntered: CountDownLatch
        lateinit var allowOldWrite: CountDownLatch
        lateinit var paused: CountDownLatch
        lateinit var played: Semaphore
        @Volatile var failureAt: String? = null
        @Volatile var resetFailure: Throwable? = null
        lateinit var failureEntered: CountDownLatch
        lateinit var allowFailure: CountDownLatch
        @Volatile var holdNextFlush = false
        lateinit var flushEntered: CountDownLatch
        lateinit var allowFlush: CountDownLatch
        private lateinit var firstWrite: Semaphore
        fun reset() {
            tracks.clear()
            oldWriteEntered = CountDownLatch(1)
            allowOldWrite = CountDownLatch(1)
            paused = CountDownLatch(1)
            played = Semaphore(0)
            firstWrite = Semaphore(1)
            failureAt = null
            resetFailure = null
            failureEntered = CountDownLatch(1)
            allowFailure = CountDownLatch(1)
            holdNextFlush = false
            flushEntered = CountDownLatch(1)
            allowFlush = CountDownLatch(1)
        }
    }
}
