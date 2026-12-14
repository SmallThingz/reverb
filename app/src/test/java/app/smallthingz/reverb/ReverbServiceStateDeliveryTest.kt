package app.smallthingz.reverb

import android.app.Application
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowService
import org.robolectric.shadow.api.Shadow

/** Actual state delivery; initialization, Android teardown and microphone admission are outside scope. */
@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [ServiceStateOsShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ReverbServiceStateDeliveryTest {
    @Test
    fun commandCompletionRetainsLifetimeUntilQueuedStopTailFinishes() = withFixture { f ->
        f.withHeldCheckpointDispatch { io, drain ->
            val admission = CaptureCommandAdmission()
            val order = mutableListOf<String>()
            val completion = ReverbService::class.java.getDeclaredMethod(
                "postCaptureCommandCompletion", Runnable::class.java).apply { isAccessible = true }
            f.onAudio {
                assertTrue(admission.submit(
                    retainLifetime = { true },
                    enqueue = { completion.invoke(f.service, it) as Boolean },
                    // Execute the accepted command while coordinator dispatch remains held.
                    enqueueCommand = { it.run(); true },
                    onIdle = { order.add("idle"); Unit },
                ) {
                    order.add("command")
                    assertEquals(CaptureControlMailbox.Admission.ACCEPTED, io.post(
                        pauseInput = true, allowTerminal = true, stopDrainOwner = Any(),
                        onFinished = {
                            assertTrue("Stop retirement still owns the command", admission.isActive())
                            order.add("tail-finished")
                        },
                        rejected = { error("Stop tail rejected") },
                        work = {
                            assertTrue("Stop work lost its command lifetime", admission.isActive())
                            order.add("tail")
                        }))
                })
            }
            // A direct Handler completion would execute at this fence, overtaking the
            // coordinator's accepted Stop tail. Its FIFO ticket must remain held instead.
            f.onAudio { assertTrue(admission.isActive()); assertEquals(listOf("command"), order) }
            drain()
            f.onAudio {
                assertFalse(admission.isActive())
                assertEquals(listOf("command", "tail", "tail-finished", "idle"), order)
            }
        }
    }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun cancelledCalibrationCloseDoesNotInterruptCaptureWhenMailboxIsFull() =
        withFixture { it.exerciseFullOptionalMailbox(OptionalCaptureAdmissionEntry.CANCELLED_CLOSE) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun completedCalibrationCloseDoesNotInterruptCaptureWhenMailboxIsFull() =
        withFixture { it.exerciseFullOptionalMailbox(OptionalCaptureAdmissionEntry.COMPLETED_CLOSE) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun fullMailboxRefusesInitialHeldCalibrationWithoutInterruptingCapture() =
        withFixture { it.exerciseFullOptionalMailbox(OptionalCaptureAdmissionEntry.INITIAL_HELD) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun fullMailboxRefusesInitialTimedCalibrationWithoutInterruptingCapture() =
        withFixture { it.exerciseFullOptionalMailbox(OptionalCaptureAdmissionEntry.INITIAL_TIMED) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun fullMailboxRefusesLiveCalibrationControlWithoutInterruptingCapture() =
        withFixture { it.exerciseFullOptionalMailbox(OptionalCaptureAdmissionEntry.TIMED_CONVERSION) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun bindingHealthyCaptureDoesNotInterruptItWhenMailboxIsFull() =
        withFixture { it.exerciseFullOptionalMailbox(OptionalCaptureAdmissionEntry.UI_BIND) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun rebindingHealthyCaptureDoesNotInterruptItWhenMailboxIsFull() =
        withFixture { it.exerciseFullOptionalMailbox(OptionalCaptureAdmissionEntry.UI_REBIND) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun foregroundingHealthyCaptureDoesNotInterruptItWhenMailboxIsFull() =
        withFixture { it.exerciseFullOptionalMailbox(OptionalCaptureAdmissionEntry.UI_FOREGROUND) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun acceptedSamplingDispatchRejectionSettlesRequestBeforeTimeout() =
        withFixture { it.exerciseSamplingDispatchRejection(SamplingRejectionState.RUNNING) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun acceptedSamplingDispatchRejectionPreservesCompletedPcm() =
        withFixture { it.exerciseSamplingDispatchRejection(SamplingRejectionState.COMPLETE) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun acceptedSamplingDispatchRejectionPreservesPendingRecorderCleanup() =
        withFixture { it.exerciseSamplingDispatchRejection(SamplingRejectionState.CLEANUP_PENDING) }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun refusedForegroundRetryRetainsEligibilityUntilAWorkTicketExecutes() =
        withFixture { it.exerciseFullOptionalMailbox(OptionalCaptureAdmissionEntry.UI_RETRY_ELIGIBILITY) }

    private enum class SamplingRejectionState { RUNNING, COMPLETE, CLEANUP_PENDING }

    private enum class OptionalCaptureAdmissionEntry {
        CANCELLED_CLOSE, COMPLETED_CLOSE, INITIAL_HELD, INITIAL_TIMED, TIMED_CONVERSION,
        UI_BIND, UI_REBIND, UI_FOREGROUND, UI_RETRY_ELIGIBILITY,
    }

    @Test
    fun queuedMemoryPressureCoalescesCheckpointsAndRearmsAfterDrain() = withFixture { f ->
        f.proveHealthyThenReset()
        f.onAudio { f.one.sealActiveChunk(); f.loop.sealActiveChunk() }
        val sourceBefore = f.loopingSourceBytes()
        f.withHeldCheckpointDispatch { _, drain ->
            val before = f.persistedIndexGenerations()
            repeat(4) {
                f.service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                f.service.onLowMemory()
            }
            // No wall-clock timing: the coordinator's dispatch is held until the entire burst
            // is admitted. There are no PCM writes or other store mutations between requests.
            assertEquals(before, f.persistedIndexGenerations())
            drain()
            assertEquals("One two-store checkpoint must cover the queued pressure burst",
                before.map { it + 1L }, f.persistedIndexGenerations())

            f.service.onLowMemory()
            drain()
            assertEquals("A later pressure callback must acquire a fresh checkpoint",
                before.map { it + 2L }, f.persistedIndexGenerations())
            assertEquals(sourceBefore, f.loopingSourceBytes())
            f.proveHealthyThenReset()
        }
    }

    @Test
    fun refusedMemoryPressureCheckpointCanBeRequestedAfterMailboxDrains() = withFixture { f ->
        f.proveHealthyThenReset()
        f.onAudio { f.one.sealActiveChunk(); f.loop.sealActiveChunk() }
        f.withHeldCheckpointDispatch { io, drain ->
            val before = f.persistedIndexGenerations()
            val completed = AtomicInteger()
            repeat(64) {
                assertEquals(CaptureControlMailbox.Admission.ACCEPTED,
                    io.post(pauseInput = false, rejected = { error("Lost admitted control") },
                        work = { completed.incrementAndGet() }))
            }
            f.service.onLowMemory()
            drain()
            assertEquals(64, completed.get())
            assertEquals(before, f.persistedIndexGenerations())

            f.service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            drain()
            assertEquals("Refusal must not strand the pending checkpoint flag",
                before.map { it + 1L }, f.persistedIndexGenerations())
            f.proveHealthyThenReset()
        }
    }

    @Test
    fun memoryPressureDuringCheckpointQueuesExactlyOneFollowupAndRearms() {
        val gate = CheckpointSyncGate()
        withFixture(loopMutableSlotSync = gate::sync) { f ->
            f.proveHealthyThenReset()
            // The ordinary fixture range reads finalize their source. Open a new active chunk
            // so the checkpoint must cross the real mutable-header durability seam.
            f.onAudio { assertEquals(2, f.loop.append(byteArrayOf(31, 32), 0, 2)) }
            val before = f.persistedIndexGenerations()
            val io = f.installLiveCheckpointCoordinator()
            gate.arm()
            var failure: Throwable? = null
            try {
                f.service.onLowMemory()
                gate.awaitEntered()
                repeat(4) {
                    f.service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
                    f.service.onLowMemory()
                }
            } catch (error: Throwable) {
                failure = error
            } finally {
                gate.release()
                try { f.awaitCheckpointControls(io) } catch (cleanup: Throwable) {
                    val first = failure
                    if (first == null) failure = cleanup else if (first !== cleanup) first.addSuppressed(cleanup)
                }
            }
            failure?.let { throw it }
            assertEquals("The running checkpoint must admit exactly one pressure followup",
                before.map { it + 2L }, f.persistedIndexGenerations())
            assertEquals("Both checkpoints must reach real header synchronization", 2, gate.armedSyncs.get())

            f.service.onLowMemory()
            f.awaitCheckpointControls(io)
            assertEquals(before.map { it + 3L }, f.persistedIndexGenerations())
            assertEquals(3, gate.armedSyncs.get())
            f.onAudio {
                requireNotNull(f.loop.acquireRange(0.0, f.loop.durationSeconds())).use { lease ->
                    assertArrayEquals(ByteArray(512) { (it * 13 + 1).toByte() } + byteArrayOf(31, 32),
                        readStoreTestPcm16Mono8Khz(lease))
                }
            }
        }
    }

    @Test
    fun acceptedCheckpointDispatchRejectionReleasesPendingRequest() = withFixture { f ->
        f.proveHealthyThenReset()
        f.onAudio { f.one.sealActiveChunk(); f.loop.sealActiveChunk() }
        val before = f.persistedIndexGenerations()
        f.rejectAcceptedCheckpointDispatch()
        assertEquals("Rejected accepted work must not checkpoint storage", before, f.persistedIndexGenerations())
        f.withHeldCheckpointDispatch { _, drain ->
            f.service.onLowMemory()
            drain()
            assertEquals("Accepted dispatch rejection must release pending ownership",
                before.map { it + 1L }, f.persistedIndexGenerations())
            f.proveHealthyThenReset()
        }
    }

    @Test
    fun cleanDurabilitySyncLeavesFullCaptureMailboxListening() = withFixture { f ->
        f.withFullCaptureMailbox { sync, _ ->
            f.onAudio {
                // The fixture starts at a chunk boundary. Dirty both stores without crossing retention.
                for (store in listOf(f.loop, f.one)) {
                    assertEquals(2, store.append(byteArrayOf(31, 32), 0, 2))
                    assertFalse(store.retentionMaintenanceNeeded())
                }
            }
            sync()
            for (store in listOf(f.loop, f.one)) assertEquals(0L, store.syncActivePayloadToDisk())
        }
    }

    @Test
    @Config(shadows = [JournalHostIoShadow::class])
    fun retentionCrossingSurvivesFullCaptureMailbox() = withRetentionHeaderIo { f ->
        f.withFullCaptureMailbox { sync, drainRetention ->
            // Exactly fill the looping store and complete a genuinely negative observation.
            val fill = ByteArray(4096 - 512) { (it * 17).toByte() }
            f.onAudio { assertEquals(fill.size, f.loop.append(fill, 0, fill.size)) }
            sync()
            assertFalse(f.loop.retentionMaintenanceNeeded())

            val tail = ByteArray(256) { (it + 9).toByte() }
            f.onAudio { assertEquals(tail.size, f.loop.append(tail, 0, tail.size)) }
            assertTrue(f.loop.retentionMaintenanceNeeded())
            val paused = f.pauseAudio()
            try {
                paused.awaitEntered()
                sync()
                sync() // Two successful ticks while the owner cannot deliver the first wake.
            } finally {
                paused.release()
                paused.awaitFinished()
            }
            drainRetention()

            assertFalse(f.loop.retentionMaintenanceNeeded())
            val expected = ByteArray(256) { (it * 13 + 1).toByte() } + fill + tail
            requireNotNull(f.loop.acquireRange(0.0, f.loop.durationSeconds())).use { lease ->
                assertArrayEquals(expected, readStoreTestPcm16Mono8Khz(lease))
            }
        }
    }

    @Test
    fun rejectedAudioQueueTerminatesEachPublicStateReadAndPreservesHealthyStorage() = withFixture { fixture ->
        fixture.proveHealthyThenReset()
        val originalPcm = fixture.loopingSourceBytes()
        val handlerField = ReverbService::class.java.getDeclaredField("audioHandler").apply { isAccessible = true }
        val originalHandler = handlerField.get(fixture.service) as Handler
        val stoppedThread = HandlerThread("service-rejected-state-queue")
        var stoppedHandler: Handler? = null
        var failure: Throwable? = null
        fun record(error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        }
        try {
            stoppedThread.start()
            stoppedHandler = Handler(stoppedThread.looper)
        } catch (error: Throwable) {
            record(error)
        } finally {
            try { check(stoppedThread.quitSafely()) { "Rejected queue fixture refused quit" } }
            catch (error: Throwable) { record(error) }
            try {
                stoppedThread.join(8_000L)
                check(!stoppedThread.isAlive) { "Rejected queue fixture did not stop" }
            } catch (error: Throwable) { record(error) }
        }
        failure?.let { throw it }
        val first = States()
        val second = States()
        try {
            fixture.setField("audioHandler", checkNotNull(stoppedHandler))
            fixture.service.getState(first)
            fixture.service.getState(second)
            assertTrue(first.values.isEmpty())
            assertTrue(second.values.isEmpty())
            ShadowLooper.idleMainLooper()
            ShadowLooper.idleMainLooper()
            assertEquals(0, first.awaiting)
            assertEquals(0, second.awaiting)
            assertEquals(listOf(unavailableState()), first.values)
            assertEquals(listOf(unavailableState()), second.values)
        } catch (error: Throwable) {
            failure = error
            throw error
        } finally {
            try { handlerField.set(fixture.service, originalHandler) }
            catch (error: Throwable) {
                val firstFailure = failure
                if (firstFailure == null) throw error
                if (firstFailure !== error) firstFailure.addSuppressed(error)
            }
        }
        fixture.proveHealthyThenReset()
        assertEquals(originalPcm, fixture.loopingSourceBytes())
        // A restored queue must not generate delayed duplicates for earlier read owners.
        assertEquals(1, first.values.size)
        assertEquals(1, second.values.size)
    }

    @Test
    fun sampledStateAfterTerminalBoundaryDeliversExactlyOneUnavailable() = withFixture { fixture ->
        val callback = fixture.proveHealthyThenReset()
        fixture.service.getState(callback)
        fixture.onAudio { }
        assertTrue(callback.values.isEmpty())

        fixture.setField("serviceDestroying", true)
        fixture.onAudio { fixture.closeStores() }
        fixture.pumpDelivery()

        assertEquals(0, callback.awaiting)
        assertEquals(listOf(unavailableState()), callback.values)
    }

    @Test
    fun sampledStateBeforeWinningSelectionResamplesBeforeSingleDelivery() = withFixture { fixture ->
        val callback = fixture.proveHealthyThenReset()
        fixture.service.getState(callback)
        fixture.onAudio { }
        assertTrue(callback.values.isEmpty())

        val selected = fixture.service.selectCaptureBuffer(ReverbService.BufferSlot.LOOPING)
        assertTrue(selected.accepted)
        assertEquals(ReverbService.BufferSlot.LOOPING.storageCode.toInt(),
            getRecorderPreferences(fixture.service).getInt(PrefKey.CAPTURE_BUFFER_SLOT, -1))
        fixture.pumpDelivery()

        assertEquals(0, callback.awaiting)
        assertEquals(listOf(healthyState(selected.generation, ReverbService.BufferSlot.LOOPING)), callback.values)
    }

    @Test
    fun sampledSnapshotAfterTerminalBoundaryRetiresOffMainAndDeliversOnlyNull() {
        val release = SnapshotReleaseProbe()
        withFixture(onLoopMaintenanceNeeded = release::maintenance) { fixture ->
            val expected = ByteArray(512) { (it * 13 + 1).toByte() }
            val healthy = mutableListOf<ReverbService.TimelineSnapshot?>()
            val healthyOwners = SnapshotOwners()
            // Own delivered parents before any healthy-control assertion can fail.
            fixture.beforeStoreClose = {
                release.releaseGate()
                var failure: Throwable? = null
                try { fixture.onAudio { healthyOwners.closeAll() } } catch (error: Throwable) { failure = error }
                try { release.finish() } catch (error: Throwable) {
                    val first = failure
                    if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
                }
                failure?.let { throw it }
            }
            fixture.service.acquireTimelineSnapshot(ReverbService.BufferSlot.LOOPING) {
                healthyOwners.accept(it)
                healthy.add(it)
            }
            fixture.pumpDelivery()
            assertEquals(1, healthy.size)
            val live = requireNotNull(healthy.single())
            fixture.onAudio {
                assertEquals(0.032, live.durationSeconds, 0.0)
                requireNotNull(live.acquireRange(0.0, live.durationSeconds)).use { child ->
                    assertArrayEquals(expected, readStoreTestPcm16Mono8Khz(child))
                }
                healthyOwners.closeAll()
            }
            assertEquals(0, fixture.loopingLeaseCount())
            assertEquals(0, release.wakes.get())

            val delivered = mutableListOf<ReverbService.TimelineSnapshot?>()
            fixture.service.acquireTimelineSnapshot(ReverbService.BufferSlot.LOOPING) {
                healthyOwners.accept(it)
                delivered.add(it)
            }
            fixture.onAudio { }
            assertTrue(delivered.isEmpty())
            assertEquals(1, fixture.loopingLeaseCount())
            fixture.onAudio {
                requireNotNull(fixture.loop.acquireRange(0.0, fixture.loop.durationSeconds())).use { lease ->
                    assertArrayEquals(expected, readStoreTestPcm16Mono8Khz(lease))
                }
                fixture.loop.configure(RetentionMode.SIZE, 128L, 8_000, 1, PcmSampleFormat.PCM_16,
                    deferRetentionCleanup = true)
                assertTrue(fixture.loop.retentionMaintenanceNeeded())
            }
            assertEquals(1, fixture.loopingLeaseCount())
            assertEquals(0, release.wakes.get())
            val sourceBefore = fixture.loopingSourceBytes()
            fixture.setField("serviceDestroying", true)
            fixture.pumpDelivery()

            // The real IO close is held after ref retirement while Main has already delivered null.
            release.awaitHeld()
            assertEquals(listOf(null), delivered)
            assertEquals(1, release.wakes.get())
            assertEquals(0, fixture.loopingLeaseCount())
            assertEquals(sourceBefore, fixture.loopingSourceBytes())
            release.finish()
            fixture.onAudio {
                fixture.loop.configure(RetentionMode.SIZE, 4096L, 8_000, 1, PcmSampleFormat.PCM_16)
                requireNotNull(fixture.loop.acquireRange(0.0, fixture.loop.durationSeconds())).use { lease ->
                    assertArrayEquals(expected, readStoreTestPcm16Mono8Khz(lease))
                }
                assertFalse(fixture.loop.hasRangeLeaseCloseFailure())
            }
            fixture.pumpDelivery()
            assertEquals(listOf(null), delivered)
            assertEquals(1, release.wakes.get())
            assertEquals(0, fixture.loopingLeaseCount())
        }
    }

    @Test
    fun settingsTerminalCanFinishOnWriterBeforeBinderReturns() = withFixture { f ->
        val lifetime = f.settingsLifetime()
        var dispatches = 0
        val starts = f.installSettingsLifetime(dispatch = { drain ->
            dispatches++
            // Hold admission until the real writer runs. The terminal must never
            // try to acquire the admission monitor or need a second FIFO hop.
            if (dispatches == 1) {
                f.onAudio {
                    assertTrue(lifetime.isActive())
                    drain.run()
                    assertFalse(lifetime.isActive())
                }
            } else {
                // The coordinator probes once more after each control. At
                // that point this writer must already have settled Settings.
                assertEquals(2, dispatches)
                assertFalse(lifetime.isActive())
                drain.run()
            }
            true
        }) {
            assertTrue(lifetime.isActive())
            ComponentName(f.service, ReverbService::class.java)
        }
        assertTrue(f.service.applyUpdatedPreferences())
        f.assertSettingsStarts(starts, 1)
        assertEquals(2, dispatches)
        assertFalse(lifetime.isActive())
        f.pumpDelivery()
        assertTrue(Shadow.extract<ShadowService>(f.service).isStoppedBySelf)
    }

    @Test
    fun committedActionAlreadyHasAServiceOwnerAndDoesNotStartAgain() = withFixture { f ->
        val starts = f.installSettingsLifetime { error("Unexpected second Settings start") }
        val writer = f.pauseAudio()
        writer.awaitEntered()
        val intent = Intent(f.service, ReverbService::class.java).setAction(ReverbService.ACTION_APPLY_SETTINGS)
        assertEquals(Service.START_NOT_STICKY, f.service.onStartCommand(intent, 0, 73))
        assertTrue(f.settingsLifetime().isActive())
        f.assertSettingsStarts(starts, 0)
        writer.release()
        writer.awaitFinished()
        f.pumpDelivery()
        assertFalse(f.settingsLifetime().isActive())
        assertTrue(Shadow.extract<ShadowService>(f.service).isStoppedBySelf)
    }

    @Test
    fun refusedSettingsPostSettlesInlineButDoesNotReleaseAnOlderOwner() = withFixture { f ->
        val starts = f.installSettingsLifetime { ComponentName(f.service, ReverbService::class.java) }
        f.withHeldCheckpointDispatch { io, drain ->
            f.setField("captureStoresAdmitted", false)
            assertTrue(f.service.applyUpdatedPreferences())
            io.closeAdmission()
            assertFalse(f.service.applyUpdatedPreferences())
            f.assertSettingsStarts(starts, 2)
            assertTrue(f.settingsLifetime().isActive())
            ShadowLooper.idleMainLooper()
            assertFalse(Shadow.extract<ShadowService>(f.service).isStoppedBySelf)
            drain()
            assertFalse(f.settingsLifetime().isActive())
        }
        f.pumpDelivery()
        assertTrue(Shadow.extract<ShadowService>(f.service).isStoppedBySelf)
    }

    @Test
    fun acceptedSettingsDispatchFailureTransfersItsTerminalToRejection() = withFixture { f ->
        val starts = f.installSettingsLifetime { ComponentName(f.service, ReverbService::class.java) }
        f.rejectAcceptedCheckpointDispatch { assertTrue(f.service.applyUpdatedPreferences()) }
        f.assertSettingsStarts(starts, 1)
        assertFalse(f.settingsLifetime().isActive())
        f.pumpDelivery()
        assertTrue(Shadow.extract<ShadowService>(f.service).isStoppedBySelf)
    }

    @Test
    fun nullSettingsStartRollsBackActualOwnerBeforeNewerKeepalive() = rejectedSettingsStart { null }

    @Test
    fun thrownSettingsStartRollsBackActualOwnerBeforeNewerKeepalive() = rejectedSettingsStart {
        throw IllegalStateException("Injected platform start failure")
    }

    private fun rejectedSettingsStart(response: () -> ComponentName?) = withFixture { fixture ->
        fixture.proveHealthyThenReset()
        val stopped = Shadow.extract<ShadowService>(fixture.service)
        assertFalse(stopped.isStoppedBySelf)
        assertEquals(0, stopped.stopSelfResultId)
        val starts = fixture.installSettingsLifetime(response = response)
        val writer = fixture.pauseAudio()
        writer.awaitEntered()

        assertFalse(fixture.service.applyUpdatedPreferences())
        fixture.assertSettingsStarts(starts, 1)
        assertFalse(stopped.isStoppedBySelf)
        assertEquals(Service.START_NOT_STICKY, fixture.deliverUiKeepalive(71))
        assertTrue(stopped.isStoppedBySelf)
        assertEquals(71, stopped.stopSelfResultId)
        assertEquals(0, stopped.stopSelfId)

        writer.release()
        writer.awaitFinished()
        fixture.pumpDelivery()
        assertEquals(71, stopped.stopSelfResultId)
    }

    @Test
    fun newerKeepaliveRetainsActualSettingsOwnerUntilSecondCoordinatorTerminal() = withFixture { fixture ->
        fixture.proveHealthyThenReset()
        val stopped = Shadow.extract<ShadowService>(fixture.service)
        assertFalse(stopped.isStoppedBySelf)
        assertEquals(0, stopped.stopSelfResultId)
        val starts = fixture.installSettingsLifetime { ComponentName(fixture.service, ReverbService::class.java) }
        val beforeBoth = fixture.pauseAudio()
        beforeBoth.awaitEntered()
        assertTrue(fixture.service.applyUpdatedPreferences())
        assertTrue(fixture.service.applyUpdatedPreferences())
        fixture.assertSettingsStarts(starts, 2)
        assertEquals(Service.START_NOT_STICKY, fixture.deliverUiKeepalive(71))
        assertFalse(stopped.isStoppedBySelf)
        assertEquals(0, stopped.stopSelfResultId)

        // One coordinator drain precedes this sentinel; its repost for apply #2 follows it.
        val afterFirst = fixture.pauseAudio()
        beforeBoth.release()
        beforeBoth.awaitFinished()
        afterFirst.awaitEntered()
        ShadowLooper.idleMainLooper()
        assertEquals(Service.START_NOT_STICKY, fixture.deliverUiKeepalive(72))
        assertFalse(stopped.isStoppedBySelf)
        assertEquals(0, stopped.stopSelfResultId)

        afterFirst.release()
        afterFirst.awaitFinished()
        fixture.pumpDelivery()
        assertTrue(stopped.isStoppedBySelf)
        assertEquals(0, stopped.stopSelfId)
        assertEquals(0, stopped.stopSelfResultId) // Last Settings terminal uses ordinary stopSelf().
    }

    private class States : ReverbService.StateCallback {
        val values = mutableListOf<State>()
        var awaiting = 0
        override fun awaitingStorage() { awaiting++ }
        override fun state(
            commandGeneration: Long,
            listeningEnabled: Boolean,
            activeBufferSlot: ReverbService.BufferSlot?,
            oneShotSeconds: Float,
            oneShotBytes: Long,
            loopingSeconds: Float,
            loopingBytes: Long,
            oneShotIsEnabled: Boolean,
            oneShotIsFull: Boolean,
            loopingIsEnabled: Boolean,
            retentionMode: RetentionMode?,
            exporting: Boolean,
        ) {
            values += State(commandGeneration, listeningEnabled, activeBufferSlot,
                oneShotSeconds, oneShotBytes, loopingSeconds, loopingBytes,
                oneShotIsEnabled, oneShotIsFull, loopingIsEnabled, retentionMode, exporting)
        }
    }

    private data class State(
        val commandGeneration: Long,
        val listeningEnabled: Boolean,
        val activeBufferSlot: ReverbService.BufferSlot?,
        val oneShotSeconds: Float,
        val oneShotBytes: Long,
        val loopingSeconds: Float,
        val loopingBytes: Long,
        val oneShotIsEnabled: Boolean,
        val oneShotIsFull: Boolean,
        val loopingIsEnabled: Boolean,
        val retentionMode: RetentionMode?,
        val exporting: Boolean,
    )

    private class SnapshotOwners {
        private val parents = mutableListOf<ReverbService.TimelineSnapshot>()
        fun accept(snapshot: ReverbService.TimelineSnapshot?) {
            if (snapshot != null && parents.none { it === snapshot }) parents += snapshot
        }
        fun closeAll() {
            val owned = parents.toList()
            parents.clear() // Every uncertain terminal owner gets one attempt, never a retry.
            var failure: Throwable? = null
            for (parent in owned) try { parent.close() } catch (error: Throwable) {
                val first = failure
                if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
            }
            failure?.let { throw it }
        }
    }

    private class SnapshotReleaseProbe {
        val wakes = AtomicInteger()
        private val thread = AtomicReference<Thread>()
        private val entered = CountDownLatch(1)
        private val permit = CountDownLatch(1)
        private val returned = CountDownLatch(1)
        private val timedOut = AtomicBoolean()
        private var job: Job? = null
        private val preexistingJobs = cleanupJobs().toSet()
        fun maintenance() {
            wakes.incrementAndGet()
            thread.compareAndSet(null, Thread.currentThread())
            entered.countDown()
            try {
                if (Thread.currentThread() !== Looper.getMainLooper().thread &&
                    !permit.await(8, TimeUnit.SECONDS)) timedOut.set(true)
            } finally { returned.countDown() }
        }
        private fun cleanupJobs(): List<Job> {
            val scope = Class.forName("app.smallthingz.reverb.TimelineSnapshotWorkKt")
                .getDeclaredField("timelineSnapshotCleanupScope").apply { isAccessible = true }
                .get(null) as CoroutineScope
            return requireNotNull(scope.coroutineContext[Job]).children.toList()
        }
        fun awaitHeld() {
            check(entered.await(8, TimeUnit.SECONDS)) { "Actual snapshot release did not reach maintenance" }
            assertTrue(thread.get() !== Looper.getMainLooper().thread)
            assertEquals(1L, returned.count)
            job = cleanupJobs().filterNot { it in preexistingJobs }.single()
        }
        fun releaseGate() { permit.countDown() }
        fun finish() {
            releaseGate()
            // Main/audio are drained before this hook; every accepted release child is now registered.
            val owned = (listOfNotNull(job) + cleanupJobs().filterNot { it in preexistingJobs }).distinct()
            runBlocking { withTimeout(8_000L) { owned.forEach { it.join() } } }
            if (entered.count == 0L) {
                check(returned.await(8, TimeUnit.SECONDS)) { "Snapshot maintenance callback did not return" }
            }
            check(!timedOut.get()) { "Snapshot maintenance observation timed out" }
        }
    }

    private class AudioPause(audio: Handler) {
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)
        private val task = FutureTask(Callable {
            entered.countDown()
            check(released.await(8, TimeUnit.SECONDS)) { "Fixture audio pause timed out" }
        })
        init { check(audio.post(task)) { "Fixture audio Handler rejected pause" } }
        fun awaitEntered() { check(entered.await(8, TimeUnit.SECONDS)) { "Fixture audio pause never entered" } }
        fun release() { released.countDown() }
        fun awaitFinished() { task.get(8, TimeUnit.SECONDS) }
    }

    private class CheckpointSyncGate {
        private val armed = AtomicBoolean()
        private val entered = CountDownLatch(1)
        private val released = CountDownLatch(1)
        val armedSyncs = AtomicInteger()
        fun arm() { check(armed.compareAndSet(false, true)) }
        fun sync(fd: FileDescriptor) {
            if (armed.get() && armedSyncs.incrementAndGet() == 1) {
                entered.countDown()
                check(released.await(8, TimeUnit.SECONDS)) { "Checkpoint sync gate timed out" }
            }
            fd.sync()
        }
        fun awaitEntered() { check(entered.await(8, TimeUnit.SECONDS)) { "Checkpoint never reached storage sync" } }
        fun release() { released.countDown() }
    }

    private class Fixture(val service: ReverbService, private val audio: Handler,
        val one: PersistentAudioChunkStore, val loop: PersistentAudioChunkStore) {
        var beforeStoreClose: () -> Unit = {}

        private val audioPauses = mutableListOf<AudioPause>()
        private var originalContext: Context? = null
        fun pauseAudio() = AudioPause(audio).also { audioPauses += it }
        fun releaseAudioPauses() { audioPauses.forEach { it.release() } }
        fun restoreContext() {
            originalContext?.let { contextBase().set(service, it) }
            originalContext = null
        }
        private fun contextBase() = ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
        fun exerciseSamplingDispatchRejection(terminal: SamplingRejectionState) {
            org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication())
                .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
            val writer = HandlerThread("sampling-admission-rejection")
            writer.start()
            val handler = Handler(writer.looper)
            val pause = AudioPause(handler)
            val rejectionEntered = CountDownLatch(1)
            val allowRejection = CountDownLatch(1)
            val dispatches = AtomicInteger()
            val dispatchFailures = AtomicInteger()
            val request = SilenceSampleRequest()
            val io = CaptureIoCoordinator(handler,
                onPacket = { _, _, _ -> error("Unexpected sampling PCM transport") },
                onInputFailure = { _, error -> throw AssertionError(error) },
                onWriterFailure = { throw AssertionError(it) },
                onDispatchFailure = {
                    dispatchFailures.incrementAndGet()
                    rejectionEntered.countDown()
                    check(allowRejection.await(8, TimeUnit.SECONDS)) { "Sampling rejection gate timed out" }
                },
                dispatchWriter = { work ->
                    if (dispatches.incrementAndGet() == 1) handler.post(work) else false
                },
            )
            fun awaitRejectionSettlement() {
                val settled = CountDownLatch(1)
                io.afterDispatchFailure { settled.countDown() }
                check(settled.await(8, TimeUnit.SECONDS)) { "Sampling rejection callback did not settle" }
            }
            var failure: Throwable? = null
            fun record(error: Throwable) {
                val first = failure
                if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
            }
            try {
                pause.awaitEntered()
                setField("audioHandler", handler)
                setField("captureIo", io)
                // Timed sampling queues its nonpausing control wake before initial admission.
                // Hold the writer until BOTH tickets are accepted, then execute only that wake.
                // The next dispatch fails, so the accepted initial ticket must reject asynchronously.
                service.sampleSilence(request)
                assertEquals(1, dispatches.get())
                pause.release()
                pause.awaitFinished()
                check(rejectionEntered.await(8, TimeUnit.SECONDS)) { "Sampling admission was not rejected" }
                assertEquals(2, dispatches.get())
                assertTrue("Admission rejection has not delivered yet", request.running())
                if (terminal != SamplingRejectionState.RUNNING) {
                    onAudio {
                        if (terminal == SamplingRejectionState.CLEANUP_PENDING) request.deferCompletionUntilRecorderCleanup()
                        val pcm = ByteArray(8_000 * 4 * 2)
                        request.accept(pcm, 0, pcm.size, 8_000, 1, PcmSampleFormat.PCM_16)
                    }
                }
                val sampled = request.state.value
                if (terminal == SamplingRejectionState.COMPLETE) assertTrue(sampled.complete)
                if (terminal == SamplingRejectionState.CLEANUP_PENDING) assertTrue(sampled.awaitingRecorderCleanup)
                assertTrue("No timer expiry may explain this terminal result", request.remainingTimeoutMillis() > 0L)
                allowRejection.countDown()
                awaitRejectionSettlement()
                assertEquals(1, dispatchFailures.get())
                if (terminal == SamplingRejectionState.RUNNING) {
                    assertEquals(service.getString(R.string.silence_sample_failed), request.state.value.error)
                    assertFalse(request.awaitingResult())
                } else {
                    assertEquals("A late admission rejection must not revoke finished PCM", sampled, request.state.value)
                    if (terminal == SamplingRejectionState.CLEANUP_PENDING) {
                        request.completeRecorderCleanup()
                        assertTrue(request.state.value.complete)
                        assertEquals(null, request.state.value.error)
                    }
                }
                assertTrue(request.remainingTimeoutMillis() > 0L)
            } catch (error: Throwable) {
                record(error)
            } finally {
                allowRejection.countDown()
                pause.release()
                io.closeAdmission()
                try {
                    writer.quitSafely()
                    writer.join(8_000)
                    check(!writer.isAlive) { "Sampling rejection writer did not terminate" }
                    if (dispatches.get() >= 2) awaitRejectionSettlement()
                } catch (cleanup: Throwable) { record(cleanup) }
                // No native input or store operation was admitted on this isolated writer.
                setField("audioHandler", audio)
                try { request.cancel() } catch (cleanup: Throwable) { record(cleanup) }
                try { ShadowLooper.idleMainLooper() } catch (cleanup: Throwable) { record(cleanup) }
            }
            failure?.let { throw it }
        }
        fun exerciseFullOptionalMailbox(entry: OptionalCaptureAdmissionEntry) {
            org.robolectric.Shadows.shadowOf(RuntimeEnvironment.getApplication())
                .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
            val pendingDrain = AtomicReference<Runnable>()
            val completedControls = AtomicInteger()
            val inputStops = AtomicInteger()
            val inputReleases = AtomicInteger()
            val input = object : CaptureAudioInput {
                override val state = android.media.AudioRecord.STATE_INITIALIZED
                override val recordingState = android.media.AudioRecord.RECORDSTATE_RECORDING
                override fun startRecording() = error("Calibration must borrow the running input")
                override fun read(buffer: ByteBuffer, sizeInBytes: Int, readMode: Int): Int =
                    error("This admission fixture supplies PCM explicitly")
                override fun stop() { inputStops.incrementAndGet() }
                override fun release() { inputReleases.incrementAndGet() }
            }
            val io = CaptureIoCoordinator(audio,
                onPacket = { _, _, _ -> error("Unexpected queued PCM") },
                onInputFailure = { _, error -> throw AssertionError(error) },
                onWriterFailure = { throw AssertionError(it) },
                onDispatchFailure = { throw AssertionError(it) },
                dispatchWriter = { pendingDrain.compareAndSet(null, it) },
            )
            fun field(name: String) = ReverbService::class.java.getDeclaredField(name).apply { isAccessible = true }
            val continuity = field("captureContinuityGeneration").get(service) as java.util.concurrent.atomic.AtomicLong
            val beforeContinuity = continuity.get()
            val command = field("listeningCommandGeneration").get(service) as java.util.concurrent.atomic.AtomicLong
            val beforeCommand = command.get()
            val scope = RecordingIncidentStore::class.java.getDeclaredField("historyMutationScope")
                .apply { isAccessible = true }.get(RecordingIncidentStore) as CoroutineScope
            val incidentOwner = requireNotNull(scope.coroutineContext[Job])
            val priorJobs = incidentOwner.children.toSet()
            val priorFeedbackIds = AppFeedbackCenter.events.value.map { it.id }.toSet()
            val sampling = entry != OptionalCaptureAdmissionEntry.UI_BIND && entry != OptionalCaptureAdmissionEntry.UI_REBIND &&
                entry != OptionalCaptureAdmissionEntry.UI_FOREGROUND && entry != OptionalCaptureAdmissionEntry.UI_RETRY_ELIGIBILITY
            val retryField = field("foregroundPhase")
            fun retryPhase() = retryField.getInt(service)
            fun blocked() = retryPhase() and CaptureLifetime.BLOCKED != 0
            val retryOwner = Any()
            val foregroundStarts = AtomicInteger()
            val initial = entry == OptionalCaptureAdmissionEntry.INITIAL_HELD || entry == OptionalCaptureAdmissionEntry.INITIAL_TIMED
            val request = SilenceSampleRequest(held = entry != OptionalCaptureAdmissionEntry.COMPLETED_CLOSE &&
                entry != OptionalCaptureAdmissionEntry.INITIAL_TIMED)
            // Exercise the real sampler close/cancel path. Service admission is called directly;
            // Android binding delivery itself is outside this fixture's ownership.
            val sampler = SilenceSampleOwner(service, request = request)
            fun drain() = onAudio {
                repeat(70) { pendingDrain.getAndSet(null)?.run() }
                check(pendingDrain.get() == null) { "Sampling admission controls did not settle" }
            }
            var failure: Throwable? = null
            fun record(error: Throwable) {
                val first = failure
                if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
            }
            var filled = false
            try {
                setField("captureIo", io)
                setField("captureStoresAdmitted", true)
                setField("state", ReverbService.STATE_LISTENING)
                setField("durableListeningIntentEnabled", true)
                setField("foregroundServiceTypes", ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                setField("audioRecord", input)
                setField("configuredCaptureSnapshot", service.getConfigurationSnapshot())
                if (entry == OptionalCaptureAdmissionEntry.UI_RETRY_ELIGIBILITY) {
                    retryField.setInt(service, CaptureLifetime.startFailed(retryPhase(), foregroundAtAttempt = false))
                    assertTrue(blocked())
                    setField("foregroundServiceTimedOut", true)
                    setField("state", ReverbService.STATE_PAUSED)
                    setField("audioRecord", null)
                    val prior = contextBase().get(service) as Context
                    originalContext = prior
                    contextBase().set(service, object : ContextWrapper(prior) {
                        override fun startForegroundService(intent: Intent): ComponentName {
                            foregroundStarts.incrementAndGet()
                            return ComponentName(service, ReverbService::class.java)
                        }
                    })
                }
                if (sampling && !initial) {
                    service.sampleSilence(request)
                    drain()
                    assertTrue("Calibration must be admitted before capacity is filled", request.running())
                    assertTrue(field("silenceSampleRequest").get(service) === request)
                }
                repeat(64) {
                    assertEquals(CaptureControlMailbox.Admission.ACCEPTED,
                        io.post(pauseInput = false, rejected = { error("Lost admitted filler") },
                            work = { completedControls.incrementAndGet() }))
                }
                filled = true
                assertEquals(CaptureControlMailbox.Admission.FULL,
                    io.post(pauseInput = false, rejected = {}, work = { error("Mailbox was not full") }))
                when (entry) {
                    OptionalCaptureAdmissionEntry.CANCELLED_CLOSE -> {
                        request.cancel()
                        sampler.close()
                    }
                    OptionalCaptureAdmissionEntry.COMPLETED_CLOSE -> {
                        onAudio {
                            val bytes = ByteArray(8_000 * 4 * 2)
                            request.accept(bytes, 0, bytes.size, 8_000, 1, PcmSampleFormat.PCM_16)
                        }
                        assertTrue("Borrowed sampling must complete without releasing capture", request.state.value.complete)
                        sampler.close()
                    }
                    OptionalCaptureAdmissionEntry.INITIAL_HELD, OptionalCaptureAdmissionEntry.INITIAL_TIMED ->
                        service.sampleSilence(request)
                    OptionalCaptureAdmissionEntry.TIMED_CONVERSION -> request.useTimedSample()
                    OptionalCaptureAdmissionEntry.UI_BIND -> service.onBind(Intent(service, ReverbService::class.java))
                    OptionalCaptureAdmissionEntry.UI_REBIND -> service.onRebind(Intent(service, ReverbService::class.java))
                    OptionalCaptureAdmissionEntry.UI_FOREGROUND -> service.setAppUiForeground(Any(), true)
                    OptionalCaptureAdmissionEntry.UI_RETRY_ELIGIBILITY -> {
                        service.setAppUiForeground(retryOwner, true)
                        assertTrue("A refused observation must not spend retry eligibility", CaptureLifetime.retryAvailable(retryPhase()))
                        assertTrue(blocked())
                        assertTrue(field("foregroundServiceTimedOut").getBoolean(service))
                        assertFalse(field("persistenceFailureBlocked").getBoolean(service))
                        assertEquals(0, foregroundStarts.get())
                        drain()
                        assertEquals(64, completedControls.get())
                        service.setAppUiForeground(retryOwner, false)
                        service.setAppUiForeground(retryOwner, true)
                        assertTrue("Admission alone must not spend retry eligibility", CaptureLifetime.retryAvailable(retryPhase()))
                        assertTrue(blocked())
                        assertTrue(field("foregroundServiceTimedOut").getBoolean(service))
                        assertEquals(0, foregroundStarts.get())
                        drain()
                        assertFalse("Only the accepted audio callback consumes the retry", CaptureLifetime.retryAvailable(retryPhase()))
                        assertFalse(blocked())
                        assertFalse(field("foregroundServiceTimedOut").getBoolean(service))
                        assertEquals("Accepted retry reaches the platform handoff without opening input", 1, foregroundStarts.get())
                    }
                }
                assertEquals("Optional UI/calibration work must never pause healthy capture on a full queue",
                    ReverbService.STATE_LISTENING, field("state").getInt(service))
                assertFalse(field("persistenceFailureBlocked").getBoolean(service))
                assertFalse((field("captureCommandAdmissionFailed").get(service) as AtomicBoolean).get())
                assertEquals(beforeContinuity, continuity.get())
                assertEquals(beforeCommand, command.get())
                assertEquals(0, inputStops.get())
                assertEquals(0, inputReleases.get())
                if (sampling) {
                    assertFalse("Refusal/close must settle calibration immediately", request.awaitingResult())
                    if (entry == OptionalCaptureAdmissionEntry.CANCELLED_CLOSE || entry == OptionalCaptureAdmissionEntry.COMPLETED_CLOSE) {
                        assertTrue(request.state.value.cancelled)
                        assertEquals(null, request.state.value.error)
                    } else {
                        assertFalse(request.state.value.cancelled)
                        assertTrue("A live optional refusal needs a terminal request error", request.state.value.error != null)
                    }
                }
                assertEquals(priorFeedbackIds, AppFeedbackCenter.events.value.map { it.id }.toSet())
            } catch (error: Throwable) {
                record(error)
            } finally {
                // Red paths may own the reserved emergency ticket and asynchronous incident work.
                // Close admission before cancellation; drain those exact owners before store close.
                setField("serviceDestroying", true)
                io.closeAdmission()
                try { sampler.close() } catch (cleanup: Throwable) { record(cleanup) }
                var drained = false
                try {
                    drain()
                    if (filled) assertEquals(64, completedControls.get())
                    drained = true
                } catch (cleanup: Throwable) { record(cleanup) }
                if (drained) {
                    setField("audioRecord", null)
                    setField("silenceSampleRequest", null)
                    try { ShadowLooper.idleMainLooper() } catch (cleanup: Throwable) { record(cleanup) }
                    var incidentsDrained = false
                    try {
                        runBlocking { withTimeout(8_000) { (incidentOwner.children.toSet() - priorJobs).forEach { it.join() } } }
                        incidentsDrained = true
                    } catch (cleanup: Throwable) { record(cleanup) }
                    if (incidentsDrained) {
                        AppFeedbackCenter.events.value.filter { it.id !in priorFeedbackIds }
                            .forEach { AppFeedbackCenter.acknowledge(it.id) }
                    }
                } else {
                    beforeStoreClose = { error("Sampling fixture still owns unsettled controls; preserve storage") }
                }
            }
            failure?.let { throw it }
        }
        fun installLiveCheckpointCoordinator(): CaptureIoCoordinator {
            val io = CaptureIoCoordinator(audio,
                onPacket = { _, _, _ -> error("Unexpected PCM in checkpoint test") },
                onInputFailure = { _, error -> throw AssertionError(error) },
                onWriterFailure = { throw AssertionError(it) },
                onDispatchFailure = { throw AssertionError(it) },
            )
            setField("captureIo", io)
            setField("captureStoresAdmitted", true)
            return io
        }
        fun awaitCheckpointControls(io: CaptureIoCoordinator) {
            val settled = CountDownLatch(1)
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED,
                io.post(pauseInput = false, rejected = { error("Checkpoint sentinel rejected") },
                    work = { settled.countDown() }))
            check(settled.await(8, TimeUnit.SECONDS)) { "Checkpoint controls did not reach their FIFO sentinel" }
            onAudio { } // The sentinel's ticket retirement completes before this writer fence.
        }
        fun rejectAcceptedCheckpointDispatch(action: () -> Unit = service::onLowMemory) {
            // A rejected coordinator quits its writer. Isolate that owner so the fixture's
            // healthy storage writer remains available for the next request and terminal cleanup.
            val rejectedWriter = HandlerThread("checkpoint-rejected-dispatch")
            rejectedWriter.start()
            val dispatches = AtomicInteger()
            val failures = AtomicInteger()
            val io = CaptureIoCoordinator(Handler(rejectedWriter.looper),
                onPacket = { _, _, _ -> error("Unexpected PCM in rejected checkpoint") },
                onInputFailure = { _, error -> throw AssertionError(error) },
                onWriterFailure = { throw AssertionError(it) },
                onDispatchFailure = { failures.incrementAndGet() },
                dispatchWriter = { dispatches.incrementAndGet(); false },
            )
            var failure: Throwable? = null
            try {
                setField("captureIo", io)
                setField("captureStoresAdmitted", true)
                // CaptureIo.post returns ACCEPTED even when dispatch of that admitted ticket
                // fails; its asynchronous rejected callback owns settlement, not !posted.
                action()
                assertEquals(1, dispatches.get())
            } catch (error: Throwable) {
                failure = error
            } finally {
                try {
                    if (dispatches.get() > 0) {
                        val settled = CountDownLatch(1)
                        io.afterDispatchFailure { settled.countDown() }
                        check(settled.await(8, TimeUnit.SECONDS)) { "Accepted rejection did not settle" }
                    }
                } catch (cleanup: Throwable) {
                    val first = failure
                    if (first == null) failure = cleanup else if (first !== cleanup) first.addSuppressed(cleanup)
                }
                try {
                    rejectedWriter.quitSafely()
                    rejectedWriter.join(8_000)
                    check(!rejectedWriter.isAlive) { "Rejected checkpoint writer did not terminate" }
                } catch (cleanup: Throwable) {
                    val first = failure
                    if (first == null) failure = cleanup else if (first !== cleanup) first.addSuppressed(cleanup)
                }
            }
            failure?.let { throw it }
            assertEquals(1, failures.get())
        }
        fun persistedIndexGenerations(): List<Long> = onAudio {
            val root = requireNotNull(ServiceStateOsShadow.fixtureRoot)
            listOf("one", "loop").map { directory ->
                listOf(BUFFER_INDEX_A_FILE_NAME, BUFFER_INDEX_B_FILE_NAME).mapNotNull { name ->
                    val file = root.resolve(directory).resolve(name).toFile()
                    if (!file.exists()) null else {
                        val bytes = file.readBytes()
                        check(bytes.size >= 24) { "Truncated fixture index: $file" }
                        // Read the persisted index sequence, not a Service scheduling counter.
                        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getLong(8)
                    }
                }.maxOrNull() ?: error("Missing fixture index for $directory")
            }
        }
        fun withHeldCheckpointDispatch(body: (io: CaptureIoCoordinator, drain: () -> Unit) -> Unit) {
            val pendingDrain = AtomicReference<Runnable>()
            val io = CaptureIoCoordinator(audio,
                onPacket = { _, _, _ -> error("Unexpected PCM in stopped checkpoint test") },
                onInputFailure = { _, error -> throw AssertionError(error) },
                onWriterFailure = { throw AssertionError(it) },
                onDispatchFailure = { throw AssertionError(it) },
                dispatchWriter = { pendingDrain.compareAndSet(null, it) },
            )
            setField("captureIo", io)
            setField("captureStoresAdmitted", true)
            val drain = {
                onAudio {
                    repeat(65) { pendingDrain.getAndSet(null)?.run() }
                    check(pendingDrain.get() == null) { "Checkpoint controls did not settle" }
                }
            }
            try { body(io, drain) } catch (error: Throwable) {
                try { drain() } catch (cleanup: Throwable) {
                    if (cleanup !== error) error.addSuppressed(cleanup)
                }
                throw error
            }
            drain()
        }
        fun settingsLifetime() = ReverbService::class.java.getDeclaredField("settingsRuntimeLifetime")
            .apply { isAccessible = true }.get(service) as SettingsRuntimeLifetime

        fun installSettingsLifetime(
            dispatch: (Runnable) -> Boolean = audio::post,
            response: () -> ComponentName?,
        ): List<Intent> {
            val starts = mutableListOf<Intent>()
            val prior = contextBase().get(service) as Context
            originalContext = prior
            contextBase().set(service, object : ContextWrapper(prior) {
                override fun startService(intent: Intent): ComponentName? {
                    starts += Intent(intent)
                    return response()
                }
            })
            setField("captureStoresAdmitted", false) // Ownership only; configuration is outside this test.
            setField("captureIo", CaptureIoCoordinator(audio,
                onPacket = { _, _, _ -> error("Unexpected PCM in Settings lifetime test") },
                onInputFailure = { _, error -> throw AssertionError("Unexpected input", error) },
                onWriterFailure = { error -> throw AssertionError("Unexpected writer failure", error) },
                onDispatchFailure = { error -> throw AssertionError("Unexpected dispatch failure", error) },
                dispatchWriter = dispatch,
            ))
            return starts
        }
        fun withFullCaptureMailbox(body: (sync: () -> Unit, drainRetention: () -> Unit) -> Unit) {
            // Hold only the coordinator's single pending drain. The real audio Handler and
            // maintenance executor can run while every normal FIFO ticket remains occupied.
            val pendingDrain = AtomicReference<Runnable>()
            val completed = AtomicInteger()
            val io = CaptureIoCoordinator(audio,
                onPacket = { _, _, _ -> error("Unexpected PCM input") },
                onInputFailure = { _, error -> throw AssertionError(error) },
                onWriterFailure = { throw AssertionError(it) },
                onDispatchFailure = { throw AssertionError(it) },
                dispatchWriter = { pendingDrain.compareAndSet(null, it) },
            )
            val maintenance = Executors.newSingleThreadExecutor()
            val syncWorker = Executors.newSingleThreadExecutor()
            fun field(name: String) = ReverbService::class.java.getDeclaredField(name).apply { isAccessible = true }
            val continuity = field("captureContinuityGeneration").get(service) as java.util.concurrent.atomic.AtomicLong
            val generation = continuity.get()
            val runSync = ReverbService::class.java.getDeclaredMethod("syncDirtyAudioPayloads").apply { isAccessible = true }
            try {
                setField("captureIo", io)
                setField("bufferClearExecutor", maintenance)
                setField("state", ReverbService.STATE_LISTENING)
                setField("captureStoresAdmitted", true)
                setField("durableListeningIntentEnabled", true)
                setField("foregroundServiceTypes", ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                onAudio { loop.enableDeferredRetentionCleanup(); one.enableDeferredRetentionCleanup() }
                repeat(64) {
                    assertEquals(CaptureControlMailbox.Admission.ACCEPTED, io.post(pauseInput = false,
                        rejected = { error("Lost admitted control") }, work = { completed.incrementAndGet() }))
                }
                fun assertFull() {
                    assertEquals(CaptureControlMailbox.Admission.FULL, io.post(pauseInput = false,
                        rejected = {}, work = { error("Unexpected spare control ticket") }))
                }
                assertFull()
                body({
                    syncWorker.submit { runSync.invoke(service) }.get(8, TimeUnit.SECONDS)
                    assertEquals(ReverbService.STATE_LISTENING, field("state").getInt(service))
                    assertFalse(field("persistenceFailureBlocked").getBoolean(service))
                    assertEquals(generation, continuity.get())
                    assertFull()
                }, {
                    // One excess whole chunk. Allow its retirement and any follow-up unlink pass.
                    repeat(3) {
                        onAudio { }
                        ShadowLooper.idleMainLooper()
                        maintenance.submit {}.get(8, TimeUnit.SECONDS)
                    }
                    assertEquals(ReverbService.STATE_LISTENING, field("state").getInt(service))
                    assertFull()
                })
                onAudio {
                    repeat(65) { pendingDrain.getAndSet(null)?.run() }
                    assertEquals(64, completed.get())
                    assertTrue(pendingDrain.get() == null)
                }
            } finally {
                syncWorker.shutdown()
                maintenance.shutdown()
                check(syncWorker.awaitTermination(8, TimeUnit.SECONDS))
                check(maintenance.awaitTermination(8, TimeUnit.SECONDS))
            }
        }

        fun assertSettingsStarts(starts: List<Intent>, count: Int) {
            assertEquals(List(count) { ReverbService.ACTION_SETTINGS_RUNTIME_KEEPALIVE }, starts.map { it.action })
            assertEquals(List(count) { ComponentName(service, ReverbService::class.java) }, starts.map { it.component })
        }
        fun deliverUiKeepalive(startId: Int): Int = service.onStartCommand(
            Intent(service, ReverbService::class.java).setAction("app.smallthingz.reverb.UI_CAPTURE_KEEPALIVE"),
            0, startId,
        )
        fun loopingLeaseCount(): Int = onAudio {
            synchronized(loop) {
                PersistentAudioChunkStore::class.java.getDeclaredField("activeRangeLeases")
                    .apply { isAccessible = true }.getInt(loop)
            }
        }
        fun loopingSourceBytes(): Map<String, List<Byte>> = onAudio {
            val chunks = requireNotNull(ServiceStateOsShadow.fixtureRoot).resolve("loop")
                .resolve(BUFFER_CHUNKS_FOLDER_NAME).toFile()
            val files = requireNotNull(chunks.listFiles())
            check(files.isNotEmpty() && files.all { it.isFile })
            files.associate { it.name to it.readBytes().toList() }
        }
        private var storesCloseAttempted = false
        var storesClosedSuccessfully = false
            private set
        fun setField(name: String, value: Any?) {
            ReverbService::class.java.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
        }
        fun <T> onAudio(work: () -> T): T {
            val task = FutureTask(Callable { work() })
            check(audio.post(task)) { "Fixture audio Handler rejected work" }
            return task.get(8, TimeUnit.SECONDS)
        }
        fun pumpDelivery() {
            // A queued Main callback can post a fresh audio sample. Drain that finite round trip.
            repeat(3) {
                onAudio { }
                ShadowLooper.idleMainLooper()
            }
        }
        fun proveHealthyThenReset(): States {
            val callback = States()
            service.getState(callback)
            pumpDelivery()
            assertEquals(0, callback.awaiting)
            assertEquals(listOf(healthyState(0L, ReverbService.BufferSlot.ONE_SHOT)), callback.values)
            callback.values.clear()
            return callback
        }
        fun closeStores() {
            if (storesCloseAttempted) return
            storesCloseAttempted = true
            var failure: Throwable? = null
            try { one.close() } catch (error: Throwable) { failure = error }
            try { loop.close() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure.addSuppressed(error)
            }
            failure?.let { throw it }
            storesClosedSuccessfully = true
        }
    }

    private fun withRetentionHeaderIo(body: (Fixture) -> Unit) {
        // Finalized-chunk retirement verifies the header through an owned Os.open/read descriptor.
        JournalHostIoShadow.reset()
        Closeable { JournalHostIoShadow.finishFixture()?.let { throw it } }.use {
            withFixture { fixture ->
                // Witness the selected method shadow on a real finalized fixture chunk before
                // interpreting any later PAUSED transition as a capture scheduling failure.
                val root = requireNotNull(ServiceStateOsShadow.fixtureRoot)
                val dir = root.resolve("loop").resolve(BUFFER_CHUNKS_FOLDER_NAME).toFile()
                val chunk = requireNotNull(dir.listFiles()).first { it.isFile }
                val expected = chunk.inputStream().use { it.read() }
                assertTrue("Missing fixture header", expected >= 0)
                val fd = Os.open(chunk.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
                try {
                    assertEquals("Fixture must own the open descriptor", 1, JournalHostIoShadow.outstandingOwners)
                    val byte = ByteArray(1)
                    assertEquals("No fixture header byte delivered", 1, Os.read(fd, byte, 0, 1))
                    assertEquals(expected, byte[0].toInt() and 255)
                } finally {
                    Os.close(fd)
                }
                assertEquals(0, JournalHostIoShadow.outstandingOwners)
                body(fixture)
            }
        }
    }

    @Test
    fun acceptedCommandCompletionDispatchRejectionSettlesAfterCleanupExactlyOnce() = withFixture { f ->
        // Dispatch failure owns/quits its writer; keep the fixture's storage writer healthy.
        val writer = HandlerThread("command-completion-rejection")
        writer.start()
        val cleanupEntered = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val cleanupFinished = AtomicBoolean()
        val dispatches = AtomicInteger()
        val failures = AtomicInteger()
        val commands = AtomicInteger()
        val commandRejections = AtomicInteger()
        val idle = AtomicInteger()
        val admission = CaptureCommandAdmission()
        val acceptedCompletion = AtomicReference<Runnable>()
        val post = ReverbService::class.java.getDeclaredMethod(
            "postCaptureCommandCompletion", Runnable::class.java).apply { isAccessible = true }
        val io = CaptureIoCoordinator(Handler(writer.looper),
            onPacket = { _, _, _ -> error("No input installed") },
            onInputFailure = { _, error -> throw AssertionError(error) },
            onWriterFailure = { throw AssertionError(it) },
            onDispatchFailure = {
                failures.incrementAndGet()
                cleanupEntered.countDown()
                check(releaseCleanup.await(8, TimeUnit.SECONDS)) { "Dispatch cleanup gate timed out" }
                cleanupFinished.set(true)
            },
            dispatchWriter = { dispatches.incrementAndGet(); false },
        )
        var failure: Throwable? = null
        fun attempt(work: () -> Unit) {
            try { work() } catch (error: Throwable) {
                val first = failure
                if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
            }
        }
        try {
            f.setField("captureIo", io)
            f.onAudio {
                assertTrue(admission.submit(
                    retainLifetime = { true },
                    enqueue = {
                        acceptedCompletion.set(it)
                        (post.invoke(f.service, it) as Boolean).also { accepted ->
                            assertTrue("Dispatch failure follows accepted ownership", accepted)
                        }
                    },
                    enqueueCommand = { it.run(); true },
                    onIdle = {
                        assertTrue("Completion overtook failed-writer cleanup", cleanupFinished.get())
                        idle.incrementAndGet(); Unit
                    },
                    onRejected = { commandRejections.incrementAndGet(); Unit },
                ) { commands.incrementAndGet() })
            }
            assertTrue(cleanupEntered.await(8, TimeUnit.SECONDS))
            assertTrue(admission.isActive())
            assertEquals(0, idle.get())
            assertEquals(1, commands.get())
        } catch (error: Throwable) {
            failure = error
        } finally {
            releaseCleanup.countDown()
            attempt {
                if (dispatches.get() > 0) {
                    val settled = CountDownLatch(1)
                    io.afterDispatchFailure { settled.countDown() }
                    check(settled.await(8, TimeUnit.SECONDS)) { "Command rejection did not settle" }
                }
            }
            attempt { writer.quitSafely(); writer.join(8_000); check(!writer.isAlive) }
            attempt { f.installLiveCheckpointCoordinator() }
        }
        failure?.let { throw it }
        assertFalse(admission.isActive())
        assertEquals(1, failures.get())
        assertEquals(1, dispatches.get())
        assertEquals(0, commandRejections.get())
        assertEquals(1, idle.get())
        // Late delivery cannot claim the already rejected completion a second time.
        requireNotNull(acceptedCompletion.get()).run()
        rejectCaptureCommandWork(requireNotNull(acceptedCompletion.get()))
        assertEquals(1, idle.get())
        assertFalse(admission.isActive())
    }

    private fun withFixture(onLoopMaintenanceNeeded: () -> Unit = {},
        loopMutableSlotSync: (FileDescriptor) -> Unit = { it.sync() }, body: (Fixture) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        check(ServiceStateOsShadow.fixtureRoot == null) { "Prior Service fixture still owns its OS shadow" }
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "service-state-delivery-").toFile()
        ServiceStateOsShadow.fixtureRoot = root.toPath().toAbsolutePath().normalize()
        val one = PersistentAudioChunkStore(File(root, "one"), overwriteOldest = false, directorySync = {})
        val loop = PersistentAudioChunkStore(File(root, "loop"), directorySync = {},
            onMaintenanceNeeded = onLoopMaintenanceNeeded, mutableSlotSync = loopMutableSlotSync)
        val thread = HandlerThread("service-state-test-audio")
        var fixture: Fixture? = null
        var failure: Throwable? = null
        var drained = false
        var storesClosed = false
        var joined = false
        fun record(error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        }
        try {
            assertEquals(StoragePathState.PRESENT, storageDirectoryState(root))
            assertEquals(StoragePathState.MISSING, storageDirectoryState(File(root, "one")))
            val link = root.toPath().resolve("nofollow-check")
            Files.createSymbolicLink(link, root.toPath())
            try { assertEquals(StoragePathState.UNAVAILABLE, storageDirectoryState(link.toFile())) }
            finally { Files.delete(link) }
            for ((store, payloadBytes) in listOf(one to 256, loop to 512)) {
                store.configure(RetentionMode.SIZE, 4096L, 8_000, 1, PcmSampleFormat.PCM_16)
                val bytes = ByteArray(payloadBytes) { (it * 13 + 1).toByte() }
                assertEquals(payloadBytes, store.append(bytes, 0, bytes.size))
                requireNotNull(store.acquireRange(0.0, store.durationSeconds())).use { lease ->
                    assertArrayEquals(bytes, readStoreTestPcm16Mono8Khz(lease))
                }
            }
            thread.start()
            // ServiceController attaches Android context; onCreate is deliberately not invoked.
            val service = Robolectric.buildService(ReverbService::class.java).get()
            val current = Fixture(service, Handler(thread.looper), one, loop)
            fixture = current
            current.setField("audioHandler", Handler(thread.looper))
            current.setField("oneShotAudioChunkStore", one)
            current.setField("loopingAudioChunkStore", loop)
            current.setField("captureStoresReady", true)
            current.setField("captureInitializationPending", false)
            current.setField("configuredRetentionMode", RetentionMode.SIZE)
            current.setField("durableCaptureIntentAuthorityValid", true)
            current.setField("durableListeningIntentEnabled", false)
            current.setField("durableCaptureBufferSlot", ReverbService.BufferSlot.ONE_SHOT)
            assertTrue(getRecorderPreferences(service).edit()
                .putBoolean(PrefKey.AUDIO_MEMORY_ENABLED, false)
                .putInt(PrefKey.CAPTURE_BUFFER_SLOT, ReverbService.BufferSlot.ONE_SHOT.storageCode.toInt()).commit())
            body(current)
        } catch (error: Throwable) {
            failure = error
        } finally {
            val current = fixture
            if (current == null) {
                // No audio work is submitted before Fixture exists; close early setup owners here.
                drained = true
                var closed = true
                try { one.close() } catch (error: Throwable) { closed = false; record(error) }
                try { loop.close() } catch (error: Throwable) { closed = false; record(error) }
                storesClosed = closed
            } else {
                current.releaseAudioPauses()
                try { current.restoreContext() } catch (error: Throwable) { record(error) }
                try {
                    current.setField("serviceDestroying", true)
                    current.pumpDelivery()
                    current.beforeStoreClose()
                    drained = true
                    current.onAudio { current.closeStores() }
                    storesClosed = current.storesClosedSuccessfully
                } catch (error: Throwable) { record(error) }
            }
            if (thread.isAlive && drained) {
                try {
                    check(thread.quitSafely()) { "Fixture audio thread refused quit" }
                    thread.join(8_000L)
                    check(!thread.isAlive) { "Fixture audio thread did not finish; retaining $root" }
                    joined = true
                } catch (error: Throwable) { record(error) }
            } else if (!thread.isAlive) joined = true
            if (drained && storesClosed && joined) {
                try {
                    check(root.deleteRecursively()) { "Cannot delete owned fixture $root" }
                    ServiceStateOsShadow.fixtureRoot = null
                }
                catch (error: Throwable) { record(error) }
            } else {
                record(AssertionError("Incomplete fixture cleanup; retaining owners and $root"))
            }
            // A partial lifecycle has no onCreate-owned work; never call controller.destroy().
        }
        failure?.let { throw it }
    }

    private companion object {
        fun unavailableState() = State(
            commandGeneration = 0L,
            listeningEnabled = false,
            activeBufferSlot = ReverbService.BufferSlot.ONE_SHOT,
            oneShotSeconds = 0f,
            oneShotBytes = 0L,
            loopingSeconds = 0f,
            loopingBytes = 0L,
            oneShotIsEnabled = false,
            oneShotIsFull = false,
            loopingIsEnabled = false,
            retentionMode = null,
            exporting = false,
        )

        fun healthyState(generation: Long, slot: ReverbService.BufferSlot) = State(
            commandGeneration = generation,
            listeningEnabled = false,
            activeBufferSlot = slot,
            oneShotSeconds = 0.016f,
            oneShotBytes = 256L,
            loopingSeconds = 0.032f,
            loopingBytes = 512L,
            oneShotIsEnabled = true,
            oneShotIsFull = false,
            loopingIsEnabled = true,
            retentionMode = RetentionMode.SIZE,
            exporting = false,
        )
    }
}
