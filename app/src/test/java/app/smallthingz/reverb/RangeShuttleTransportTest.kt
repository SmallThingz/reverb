package app.smallthingz.reverb

import android.app.Application
import android.media.AudioTrack
import android.os.Looper
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Semaphore
import java.util.concurrent.ExecutorService
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowAudioTrack

/** Real editor -> controller -> AudioTrack API; only the platform sink is simulated. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, RangeTransportTrackShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class RangeShuttleTransportTest {
    private val additionalControllers = mutableListOf<Pair<TimelineAudioPreviewController, CopyOnWriteArrayList<Throwable>>>()

    @Test fun observationsTagPositiveThenZeroCountersWithNewTransportEpoch() =
        fixture(RangeEditTarget.START) { state ->
            state.beginFineAdjust(1f)
            reached(RangeTransportTrackShadow.oldWriteEntered)
            RangeTransportTrackShadow.allowOldWrite.countDown()
            assertTrue(RangeTransportTrackShadow.played.tryAcquire(5, TimeUnit.SECONDS))
            val preview = controller(state)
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
            // A reversal, unlike the reset above, must publish a distinct quiet owner
            // and generation. Retiring the old worker must not clear the replacement.
            preview.updateShuttle(.75, -1f, .5, 1.0)
            assertTrue(RangeTransportTrackShadow.played.tryAcquire(5, TimeUnit.SECONDS))
            val reversed = observeWhen { it.playbackHeadFrames > 0L }
            assertNotSame(before.identity, reversed.identity)
            assertTrue(reversed.epoch > resumed.epoch)
            assertEquals(0L, reversed.transportEpoch)
            assertEquals(2, RangeTransportTrackShadow.tracks.size)
            preview.stopShuttle()
            assertNull(preview.observeTrack())
            state.endFineAdjust()
        }

    @Test fun movingStartForwardReusesTrackAndFlushesLateOldWriteBeforeNewSelectionPlays() =
        contractingGesture(RangeEditTarget.START, 1f)

    @Test fun movingEndBackwardReusesTrackAndDiscardsOldReverseTailBeforeNewSelectionPlays() =
        contractingGesture(RangeEditTarget.END, -1f)

    private fun contractingGesture(target: RangeEditTarget, rate: Float) = fixture(target) { state ->
        state.selectTarget(target)
        state.beginFineAdjust(rate)
        reached(RangeTransportTrackShadow.oldWriteEntered)
        val track = RangeTransportTrackShadow.tracks.single()
        assertEquals(96_000, track.platformTrack.sampleRate)
        repeat(40) {
            state.fineAdjust(rate * .01f)
            state.updateFineAdjustShuttle(rate)
        }
        assertEquals(if (target == RangeEditTarget.START) .4f else .6f,
            state.targetSeconds(target), .00001f)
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
        state.fineAdjust(rate * .02f)
        state.updateFineAdjustShuttle(rate)
        assertTrue("A second reset must re-prime", RangeTransportTrackShadow.played.tryAcquire(5, TimeUnit.SECONDS))
        assertSame(track, RangeTransportTrackShadow.tracks.single())
        assertEquals(2, track.flushes)
        assertBoundedPcm(track.playedQueues.last())
        state.endFineAdjust()
    }

    @Test fun cancellationWhileResetWaitsForOldWriteNeverReprimesOrResumes() {
        for (cancel in listOf<(RangeExportEditorState) -> Unit>(
            { it.endFineAdjust() }, { it.pausePreview() }, { it.setPlaybackAllowed(false) }, { it.close() },
        )) fixture(RangeEditTarget.START) { state ->
            state.beginFineAdjust(1f)
            reached(RangeTransportTrackShadow.oldWriteEntered)
            state.fineAdjust(.4f)
            state.updateFineAdjustShuttle(1f)
            reached(RangeTransportTrackShadow.paused)
            cancel(state)
            RangeTransportTrackShadow.allowOldWrite.countDown()
            state.updateFineAdjustShuttle(1f)
            state.close()
            assertTrue(PreviewFixtureCleanup().stopWorkers(controller(state)))
            assertFalse(state.isPlaying)
            assertEquals(1, RangeTransportTrackShadow.tracks.size)
            assertTrue(RangeTransportTrackShadow.tracks.single().playedQueues.isEmpty())
        }
    }

    @Test fun directionReversalStillRetiresPhysicalOwnerAndNeverPlaysItsLateWrite() =
        fixture(RangeEditTarget.START) { state ->
            state.beginFineAdjust(1f)
            reached(RangeTransportTrackShadow.oldWriteEntered)
            controller(state).updateShuttle(.5, -1f, 0.0, 1.0)
            reached(RangeTransportTrackShadow.paused)
            RangeTransportTrackShadow.allowOldWrite.countDown()
            assertTrue(RangeTransportTrackShadow.played.tryAcquire(5, TimeUnit.SECONDS))
            assertEquals(2, RangeTransportTrackShadow.tracks.size)
            assertTrue(RangeTransportTrackShadow.tracks.first().playedQueues.isEmpty())
            state.endFineAdjust()
        }

    @Test fun trimContractionResetFailureRecoversSameGestureExactlyOnce() =
        resetFailureRecovery("current")

    @Test fun cancellationAfterResetFailurePostsRecoverySuppressesItsDelivery() =
        resetFailureRecovery("cancel-after-post")

    @Test fun reversalDuringResetFailureCannotRecoverTheReplacedGesture() =
        resetFailureRecovery("reverse-before-failure")

    private fun resetFailureRecovery(interruption: String) {
        for (stage in listOf("pause", "flush")) {
            val failure = IllegalStateException("injected reset $stage failure")
            fixture(RangeEditTarget.START, expectedResetFailure = failure) { state ->
                val owner = controller(state)
                val recording = trimRecording()
                var started = 0
                var recovered = 0
                RangeTransportTrackShadow.allowOldWrite.countDown()
                // Null ordinaryAuthority is the real Library trim route. Its callback is
                // still required when an already-audible, resume-intending trim fails.
                owner.startRecordingShuttle(RuntimeEnvironment.getApplication(), recording,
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
                val worker = TimelineAudioPreviewController::class.java.getDeclaredField("executor")
                    .apply { isAccessible = true }.get(owner) as ExecutorService
                worker.submit {}.get(5, TimeUnit.SECONDS)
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
        fixture(RangeEditTarget.START) { _ ->
            val now = AtomicLong(0L)
            val cleanup = PreviewFixtureCleanup()
            val failures = CopyOnWriteArrayList<Throwable>()
            val owner = TimelineAudioPreviewController(
                onTrackReleaseFailure = { failures += it }, shuttleNowNanos = now::get)
                .also { additionalControllers += it to failures }
            var started = 0
            try {
                RangeTransportTrackShadow.allowOldWrite.countDown()
                owner.startRecordingShuttle(RuntimeEnvironment.getApplication(), trimRecording(sentinelPrefix = true),
                    atSeconds = .1, rate = 2f, fromSeconds = .1, untilSeconds = .9,
                    onStarted = { started++ }, onFailureAfterStart = { fail("Unexpected shuttle recovery") },
                    onSourceCloseFailure = { failures += it })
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
            } catch (error: Throwable) {
                cleanup.record(error)
            } finally {
                RangeTransportTrackShadow.allowFlush.countDown()
                // The outer fixture owns this controller through worker termination.
            }
            cleanup.throwIfFailed()
        }

    @Test fun staleNonunityReprimeRejectsPendingOldHandoffAndDeliversReplacementOnce() =
        fixture(RangeEditTarget.START) { _ ->
            val now = AtomicLong(0L)
            val cleanup = PreviewFixtureCleanup()
            val failures = CopyOnWriteArrayList<Throwable>()
            val owner = TimelineAudioPreviewController(
                onTrackReleaseFailure = { failures += it }, shuttleNowNanos = now::get)
                .also { additionalControllers += it to failures }
            var started = 0
            try {
                val main = shadowOf(Looper.getMainLooper())
                main.idle() // No unrelated due main work can stand in for the handoff below.
                RangeTransportTrackShadow.allowOldWrite.countDown()
                owner.startRecordingShuttle(RuntimeEnvironment.getApplication(), trimRecording(sentinelPrefix = true),
                    atSeconds = .1, rate = 2f, fromSeconds = .1, untilSeconds = .9,
                    onStarted = { started++ }, onFailureAfterStart = { fail("Unexpected shuttle recovery") },
                    onSourceCloseFailure = { failures += it })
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
            } catch (error: Throwable) {
                cleanup.record(error)
            } finally {
                RangeTransportTrackShadow.allowFlush.countDown()
                // The outer fixture owns this controller through worker termination.
            }
            cleanup.throwIfFailed()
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

    private fun controller(state: RangeExportEditorState) = RangeExportEditorState::class.java
        .getDeclaredField("previewController").apply { isAccessible = true }.get(state) as TimelineAudioPreviewController

    private fun fixture(target: RangeEditTarget, expectedResetFailure: Throwable? = null,
                        test: (RangeExportEditorState) -> Unit) {
        check(ServiceStateOsShadow.fixtureRoot == null)
        check(additionalControllers.isEmpty())
        val root = Files.createTempDirectory("range-transport-")
        val cleanup = PreviewFixtureCleanup()
        val failures = CopyOnWriteArrayList<Throwable>()
        var state: RangeExportEditorState? = null
        var snapshot: ReverbService.TimelineSnapshot? = null
        var store: PersistentAudioChunkStore? = null
        var drained = true
        try {
            JournalHostIoShadow.reset()
            ServiceStateOsShadow.fixtureRoot = root
            RangeTransportTrackShadow.reset()
            ShadowAudioTrack.setMinBufferSize(256)
            val pcm = ByteBuffer.allocate(96_000 * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(96_000) { frame ->
                val excluded = if (target == RangeEditTarget.START) frame < 37_440 else frame >= 58_560
                pcm.putShort((if (excluded) 30_000 else 1_234).toShort())
            }
            val ownedStore = PersistentAudioChunkStore(File(root.toFile(), "chunks"),
                overwriteOldest = false, directorySync = {}).also { store = it }
            ownedStore.configure(RetentionMode.SIZE, 2_000_000L, 96_000, 1, PcmSampleFormat.PCM_16)
            assertEquals(pcm.capacity(), ownedStore.append(pcm.array(), 0, pcm.capacity()))
            ownedStore.sealActiveChunk()
            val ownedSnapshot = ReverbService.TimelineSnapshot(checkNotNull(ownedStore.acquireRange(0.0, 1.0)))
                .also { snapshot = it }
            val editor = RangeExportEditorState(1f, onPreviewReleaseFailure = { failures += it },
                onPreviewFailure = { failures += it }).also { state = it }
            editor.attachSnapshot(ownedSnapshot)
            test(editor)
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            RangeTransportTrackShadow.allowOldWrite.countDown()
            RangeTransportTrackShadow.allowFailure.countDown()
            RangeTransportTrackShadow.allowFlush.countDown()
            state?.let { editor ->
                if (!cleanup.attempt { editor.close() }) drained = false
                if (!cleanup.stopWorkers(controller(editor))) drained = false
            }
            for ((owner, reportedFailures) in additionalControllers) {
                if (!cleanup.attempt { owner.close() }) drained = false
                if (!cleanup.stopWorkers(owner)) drained = false
                reportedFailures.forEach(cleanup::record)
            }
            cleanup.attempt { shadowOf(Looper.getMainLooper()).idle() }
            if (expectedResetFailure != null) cleanup.attempt {
                assertEquals("Report the original reset failure once", 1,
                    failures.count { it === expectedResetFailure })
            }
            failures.filterNot { it === expectedResetFailure }.forEach(cleanup::record)
            if (drained) {
                RangeTransportTrackShadow.tracks.forEach { track ->
                    cleanup.attempt {
                        assertEquals("One terminal release per physical track", 1, track.events.count { it == "release" })
                    }
                }
                cleanup.attempt { snapshot?.close() }
                cleanup.attempt { store?.close() }
                cleanup.attempt { JournalHostIoShadow.finishFixture()?.let { throw it } }
                ServiceStateOsShadow.fixtureRoot = null
                additionalControllers.clear()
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
