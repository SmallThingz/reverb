package app.smallthingz.reverb

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.media.AudioRecord
import android.os.Handler
import android.os.HandlerThread
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@LooperMode(LooperMode.Mode.PAUSED)
class CaptureIoBacklogTest {
    @Test fun detachedProofKeepsOnlyTheRecordAndCannotAcceptAReplacementWithEqualGenerations() {
        withFixture(CapturePcmBudget(2, 8, 32, 8), emptyList()) { f ->
            f.onWriter {
                fun install() = f.coordinator.install(f.source, 1, 2,
                    CaptureIoCoordinator.Storage(f.storage.budget),
                    admit = { error("No capture reads are scheduled") },
                    mayComplete = { error("No capture read was admitted") }, captureClockRequested = { false })
                val first = install()
                val proof = first.owner
                try {
                    assertSame(f.source, proof.record)
                    assertTrue(f.coordinator.ownsInput(proof))
                    val retained = proof.javaClass.declaredFields.filterNot { java.lang.reflect.Modifier.isStatic(it.modifiers) }
                    assertEquals(listOf(CaptureAudioInput::class.java), retained.map { it.type })
                } finally {
                    assertTrue(f.coordinator.detach(f.source))
                    first.thread.join(5000)
                    assertFalse(first.thread.isAlive)
                }
                assertFalse(f.coordinator.ownsInput(proof))
                val replacement = install()
                try {
                    assertSame(proof.record, replacement.record)
                    assertEquals(first.releaseGeneration, replacement.releaseGeneration)
                    assertEquals(first.continuityGeneration, replacement.continuityGeneration)
                    assertFalse(f.coordinator.ownsInput(proof))
                    assertTrue(f.coordinator.ownsInput(replacement.owner))
                } finally {
                    assertTrue(f.coordinator.detach(f.source))
                    replacement.thread.join(5000)
                    assertFalse(replacement.thread.isAlive)
                }
            }
            assertEquals(0, f.source.reads.get())
        }
    }

    @Test fun stopLifetimeTransfersPastHeldDispatchCleanupForAcceptedAndLateRejection() {
        val writer = HandlerThread("stop-dispatch-lifetime-test")
        writer.start()
        val cleanupEntered = CountDownLatch(1)
        val releaseCleanup = CountDownLatch(1)
        val acceptedSettled = CountDownLatch(1)
        val lateSettled = CountDownLatch(1)
        val acceptedCalls = AtomicInteger()
        val lateCalls = AtomicInteger()
        val declinedFinishedCalls = AtomicInteger()
        val callbackFailure = AtomicReference<Throwable>()
        val lifetimeHeld = java.util.concurrent.atomic.AtomicBoolean(true)
        val lifetimeReleases = AtomicInteger()
        val nativeReleases = AtomicInteger()
        val rejections = AtomicInteger()
        lateinit var coordinator: CaptureIoCoordinator
        fun finishLifetime(calls: AtomicInteger, settled: CountDownLatch) {
            try {
                calls.incrementAndGet()
                assertEquals(1, nativeReleases.get())
                assertEquals("Accepted rejection must precede lifetime handoff", 1, rejections.get())
                if (lifetimeHeld.compareAndSet(true, false)) lifetimeReleases.incrementAndGet()
            } catch (error: Throwable) {
                callbackFailure.compareAndSet(null, error)
            } finally { settled.countDown() }
        }
        coordinator = CaptureIoCoordinator(Handler(writer.looper),
            onPacket = { _, _, _ -> error("No input installed") },
            onInputFailure = { _, _ -> error("No input installed") },
            onWriterFailure = { throw it },
            onDispatchFailure = {
                cleanupEntered.countDown()
                try {
                    check(releaseCleanup.await(5, TimeUnit.SECONDS))
                    nativeReleases.incrementAndGet()
                } catch (error: Throwable) {
                    callbackFailure.compareAndSet(null, error)
                    throw error
                }
            }, dispatchWriter = { false })
        var failure: Throwable? = null
        fun attempt(work: () -> Unit) {
            try { work() } catch (error: Throwable) {
                if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
            }
        }
        try {
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, coordinator.post(
                pauseInput = true, allowTerminal = true, stopDrainOwner = Any(),
                // Match Service wiring: accepted ownership settles through the coordinator hook.
                onFinished = { finishLifetime(acceptedCalls, acceptedSettled) },
                rejected = { rejections.incrementAndGet(); Unit },
                work = { error("Failed dispatcher executed Stop drain") }))
            assertTrue(cleanupEntered.await(5, TimeUnit.SECONDS))
            assertEquals(CaptureControlMailbox.Admission.DISPATCH_FAILED, coordinator.post(
                pauseInput = true, stopDrainOwner = Any(),
                onFinished = { declinedFinishedCalls.incrementAndGet(); Unit },
                rejected = { error("Unaccepted late request acquired callback ownership") }, work = { error("Late work ran") }))
            coordinator.afterDispatchFailure { finishLifetime(lateCalls, lateSettled) }
            // The cleanup callback is gated, so neither accepted rejection nor the late
            // synchronous-refusal handoff may release the service lifetime yet.
            assertTrue(lifetimeHeld.get())
            assertEquals(0, rejections.get())
            assertEquals(0, lifetimeReleases.get())
            assertEquals(0, acceptedCalls.get())
            assertEquals(0, lateCalls.get())
            releaseCleanup.countDown()
            // The late handoff is already queued. Two FIFO markers also cover a
            // settlement callback enqueued by earlier rejection processing.
            fenceRejectionWorker()
            assertEquals("Accepted onFinished must settle exactly once", 1, acceptedCalls.get())
            assertEquals("Late declined handoff must settle exactly once", 1, lateCalls.get())
            assertTrue(acceptedSettled.await(0, TimeUnit.SECONDS))
            assertTrue(lateSettled.await(0, TimeUnit.SECONDS))
            callbackFailure.get()?.let { throw it }
            assertFalse(lifetimeHeld.get())
            assertEquals(1, nativeReleases.get())
            assertEquals(1, rejections.get())
            assertEquals(1, lifetimeReleases.get())
            assertEquals("Declined admission transfers no settlement callback", 0, declinedFinishedCalls.get())
        } catch (error: Throwable) {
            failure = error
        } finally {
            releaseCleanup.countDown()
            attempt { writer.quitSafely(); writer.join(5_000) }
            if (writer.isAlive) attempt { writer.interrupt(); writer.quit(); writer.join(5_000) }
            attempt { check(!writer.isAlive) { "Stop dispatch writer did not terminate" } }
            attempt { fenceRejectionWorker() }
            attempt { callbackFailure.get()?.let { throw it } }
        }
        failure?.let { throw it }
    }

    private fun fenceRejectionWorker() {
        val field = CaptureIoCoordinator::class.java.getDeclaredField("rejectionWorker").apply { isAccessible = true }
        val worker = field.get(null) as ExecutorService
        // Settlement can enqueue an accepted receiver behind the first marker. The
        // second FIFO marker also waits for that receiver's handoff to finish.
        repeat(2) { worker.submit {}.get(5, TimeUnit.SECONDS) }
    }

    @Test fun queuedStopDrainRequiresDrainedExactOwnerAndPreservesRunningControls() {
        val packet = byteArrayOf(1, 2)
        withFixture(CapturePcmBudget(2, 8, 32, 8), listOf(packet), holdNextRead = true,
            heldReadBytes = byteArrayOf(99, 98)) { f ->
            f.start()
            f.await(f.source.extraReadEntered)
            val owner = Any()
            val replacementOwner = Any()
            val originalWork = AtomicInteger()
            val originalRejections = AtomicInteger()
            val replacementWork = AtomicInteger()
            val rejectedWork = AtomicInteger()
            val prefixChecked = CountDownLatch(1)
            val headFinished = CountDownLatch(1)
            val failure = AtomicReference<Throwable>()
            val order = mutableListOf<String>()
            fun checked(done: CountDownLatch, work: () -> Unit) {
                try { work() } catch (error: Throwable) { failure.compareAndSet(null, error) }
                finally { done.countDown() }
            }
            fun unexpectedCallback() { rejectedWork.incrementAndGet() }
            f.beforeFirstPacketCompletes = {
                checked(prefixChecked) {
                    f.coordinator.stopInput(preserveInFlight = false)
                    assertFalse("Still-owned PCM must prevent retirement", f.coordinator.retireQueuedStopDrain(owner))
                }
            }
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, allowTerminal = true, rejected = ::unexpectedCallback, work = {
                    checked(headFinished) {
                        order.add("head-start")
                        assertFalse(f.coordinator.retireQueuedStopDrain(Any()))
                        assertEquals(CaptureControlMailbox.Admission.FULL, f.coordinator.post(
                            pauseInput = true, stopDrainOwner = replacementOwner,
                            rejected = ::unexpectedCallback, work = ::unexpectedCallback))
                        assertTrue(f.coordinator.retireQueuedStopDrain(owner))
                        assertFalse(f.coordinator.retireQueuedStopDrain(owner))
                        assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                            pauseInput = true, allowTerminal = true, stopDrainOwner = replacementOwner,
                            rejected = ::unexpectedCallback, work = {
                                try {
                                    replacementWork.incrementAndGet()
                                    order.add("replacement")
                                    // A running drain still owns its slot and terminal callback.
                                    assertFalse(f.coordinator.retireQueuedStopDrain(replacementOwner))
                                    assertEquals(CaptureControlMailbox.Admission.FULL, f.coordinator.post(
                                        pauseInput = true, stopDrainOwner = Any(),
                                        rejected = ::unexpectedCallback, work = ::unexpectedCallback))
                                } catch (error: Throwable) { failure.compareAndSet(null, error) }
                            }))
                        order.add("head-end")
                    }
                }))
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, allowTerminal = true, stopDrainOwner = owner,
                rejected = { originalRejections.incrementAndGet(); Unit },
                work = { originalWork.incrementAndGet(); Unit }))
            f.releaseWriter.countDown()
            f.await(prefixChecked)
            failure.get()?.let { throw it }
            assertEquals(0, originalWork.get())
            f.source.releaseExtraRead.countDown()
            f.await(headFinished)
            failure.get()?.let { throw it }
            f.awaitDrained()
            f.detach()
            failure.get()?.let { throw it }
            assertEquals(listOf("head-start", "head-end", "replacement"), order)
            assertEquals(0, originalWork.get())
            assertEquals(0, originalRejections.get())
            assertEquals(1, replacementWork.get())
            assertEquals(0, rejectedWork.get())
            assertArrayEquals(packet, f.delivered.single())
            assertTrue(f.storage.ring.isDrained())
            assertFalse(f.storage.ring.status().fence)
            assertNull(f.unexpected.get())
        }
    }

    @Test fun saturatedStopAndFailureBothRetainDrainAndTerminalCapacityInEitherOrder() {
        for (failureFirst in listOf(false, true)) {
            val packets = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4), byteArrayOf(5, 6))
            withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true,
                heldReadBytes = byteArrayOf(99, 98)) { f ->
                f.start()
                f.await(f.source.extraReadEntered)
                val normal = java.util.concurrent.atomic.AtomicIntegerArray(64)
                val failureCalls = AtomicInteger()
                val drainCalls = AtomicInteger()
                val terminalCalls = AtomicInteger()
                val stopped = CountDownLatch(1)
                val closed = CountDownLatch(1)
                val owner = Any()
                repeat(64) { index ->
                    assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                        pauseInput = false, allowTerminal = true,
                        rejected = { error("Accepted ordinary control rejected") },
                        work = { normal.incrementAndGet(index); Unit }))
                }
                fun postFailure() {
                    assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                        pauseInput = true, allowTerminal = true, emergency = true,
                        rejected = { error("Failure reservation rejected") }, work = {
                            failureCalls.incrementAndGet()
                            assertTrue(f.storage.ring.isDrained())
                        }))
                }
                if (failureFirst) postFailure()
                assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                    pauseInput = true, allowTerminal = true, stopCommand = true,
                    stop = CaptureIoCoordinator.StopFence(f.installed, onlyIfReading = false),
                    rejected = { error("Stop command rejected") }, work = {
                        f.coordinator.stopInput(preserveInFlight = false)
                        assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                            pauseInput = true, allowTerminal = true, stopDrainOwner = owner,
                            rejected = { error("Nested Stop drain rejected") }, work = {
                                drainCalls.incrementAndGet()
                                assertTrue(f.storage.ring.isDrained())
                            }))
                        f.coordinator.closeAdmission()
                        assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                            pauseInput = true, allowTerminal = true, terminalClose = true,
                            rejected = { error("Reserved terminal close rejected") }, work = {
                                assertEquals(1, drainCalls.get())
                                assertEquals(1, failureCalls.get())
                                terminalCalls.incrementAndGet()
                                f.detachOnWriter()
                                closed.countDown()
                            }))
                        stopped.countDown()
                    }))
                if (!failureFirst) postFailure()
                f.releaseWriter.countDown()
                f.await(stopped)
                assertTrue(f.storage.ring.status().reading)
                assertEquals(0, drainCalls.get())
                assertEquals(0, failureCalls.get())
                assertEquals(0, terminalCalls.get())
                f.source.releaseExtraRead.countDown()
                f.await(closed)
                f.writer.looper.thread.join(5_000)
                assertFalse("Terminal control left the writer alive", f.writer.looper.thread.isAlive)
                f.installed.thread.join(5_000)
                assertFalse("Terminal control left the reader alive", f.installed.thread.isAlive)
                repeat(64) { assertEquals(1, normal.get(it)) }
                assertEquals(1, drainCalls.get())
                assertEquals(1, failureCalls.get())
                assertEquals(1, terminalCalls.get())
                assertEquals(3, f.delivered.size)
                packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
                assertTrue(f.storage.ring.isDrained())
                assertFalse(f.storage.ring.status().fence)
                assertNull(f.unexpected.get())
            }
        }
    }

    @Test fun optionalAcceptedDispatchFailureRemainsUnexpectedAndRejectsOnce() {
        val thread = HandlerThread("optional-dispatch-failure-test")
        val exportWorker = Executors.newSingleThreadExecutor()
        thread.start()
        val rejected = CountDownLatch(1)
        val rejectionCalls = AtomicInteger()
        val dispatchFailures = AtomicInteger()
        val terminalCalls = AtomicInteger()
        val terminal = AtomicReference<Exception>()
        val refusalCallbacks = AtomicInteger()
        val dispatchError = java.util.concurrent.RejectedExecutionException("Capture export fence was rejected")
        val work = createBufferedExportWork<Closeable>(
            started = java.util.concurrent.atomic.AtomicBoolean(), beforeAcquire = {},
            acquire = { error("Failed dispatcher executed preparation") },
            releaseUnclaimed = { error("Failed dispatcher acquired a lease") },
            onReleaseFailure = { throw it }, onEmpty = { error("Dispatch failure became empty audio") },
            onFailure = { terminal.set(it); terminalCalls.incrementAndGet(); Unit },
            export = { _, _ -> error("Failed dispatcher exported audio") },
        )
        val coordinator = CaptureIoCoordinator(Handler(thread.looper),
            onPacket = { _, _, _ -> error("No native input installed") },
            onInputFailure = { _, _ -> error("No native input installed") },
            onWriterFailure = { error("No writer packet ran") },
            onDispatchFailure = { dispatchFailures.incrementAndGet(); Unit },
            dispatchWriter = { false },
        )
        try {
            work.queuePreparation { preparation ->
                val admission = coordinator.post(pauseInput = false, rejectIfDeferredPause = true,
                    rejected = {
                        rejectionCalls.incrementAndGet()
                        work.rejectQueuedPreparation(dispatchError)
                        rejected.countDown()
                    }, work = { preparation.run() })
                assertEquals(CaptureControlMailbox.Admission.ACCEPTED, admission)
                true // Acceptance retains the async rejection owner even though dispatch failed.
            }
            assertTrue(rejected.await(5, TimeUnit.SECONDS))
            exportWorker.submit(work.task).get(5, TimeUnit.SECONDS)
            work.task.get(5, TimeUnit.SECONDS)
            assertSame(dispatchError, terminal.get())
            assertTrue(unexpectedRecordingOperationFailure(requireNotNull(terminal.get())))
            assertEquals(1, dispatchFailures.get())
            assertEquals(1, rejectionCalls.get())
            assertEquals(1, terminalCalls.get())
            assertEquals(CaptureControlMailbox.Admission.DISPATCH_FAILED, coordinator.post(
                pauseInput = false, rejectIfDeferredPause = true,
                rejected = { refusalCallbacks.incrementAndGet(); Unit },
                work = { refusalCallbacks.incrementAndGet(); Unit }))
            assertEquals(0, refusalCallbacks.get())
        } finally {
            work.task.cancel(true)
            exportWorker.shutdownNow()
            try {
                assertTrue("Export worker did not terminate", exportWorker.awaitTermination(5, TimeUnit.SECONDS))
            } finally {
                thread.quitSafely()
                thread.join(5_000)
                check(!thread.isAlive)
            }
        }
    }

    @Test fun settingsAdmissionKeepsReadingWhileOlderWriterIsBlocked() {
        val packets = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4), ByteArray(8) { (it + 5).toByte() })
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true) { f ->
            // Exercise the real Service admission and counted lifetime without opening stores.
            // Cutover/configuration behavior is covered separately; this isolates the early fence.
            val service = Robolectric.buildService(SettingsAdmissionService::class.java).get()
            fun field(name: String) = ReverbService::class.java.getDeclaredField(name).apply { isAccessible = true }
            field("audioHandler").set(service, f.writer)
            field("captureIo").set(service, f.coordinator)
            field("state").setInt(service, ReverbService.STATE_LISTENING)
            val lifetime = field("settingsRuntimeLifetime").get(service) as SettingsRuntimeLifetime
            f.source.holdSecondRead = true
            f.start()
            f.await(f.writerEntered)
            f.await(f.source.secondReadEntered)
            assertTrue(service.applyUpdatedPreferences())
            assertTrue(lifetime.isActive())
            f.source.releaseSecondRead.countDown()

            // The third packet and following native reservation must pass the accepted Settings
            // command while packet one still owns the writer. Baseline pauses after packet two.
            assertTrue("Settings suspended native reads behind an older writer with free ring capacity",
                f.source.extraReadEntered.await(2, TimeUnit.SECONDS))
            assertEquals(1L, f.releaseWriter.count)
            assertTrue(f.storage.ring.status().occupiedBytes < f.storage.budget.ringBytes)
            assertNull(f.storage.ring.status().terminal)
            f.releaseWriter.countDown()
            f.await(f.allDelivered)
            f.onWriter { assertTrue(lifetime.isActive()) }
            f.coordinator.stopInput(preserveInFlight = false)
            f.source.releaseExtraRead.countDown()
            f.onReader { Unit }
            f.awaitDrained()
            f.onWriter { assertFalse(lifetime.isActive()) }
            assertEquals(1, service.starts)
            assertSame(f.installed, f.coordinator.currentInput())
            packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
            assertEquals(packets.size, f.delivered.size)
            assertNull(f.unexpected.get())
            f.detach()
        }
    }

    @Test fun bindingDuringDeferredSettingsKeepsNativePcmFlowing() =
        exerciseOptionalAdmissionDuringDeferredSettings(DeferredOptionalEntry.BIND)

    @Test fun rebindingDuringDeferredSettingsKeepsNativePcmFlowing() =
        exerciseOptionalAdmissionDuringDeferredSettings(DeferredOptionalEntry.REBIND)

    @Test fun foregroundingDuringDeferredSettingsKeepsNativePcmFlowing() =
        exerciseOptionalAdmissionDuringDeferredSettings(DeferredOptionalEntry.FOREGROUND)

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun initialHeldSamplingDuringDeferredSettingsFailsWithoutPausingNativePcm() =
        exerciseOptionalAdmissionDuringDeferredSettings(DeferredOptionalEntry.INITIAL_HELD)

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.SilenceSampleRequest"])
    fun liveSamplingControlDuringDeferredSettingsFailsWithoutPausingNativePcm() =
        exerciseOptionalAdmissionDuringDeferredSettings(DeferredOptionalEntry.TIMED_CONVERSION)

    @Test fun commandCompletionDuringDeferredSettingsKeepsNativePcmFlowing() =
        exerciseOptionalAdmissionDuringDeferredSettings(DeferredOptionalEntry.COMMAND_COMPLETION)

    private enum class DeferredOptionalEntry { BIND, REBIND, FOREGROUND, INITIAL_HELD, TIMED_CONVERSION, COMMAND_COMPLETION }

    private fun exerciseOptionalAdmissionDuringDeferredSettings(entry: DeferredOptionalEntry) {
        val packets = listOf(byteArrayOf(11, 12), byteArrayOf(21, 22), ByteArray(8) { (31 + it).toByte() })
        val sampling = entry == DeferredOptionalEntry.INITIAL_HELD || entry == DeferredOptionalEntry.TIMED_CONVERSION
        val request = if (sampling) SilenceSampleRequest(held = true) else null
        // Main timer cleanup follows the fixture's native/writer joins on both red and green paths.
        Closeable {
            request?.cancel()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }.use {
            withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true) { f ->
                val service = Robolectric.buildService(SettingsAdmissionService::class.java).get()
                fun field(name: String) = ReverbService::class.java.getDeclaredField(name).apply { isAccessible = true }
                field("audioHandler").set(service, f.writer)
                field("captureIo").set(service, f.coordinator)
                field("state").setInt(service, ReverbService.STATE_LISTENING)
                field("durableCaptureIntentAuthorityValid").setBoolean(service, true)
                field("durableListeningIntentEnabled").setBoolean(service, true)
                field("audioRecord").set(service, f.source)
                val lifetime = field("settingsRuntimeLifetime").get(service) as SettingsRuntimeLifetime
                val continuity = field("captureContinuityGeneration").get(service) as java.util.concurrent.atomic.AtomicLong
                val command = field("listeningCommandGeneration").get(service) as java.util.concurrent.atomic.AtomicLong
                val beforeContinuity = continuity.get()
                val beforeCommand = command.get()
                val probeCallbacks = AtomicInteger()
                val commandCompletions = AtomicInteger()
                var failure: Throwable? = null
                fun record(error: Throwable) {
                    val first = failure
                    if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
                }
                fun cleanup(action: () -> Unit) { try { action() } catch (error: Throwable) { record(error) } }
                try {
                    if (entry == DeferredOptionalEntry.TIMED_CONVERSION) {
                        // Admit the real Service request before installing/holding native input.
                        // It borrows the same record; no temporary recorder or storage is opened.
                        org.robolectric.Shadows.shadowOf(org.robolectric.RuntimeEnvironment.getApplication())
                            .grantPermissions(android.Manifest.permission.RECORD_AUDIO)
                        field("configuredCaptureSnapshot").set(service, service.getConfigurationSnapshot())
                        field("captureStoresAdmitted").setBoolean(service, true)
                        field("captureStoresReady").setBoolean(service, true)
                        service.sampleSilence(requireNotNull(request))
                        f.onWriter {
                            assertSame(request, field("silenceSampleRequest").get(service))
                            assertTrue(request.running())
                        }
                        // This fixture checks real admission, not Settings disk/configuration IO.
                        field("captureStoresAdmitted").setBoolean(service, false)
                        field("captureStoresReady").setBoolean(service, false)
                    }
                    f.source.holdSecondRead = true
                    f.start()
                    f.await(f.writerEntered)
                    f.await(f.source.secondReadEntered)
                    assertSame(f.installed, f.coordinator.currentInput())
                    assertEquals(2, f.source.reads.get())
                    assertEquals(0, f.delivered.size)
                    assertTrue(service.applyUpdatedPreferences())
                    assertTrue(lifetime.isActive())
                    assertEquals(1, service.starts)
                    // FULL is checked before boundary acquisition. BUSY proves both spare mailbox
                    // capacity and a still-deferred pause without changing its PCM boundary.
                    assertEquals(CaptureControlMailbox.Admission.BUSY, f.coordinator.post(
                        pauseInput = false, rejectIfDeferredPause = true,
                        rejected = { probeCallbacks.incrementAndGet(); Unit },
                        work = { probeCallbacks.incrementAndGet(); Unit }))
                    when (entry) {
                        DeferredOptionalEntry.BIND -> service.onBind(Intent(service, ReverbService::class.java))
                        DeferredOptionalEntry.REBIND -> service.onRebind(Intent(service, ReverbService::class.java))
                        DeferredOptionalEntry.FOREGROUND -> service.setAppUiForeground(Any(), true)
                        DeferredOptionalEntry.COMMAND_COMPLETION -> {
                            // This is the exact adapter called by UI/QS command finally.
                            // Hold admission after Settings and before the old writer resumes.
                            val post = ReverbService::class.java.getDeclaredMethod(
                                "postCaptureCommandCompletion", Runnable::class.java).apply { isAccessible = true }
                            assertTrue(post.invoke(service, Runnable { commandCompletions.incrementAndGet() }) as Boolean)
                        }
                        // Held initial admission has no registration-time control wake, isolating
                        // the initial post. Conversion below isolates the already-live control post.
                        DeferredOptionalEntry.INITIAL_HELD -> service.sampleSilence(requireNotNull(request))
                        DeferredOptionalEntry.TIMED_CONVERSION -> requireNotNull(request).useTimedSample()
                    }
                    f.source.releaseSecondRead.countDown()
                    assertTrue("$entry froze native admission behind deferred Settings with free capacity",
                        f.source.extraReadEntered.await(2, TimeUnit.SECONDS))
                    assertEquals("All three PCM packets must return before the next held read", 4, f.source.reads.get())
                    assertEquals("Older writer must remain held throughout progression", 1L, f.releaseWriter.count)
                    assertEquals(0, commandCompletions.get())
                    assertEquals(0, f.delivered.size)
                    assertEquals(packets.sumOf { it.size } + f.storage.budget.maxReadBytes,
                        f.storage.ring.status().occupiedBytes)
                    assertTrue(f.storage.ring.status().occupiedBytes < f.storage.budget.ringBytes)
                    assertNull(f.storage.ring.status().terminal)
                    assertEquals(beforeContinuity, continuity.get())
                    assertEquals(beforeCommand, command.get())
                    assertEquals(ReverbService.STATE_LISTENING, field("state").getInt(service))
                    if (request != null) {
                        assertTrue("BUSY settlement must precede timeout", request.remainingTimeoutMillis() > 0L)
                        assertFalse("Live optional refusal must settle immediately", request.awaitingResult())
                        assertEquals(service.getString(R.string.silence_sample_failed), request.state.value.error)
                        assertFalse(request.state.value.cancelled)
                    }
                    f.releaseWriter.countDown()
                    f.await(f.allDelivered)
                    f.onWriter { assertTrue(lifetime.isActive()) }
                    f.coordinator.stopInput(preserveInFlight = false)
                    f.source.releaseExtraRead.countDown()
                    f.onReader { Unit }
                    f.awaitDrained()
                    f.onWriter { assertFalse(lifetime.isActive()) }
                    assertEquals(packets.size, f.delivered.size)
                    packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
                    assertEquals(0, probeCallbacks.get())
                    assertEquals(if (entry == DeferredOptionalEntry.COMMAND_COMPLETION) 1 else 0,
                        commandCompletions.get())
                    assertEquals(0, f.failures.get())
                    assertNull(f.unexpected.get())
                    f.detach()
                } catch (error: Throwable) {
                    record(error)
                } finally {
                    cleanup { field("serviceDestroying").setBoolean(service, true) }
                    cleanup { request?.cancel() }
                    cleanup { f.coordinator.stopInput(preserveInFlight = false) }
                    // Red stops at the third-read assertion: release every fixture gate before
                    // its existing close path drains accepted controls and joins both workers.
                    f.source.releaseSecondRead.countDown()
                    f.releaseWriter.countDown()
                    f.source.releaseExtraRead.countDown()
                }
                failure?.let { throw it }
            }
        }
    }


    class SettingsAdmissionService : ReverbService() {
        var starts = 0
        override fun startService(intent: Intent): ComponentName {
            check(intent.action == ACTION_SETTINGS_RUNTIME_KEEPALIVE)
            starts++
            return ComponentName(this, javaClass)
        }
    }

    @Test fun laterSnapshotRetainsItsExactPcmPrefixWhenSettingsReleasesItsPause() = exerciseSnapshotPrefix(false)

    @Test fun optionalSnapshotAcceptedAfterCutoverPreservesExactPrefix() = exerciseSnapshotPrefix(true)

    private fun exerciseSnapshotPrefix(optional: Boolean) {
        val packets = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4), ByteArray(8) { (it + 5).toByte() })
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true) { f ->
            f.source.holdSecondRead = true
            f.start()
            f.await(f.source.secondReadEntered)
            val settings = CountDownLatch(1)
            val snapshot = CountDownLatch(1)
            val order = mutableListOf<String>()
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, deferPauseUntilPrefixDrained = true,
                rejected = { error("Settings rejected") }, work = {
                    assertEquals(2, f.delivered.size)
                    assertFalse(f.storage.ring.status().reading)
                    order.add("settings")
                    f.coordinator.releaseExecutingControlPause()
                    // Safe Settings IO may run while native PCM accumulates, but the later
                    // snapshot still owns its exact prefix, not this new third packet.
                    f.await(f.source.extraReadEntered)
                    settings.countDown()
                }))
            if (optional) {
                assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                    pauseInput = false, rejected = { error("mandatory control rejected") }, work = {
                        assertEquals(2, f.delivered.size)
                        order.add("mandatory")
                    }))
            }
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = false, rejectIfDeferredPause = optional, rejected = { error("snapshot rejected") }, work = {
                    assertEquals(2, f.delivered.size)
                    order.add("snapshot")
                    snapshot.countDown()
                }))
            f.source.releaseSecondRead.countDown()
            f.onReader { Unit }
            assertEquals(2, f.source.reads.get())
            f.releaseWriter.countDown()
            f.await(settings)
            f.await(snapshot)
            f.await(f.allDelivered)
            f.coordinator.stopInput(preserveInFlight = false)
            f.source.releaseExtraRead.countDown()
            f.onReader { Unit }
            f.awaitDrained()
            assertEquals(if (optional) listOf("settings", "mandatory", "snapshot") else listOf("settings", "snapshot"), order)
            packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
            assertEquals(0, f.failures.get())
            assertNull(f.unexpected.get())
            f.detach()
        }
    }

    @Test fun optionalSnapshotBusyKeepsReadsFlowingAndAcceptedSnapshotRetainsItsPrefix() {
        val packets = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4), byteArrayOf(5, 6))
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true,
            heldReadBytes = byteArrayOf(7, 8)) { f ->
            f.source.holdSecondRead = true
            f.source.holdReadAfterExtra = true
            f.start()
            f.await(f.source.secondReadEntered)
            val settings = CountDownLatch(1)
            val snapshot = CountDownLatch(1)
            val order = mutableListOf<String>()
            val refusedCallbacks = AtomicInteger()
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, deferPauseUntilPrefixDrained = true,
                rejected = { error("Settings rejected") }, work = {
                    assertEquals(4, f.delivered.size)
                    assertTrue(f.storage.ring.isDrained())
                    order.add("settings")
                    settings.countDown()
                }))
            repeat(2) {
                assertEquals(CaptureControlMailbox.Admission.BUSY, f.coordinator.post(
                    pauseInput = false, rejectIfDeferredPause = true,
                    rejected = { refusedCallbacks.incrementAndGet(); Unit },
                    work = { refusedCallbacks.incrementAndGet(); Unit }))
            }
            f.source.releaseSecondRead.countDown()
            f.await(f.source.extraReadEntered)
            assertEquals(4, f.source.reads.get())
            assertEquals(1L, f.releaseWriter.count)
            assertTrue(f.storage.ring.status().occupiedBytes < f.storage.budget.ringBytes)
            assertNull(f.storage.ring.status().terminal)

            // A mandatory control still freezes Settings. An optional observation is now
            // safe to admit: it cannot introduce a pause or expand this fourth-read prefix.
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = false, rejected = { error("Mandatory control rejected") }, work = {
                    assertEquals(4, f.delivered.size)
                    order.add("mandatory")
                }))
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = false, rejectIfDeferredPause = true,
                rejected = { error("Snapshot rejected") }, work = {
                    assertEquals(4, f.delivered.size)
                    order.add("snapshot")
                    snapshot.countDown()
                }))
            f.releaseWriter.countDown()
            f.source.releaseExtraRead.countDown()
            f.await(settings)
            f.await(snapshot)
            f.await(f.source.readAfterExtraEntered)
            f.onWriter {
                assertEquals(listOf("settings", "mandatory", "snapshot"), order)
                val expected = packets + listOf(byteArrayOf(7, 8))
                assertEquals(expected.size, f.delivered.size)
                expected.indices.forEach { assertArrayEquals(expected[it], f.delivered[it]) }
                assertEquals(5, f.source.reads.get())
                assertEquals(0, refusedCallbacks.get())
                assertFalse(f.storage.ring.status().fence)
                assertNull(f.storage.ring.status().terminal)
            }
            f.coordinator.stopInput(preserveInFlight = false)
            f.source.releaseReadAfterExtra.countDown()
            f.onReader { Unit }
            f.awaitDrained()
            f.onWriter {
                assertEquals(4, f.delivered.size)
                assertEquals(0, refusedCallbacks.get())
                assertEquals(0, f.failures.get())
                assertNull(f.unexpected.get())
                assertFalse(f.storage.ring.status().fence)
            }
            f.detach()
        }
    }

    @Test fun fullMailboxRefusalDoesNotFreezeDeferredSettingsOrLeakItsPause() {
        val packets = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4), ByteArray(8) { (it + 5).toByte() })
        val heldBytes = byteArrayOf(13, 14)
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true,
            heldReadBytes = heldBytes) { f ->
            f.source.holdSecondRead = true
            f.source.holdReadAfterExtra = true
            f.start()
            f.await(f.writerEntered)
            f.await(f.source.secondReadEntered)
            val olderControls = CountDownLatch(63)
            val settings = CountDownLatch(1)
            val snapshot = CountDownLatch(1)
            val refusedWork = AtomicInteger()
            val refusedRejections = AtomicInteger()
            val order = mutableListOf<String>()
            repeat(63) { index ->
                assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                    pauseInput = false, rejected = { error("Older control $index rejected") }, work = {
                        assertEquals(2, f.delivered.size)
                        order.add("control:$index")
                        olderControls.countDown()
                    }))
            }
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, deferPauseUntilPrefixDrained = true,
                rejected = { error("Settings rejected") }, work = {
                    assertEquals(4, f.delivered.size)
                    assertTrue(f.storage.ring.isDrained())
                    order.add("settings")
                    settings.countDown()
                }))

            // Only the real mailbox is full: the PCM ring still has ample space. Refusal
            // must not reserve a fence, which would freeze the preceding deferred Settings.
            assertEquals(CaptureControlMailbox.Admission.FULL, f.coordinator.post(
                pauseInput = false, rejected = { refusedRejections.incrementAndGet(); Unit },
                work = { refusedWork.incrementAndGet(); Unit }))
            f.source.releaseSecondRead.countDown()
            f.await(f.source.extraReadEntered)
            assertEquals(4, f.source.reads.get())
            assertEquals(1L, f.releaseWriter.count)
            assertEquals(63L, olderControls.count)
            assertEquals(1L, settings.count)
            assertTrue(f.storage.ring.status().occupiedBytes < f.storage.budget.ringBytes)
            assertNull(f.storage.ring.status().terminal)

            f.releaseWriter.countDown()
            f.await(olderControls)
            // Now a slot is free. This accepted later control must retain the fourth
            // read in its prefix, unlike the refused attempt which owned no boundary.
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = false, rejected = { error("Snapshot rejected") }, work = {
                    assertEquals(4, f.delivered.size)
                    order.add("snapshot")
                    snapshot.countDown()
                }))
            f.source.releaseExtraRead.countDown()
            f.await(settings)
            f.await(snapshot)
            // Keep the next native return gated: observing its entry proves the Settings
            // pause was released without manufacturing another PCM packet or exhaustion.
            f.await(f.source.readAfterExtraEntered)
            f.onWriter {
                assertEquals((0 until 63).map { "control:$it" } + listOf("settings", "snapshot"), order)
                val expected = packets + listOf(heldBytes)
                assertEquals(expected.size, f.delivered.size)
                expected.indices.forEach { assertArrayEquals(expected[it], f.delivered[it]) }
                assertEquals(5, f.source.reads.get())
                assertTrue(f.storage.ring.status().reading)
                assertFalse(f.storage.ring.status().fence)
                assertNull(f.storage.ring.status().terminal)
                assertEquals(0, refusedWork.get())
                assertEquals(0, refusedRejections.get())
            }
            f.coordinator.stopInput(preserveInFlight = false)
            f.source.releaseReadAfterExtra.countDown()
            f.onReader { Unit }
            f.awaitDrained()
            f.onWriter {
                assertEquals(4, f.delivered.size) // Stop discards only the fifth, still-held read.
                assertTrue(f.storage.ring.isDrained())
                assertFalse(f.storage.ring.status().fence)
                assertEquals(0, f.failures.get())
                assertEquals(0, f.writerFailures.get())
                assertNull(f.unexpected.get())
            }
            f.detach()
        }
    }

    @Test fun fullOptionalMailboxStillAdmitsEmergencyStopAndPreservesCompletedPcm() {
        val packets = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4), byteArrayOf(5, 6))
        val discarded = byteArrayOf(99, 98)
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true,
            heldReadBytes = discarded) { f ->
            f.source.holdSecondRead = true
            f.start()
            f.await(f.source.secondReadEntered)
            val order = mutableListOf<String>()
            val refusedCallbacks = AtomicInteger()
            val stopped = CountDownLatch(1)
            val settings = CountDownLatch(1)
            repeat(63) { index ->
                assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                    pauseInput = false, allowTerminal = true,
                    rejected = { error("Accepted control $index rejected") }, work = {
                        order.add("control:$index")
                    }))
            }
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, deferPauseUntilPrefixDrained = true, allowTerminal = true,
                rejected = { error("Settings rejected") }, work = {
                    order.add("settings")
                    settings.countDown()
                }))
            // Capacity refusal wins even with a deferred Settings pause present. It must
            // not freeze that pause: native reads continue while the writer stays gated.
            assertEquals(CaptureControlMailbox.Admission.FULL, f.coordinator.post(
                pauseInput = false, rejectIfDeferredPause = true,
                rejected = { refusedCallbacks.incrementAndGet(); Unit },
                work = { refusedCallbacks.incrementAndGet(); Unit }))
            f.source.releaseSecondRead.countDown()
            f.await(f.source.extraReadEntered)
            assertEquals(4, f.source.reads.get())
            assertEquals(1L, f.releaseWriter.count)
            assertTrue(f.storage.ring.status().occupiedBytes < f.storage.budget.ringBytes)
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, allowTerminal = true, emergency = true,
                stop = CaptureIoCoordinator.StopFence(f.installed, onlyIfReading = false),
                rejected = { error("Reserved emergency Stop rejected") }, work = {
                    order.add("stop")
                    f.coordinator.stopInput(preserveInFlight = false)
                    stopped.countDown()
                }))
            f.releaseWriter.countDown()
            f.await(stopped)
            assertTrue("Native read acknowledged before the test released it", f.storage.ring.status().reading)
            assertEquals(1L, settings.count)
            f.source.releaseExtraRead.countDown()
            f.await(settings)
            f.awaitDrained()
            f.detach()
            assertEquals((0 until 63).map { "control:$it" } + listOf("stop", "settings"), order)
            // Independent source bytes, not coordinator sequence bookkeeping, define the
            // oracle: all three completed packets survive and the held fourth never does.
            assertEquals(packets.size, f.delivered.size)
            packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
            assertEquals(4, f.source.reads.get())
            assertEquals(0, refusedCallbacks.get())
            assertEquals(0, f.failures.get())
            assertEquals(0, f.writerFailures.get())
            assertNull(f.unexpected.get())
            assertTrue(f.storage.ring.isDrained())
            assertFalse(f.storage.ring.status().fence)
        }
    }

    @Test fun deferredSettingsThenSnapshotAllowsExactStopToRevokeHeldNativeReturn() {
        val packets = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4), byteArrayOf(5, 6))
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true,
            heldReadBytes = byteArrayOf(99, 98)) { f ->
            f.source.holdSecondRead = true
            f.start()
            f.await(f.source.secondReadEntered)
            val order = mutableListOf<String>()
            val stopped = CountDownLatch(1)
            val snapshot = CountDownLatch(1)
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, deferPauseUntilPrefixDrained = true, allowTerminal = true,
                rejected = { error("Settings rejected") }, work = {
                    assertTrue(f.storage.ring.isDrained())
                    assertEquals(3, f.delivered.size)
                    order.add("settings")
                }))
            f.source.releaseSecondRead.countDown()
            f.await(f.source.extraReadEntered)
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = false, allowTerminal = true,
                rejected = { error("snapshot rejected") }, work = {
                    order.add("snapshot")
                    snapshot.countDown()
                }))
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, allowTerminal = true,
                stop = CaptureIoCoordinator.StopFence(f.installed, onlyIfReading = false),
                rejected = { error("Stop rejected") }, work = {
                    order.add("stop")
                    f.coordinator.stopInput(preserveInFlight = false)
                    stopped.countDown()
                }))
            f.releaseWriter.countDown()
            f.await(stopped)
            assertTrue(f.storage.ring.status().reading)
            assertEquals(1L, snapshot.count)
            f.source.releaseExtraRead.countDown()
            f.await(snapshot)
            f.awaitDrained()
            assertEquals(listOf("stop", "settings", "snapshot"), order)
            assertEquals(3, f.delivered.size)
            packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
            assertEquals(0, f.failures.get())
            assertNull(f.unexpected.get())
            f.detach()
        }
    }

    @Test fun deferredSettingsBacklogExhaustionIsExplicitAndRejectsOnceAfterAcceptedPcm() {
        val packets = List(5) { n -> ByteArray(8) { (n * 8 + it).toByte() } }
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets) { f ->
            f.source.holdSecondRead = true
            f.start()
            f.await(f.source.secondReadEntered)
            val rejected = CountDownLatch(1)
            val rejections = AtomicInteger()
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, deferPauseUntilPrefixDrained = true,
                rejected = {
                    assertTrue(f.storage.ring.isDrained())
                    assertEquals(5, f.delivered.size)
                    rejections.incrementAndGet()
                    rejected.countDown()
                }, work = { error("Poisoned settings unexpectedly ran") }))
            f.source.releaseSecondRead.countDown()
            f.await(f.exhausted)
            assertEquals(CapturePcmRing.Terminal.EXHAUSTED, f.storage.ring.status().terminal)
            assertEquals(0, f.failures.get())
            f.releaseWriter.countDown()
            f.await(rejected)
            f.await(f.failureDelivered)
            f.onWriter { Unit }
            assertEquals(1, rejections.get())
            assertEquals(1, f.failures.get())
            packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
            assertNull(f.unexpected.get())
            f.detach()
        }
    }

    @Test fun deferredSettingsOnRetiredInputRunsBeforeReplacementAdmitsItsFirstRead() {
        withFixture(CapturePcmBudget(2, 8, 32, 8), listOf(byteArrayOf(1, 2)), holdNextRead = true) { f ->
            val settings = CountDownLatch(1)
            val old = f.onWriter {
                val previous = f.coordinator.install(f.source, 0, 1, CaptureIoCoordinator.Storage(f.storage.budget),
                    admit = { error("Old input must remain idle") }, mayComplete = { false },
                    captureClockRequested = { false })
                assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                    pauseInput = true, rejected = { error("replacement rejected") }, work = {
                        check(f.coordinator.detach(f.source))
                        f.installAndResume()
                    }))
                assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                    pauseInput = true, deferPauseUntilPrefixDrained = true,
                    rejected = { error("Settings rejected") }, work = {
                        assertSame(f.installed, f.coordinator.currentInput())
                        assertEquals(0, f.source.reads.get())
                        assertTrue(previous.storage.ring.isDrained())
                        assertFalse(previous.storage.ring.status().fence)
                        settings.countDown()
                    }))
                previous
            }
            f.releaseWriter.countDown()
            f.await(settings)
            f.await(f.source.extraReadEntered)
            f.await(f.allDelivered)
            old.thread.join(5_000)
            assertFalse(old.thread.isAlive)
            f.coordinator.stopInput(preserveInFlight = false)
            f.source.releaseExtraRead.countDown()
            f.onReader { Unit }
            f.awaitDrained()
            assertArrayEquals(byteArrayOf(1, 2), f.delivered.single())
            assertNull(f.unexpected.get())
            f.detach()
        }
    }

    @Test fun byteCapacityExhaustionDrainsAcceptedPacketsBeforeFailure() {
        exerciseExhaustion(CapturePcmBudget(2, 8, 32, 8), listOf(
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), byteArrayOf(11, 12, 13, 14, 15, 16, 17, 18),
            byteArrayOf(21, 22, 23, 24, 25, 26, 27, 28), byteArrayOf(31, 32, 33, 34, 35, 36, 37, 38),
            byteArrayOf(41, 42, 43, 44, 45, 46, 47, 48),
        ), expectedBytes = 32, expectedPackets = 4)
    }

    @Test fun shortReadsExhaustDescriptorsEvenWhenByteCapacityRemains() {
        exerciseExhaustion(CapturePcmBudget(2, 8, 32, 2), listOf(
            byteArrayOf(1, 2), byteArrayOf(3, 4), byteArrayOf(5, 6),
        ), expectedBytes = 4, expectedPackets = 2)
    }

    private fun exerciseExhaustion(budget: CapturePcmBudget, packets: List<ByteArray>,
        expectedBytes: Int, expectedPackets: Int) {
        withFixture(budget, packets) { f ->
            f.start()
            f.await(f.writerEntered)
            f.await(f.exhausted)
            val status = f.storage.ring.status()
            assertEquals(CapturePcmRing.Terminal.EXHAUSTED, status.terminal)
            assertEquals(expectedBytes + packets.first().size, status.occupiedBytes)
            assertEquals(expectedPackets + 1, status.occupiedPackets)
            assertEquals(packets.size, f.source.reads.get())
            assertEquals(0, f.failures.get())
            f.releaseWriter.countDown()
            f.await(f.failureDelivered)
            f.onWriter { Unit }
            assertEquals(1, f.failures.get())
            assertEquals(packets.size, f.deliveredAtFailure.get())
            assertTrue(f.inputFailure.get() is IOException)
            val message = requireNotNull(f.inputFailure.get()?.message)
            assertTrue(message, "$expectedBytes/${budget.ringBytes} ring bytes" in message)
            assertTrue(message, "$expectedPackets/${budget.packetCount} packet slots" in message)
            assertNull(f.unexpected.get())
            assertEquals(packets.size, f.delivered.size)
            packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
            assertTrue(f.storage.ring.isDrained())
            assertEquals(packets.size, f.source.reads.get())
            f.detach()
            assertEquals(packets.size, f.source.reads.get())
            assertEquals(1, f.failures.get())
            assertEquals(packets.size, f.delivered.size)
        }
    }

    @Test fun underBudgetWriterStallResumesWithoutFailureOrLostPcm() {
        val packets = List(4) { packet -> ByteArray(8) { (packet * 8 + it).toByte() } }
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true) { f ->
            f.start()
            f.await(f.writerEntered)
            f.await(f.source.extraReadEntered)
            assertNull(f.storage.ring.status().terminal)
            f.releaseWriter.countDown()
            f.await(f.allDelivered)
            f.coordinator.stopInput(preserveInFlight = false)
            f.source.releaseExtraRead.countDown()
            f.onReader { Unit }
            f.awaitDrained()
            assertNull(f.inputFailure.get())
            assertNull(f.unexpected.get())
            assertEquals(0, f.failures.get())
            assertEquals(packets.size, f.delivered.size)
            packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
            f.detach()
            assertEquals(packets.size + 1, f.source.reads.get())
            assertEquals(0, f.failures.get())
            assertEquals(packets.size, f.delivered.size)
        }
    }

    @Test fun pausedNativeReturnDoesNotRetryAdmissionAndFenceCompletionResumesReader() {
        val packets = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4))
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true) { f ->
            f.source.holdSecondRead = true
            f.start()
            f.await(f.writerEntered)
            f.await(f.source.secondReadEntered)
            val admissionsAtControl = AtomicInteger(-1)
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, rejected = { f.unexpected.compareAndSet(null, AssertionError("Healthy pause rejected")) },
                work = { admissionsAtControl.set(f.readAdmissions.get()) }))

            f.source.releaseSecondRead.countDown()
            // A continuation posted by native return may sit behind the first marker.
            // The second marker observes that continuation without a timing-based sleep.
            repeat(2) { f.onReader { Unit } }
            assertEquals("A paused ring must not retry admission after native return", 2, f.readAdmissions.get())
            assertFalse(f.storage.ring.status().reading)

            f.releaseWriter.countDown()
            f.await(f.source.extraReadEntered)
            f.onWriter { Unit }
            assertEquals("Draining paused packets must not schedule reader retries", 2, admissionsAtControl.get())
            assertEquals("Fence completion must resume the next real read", 3, f.readAdmissions.get())
            assertEquals(3, f.source.reads.get())
            assertEquals(2, f.delivered.size)
            packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
            assertNull(f.unexpected.get())

            f.coordinator.stopInput(preserveInFlight = false)
            f.source.releaseExtraRead.countDown()
            f.onReader { Unit }
            f.awaitDrained()
            f.detach()
        }
    }

    @Test fun emptyBlockingReadDoesNotDispatchWriterUnlessItUnblocksAControl() {
        for (fenced in listOf(false, true)) {
            withFixture(CapturePcmBudget(2, 8, 32, 8), emptyList(), holdNextRead = true) { f ->
                f.start()
                f.await(f.source.extraReadEntered)
                if (fenced) {
                    val settled = CountDownLatch(1)
                    assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                        pauseInput = true, rejected = { error("fence rejected") },
                        work = { f.coordinator.stopInput(false); settled.countDown() }))
                    f.onWriter { Unit }
                    assertEquals(1L, settled.count)
                    f.source.releaseExtraRead.countDown()
                    f.await(settled)
                } else {
                    // Enqueue before the ACK can post a delayed retry. The reader itself
                    // stops the input before returning to the queue, even on assertion failure.
                    val checkIdle = FutureTask(Callable {
                        try {
                            assertEquals(0, f.writerDispatches.get())
                            assertTrue(f.storage.ring.readPosted())
                        } finally {
                            f.coordinator.stopInput(false)
                        }
                    })
                    assertTrue(f.installed.handler.post(checkIdle))
                    f.source.releaseExtraRead.countDown()
                    checkIdle.get(5, TimeUnit.SECONDS)
                }
                f.awaitDrained()
                assertTrue(f.delivered.isEmpty())
                assertNull(f.unexpected.get())
                f.detach()
            }
        }
    }

    @Test fun drainedPacketDoesNotPostAnEmptyWriterTurnWhileNextReadBlocks() {
        val packet = byteArrayOf(1, 2)
        withFixture(CapturePcmBudget(2, 8, 32, 8), listOf(packet), holdNextRead = true) { f ->
            f.start()
            f.await(f.writerEntered)
            f.await(f.source.extraReadEntered)
            f.releaseWriter.countDown()
            f.onWriter { Unit }

            assertEquals(1, f.writerDispatches.get())
            assertTrue(f.storage.ring.status().reading)
            assertArrayEquals(packet, f.delivered.single())
            assertNull(f.unexpected.get())

            f.coordinator.stopInput(preserveInFlight = false)
            f.source.releaseExtraRead.countDown()
            f.onReader { Unit }
            f.awaitDrained()
            f.detach()
        }
    }

    @Test fun queuedBacklogAndFinalFailureDrainWithoutAnotherReaderWake() {
        val packets = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4), byteArrayOf(5, 6))
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true) { f ->
            f.source.heldReadStatus = AudioRecord.ERROR_DEAD_OBJECT
            f.start()
            f.await(f.writerEntered)
            f.await(f.source.extraReadEntered)
            val readerParked = CountDownLatch(1)
            val releaseReader = CountDownLatch(1)
            try {
                // The failed read can wake the writer once. Park the reader after it returns
                // so it cannot provide another wake when the writer kicks it after a packet.
                assertTrue(f.installed.handler.post {
                    readerParked.countDown()
                    check(releaseReader.await(10, TimeUnit.SECONDS)) { "reader release timed out" }
                })
                f.source.releaseExtraRead.countDown()
                f.await(readerParked)
                assertEquals(0, f.failures.get())
                f.releaseWriter.countDown()
                f.await(f.failureDelivered)
                f.onWriter { Unit }

                assertEquals(1, f.failures.get())
                assertEquals(packets.size, f.deliveredAtFailure.get())
                assertEquals(packets.size + 1, f.writerDispatches.get())
                assertEquals(AudioRecord.ERROR_DEAD_OBJECT, (f.inputFailure.get() as NativeReadFailure).status)
                assertTrue(f.storage.ring.isDrained())
                assertEquals(packets.size, f.delivered.size)
                packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
                assertNull(f.unexpected.get())
            } finally {
                releaseReader.countDown()
            }
            f.detach()
        }
    }

    @Test fun staleExactStopSettlesWithoutWaitingForReplacementRead() {
        val prefix = byteArrayOf(1, 2)
        val inFlight = byteArrayOf(3, 4)
        withFixture(CapturePcmBudget(2, 8, 32, 8), listOf(prefix), holdNextRead = true,
            heldReadBytes = inFlight) { f ->
            val stop = f.onWriter {
                val old = f.coordinator.install(f.source, 0, 1, CaptureIoCoordinator.Storage(f.storage.budget),
                    admit = { error("The retired input must have no read") },
                    mayComplete = { false }, captureClockRequested = { false })
                CaptureIoCoordinator.StopFence(old, onlyIfReading = false).also {
                    check(f.coordinator.detach(f.source))
                }
            }
            stop.input.thread.join(5_000)
            assertFalse(stop.input.thread.isAlive)
            f.releaseWriter.countDown()
            f.start()
            f.await(f.source.extraReadEntered)
            val settled = CountDownLatch(1)
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, stop = stop, rejected = { error("Stale Stop ticket was rejected at dispatch") },
                work = { settled.countDown() },
            ))
            f.await(settled)
            f.onWriter { Unit }
            assertSame(f.installed, f.coordinator.currentInput())
            assertTrue(f.storage.ring.status().reading)
            assertFalse(f.storage.ring.status().fence)
            assertNull(f.storage.ring.status().terminal)

            val drained = CountDownLatch(1)
            assertEquals(CaptureControlMailbox.Admission.ACCEPTED, f.coordinator.post(
                pauseInput = true, rejected = { error("Replacement fence was rejected") },
                work = { f.coordinator.stopInput(preserveInFlight = false); drained.countDown() },
            ))
            f.source.releaseExtraRead.countDown()
            f.await(drained)
            f.detach()
            assertEquals(2, f.delivered.size)
            assertArrayEquals(prefix, f.delivered.first())
            assertArrayEquals(inFlight, f.delivered.last())
        }
    }

    @Test fun nativeReadErrorAcknowledgesLeaseAndDrainsOnlyCompletedPacketsBeforeFailure() {
        val packets = listOf(byteArrayOf(1, 2), byteArrayOf(3, 4, 5, 6), byteArrayOf(7, 8))
        withFixture(CapturePcmBudget(2, 8, 32, 8), packets, holdNextRead = true,
            heldReadBytes = byteArrayOf(99, 98)) { f ->
            f.source.heldReadStatus = AudioRecord.ERROR_DEAD_OBJECT
            f.start()
            f.await(f.writerEntered)
            f.await(f.source.extraReadEntered)
            assertTrue(f.storage.ring.status().reading)
            f.source.releaseExtraRead.countDown()
            f.onReader { Unit }
            val status = f.storage.ring.status()
            assertEquals(CapturePcmRing.Terminal.INPUT_FAILURE, status.terminal)
            assertFalse(status.reading)
            assertEquals(packets.size, status.occupiedPackets)
            assertEquals(0, f.failures.get())
            f.releaseWriter.countDown()
            f.await(f.failureDelivered)
            f.detach()
            assertTrue(f.storage.ring.isDrained())
            assertEquals(packets.size, f.deliveredAtFailure.get())
            assertEquals(packets.size, f.delivered.size)
            packets.indices.forEach { assertArrayEquals(packets[it], f.delivered[it]) }
            assertEquals(packets.size + 1, f.source.reads.get())
            assertEquals(1, f.failures.get())
            assertEquals(AudioRecord.ERROR_DEAD_OBJECT, (f.inputFailure.get() as NativeReadFailure).status)
            assertNull(f.unexpected.get())
        }
    }

    @Test fun writerFailureRevokesQueuedAndInflightPcmWithoutReusingReadOwner() {
        val deliveredPrefix = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val queued = byteArrayOf(11, 12, 13, 14, 15, 16, 17, 18)
        val inflight = byteArrayOf(21, 22, 23, 24, 25, 26, 27, 28)
        val injected = IOException("injected sink failure")
        withFixture(CapturePcmBudget(2, 8, 32, 8), listOf(deliveredPrefix, queued),
            holdNextRead = true, writerFailure = injected, heldReadBytes = inflight) { f ->
            f.start()
            f.await(f.writerEntered)
            f.await(f.source.extraReadEntered)
            assertTrue(f.storage.ring.status().reading)
            assertEquals(3, f.source.reads.get())
            f.releaseWriter.countDown()
            f.await(f.writerFailureDelivered)
            assertSame(injected, f.unexpected.get())
            assertEquals(1, f.writerFailures.get())
            assertEquals(CapturePcmRing.Terminal.WRITER_FAILURE, f.storage.ring.status().terminal)
            assertTrue(f.storage.ring.status().reading)
            assertEquals(1, f.delivered.size)
            assertArrayEquals(deliveredPrefix, f.delivered.single())
            f.source.releaseExtraRead.countDown()
            f.onReader { Unit }
            f.awaitDrained()
            assertTrue(f.storage.ring.isDrained())
            assertEquals(1, f.writerFailures.get())
            assertEquals(0, f.failures.get())
            assertEquals(3, f.source.reads.get())
            assertEquals(1, f.delivered.size)
            assertArrayEquals(deliveredPrefix, f.delivered.single())
            f.detach()
            assertEquals(1, f.writerFailures.get())
            assertEquals(3, f.source.reads.get())
            assertEquals(0, f.failures.get())
            assertEquals(1, f.delivered.size)
            assertArrayEquals(deliveredPrefix, f.delivered.single())
        }
    }

    private fun withFixture(budget: CapturePcmBudget, packets: List<ByteArray>, holdNextRead: Boolean = false,
        writerFailure: IOException? = null, heldReadBytes: ByteArray = byteArrayOf(),
        block: (Fixture) -> Unit) {
        val thread = HandlerThread("backlog-test-writer")
        var fixture: Fixture? = null
        Closeable {
            thread.quitSafely()
            thread.join(5000)
            check(!thread.isAlive) { "writer thread did not terminate" }
            fixture?.cleanupAfterWriterTermination()
        }.use {
            thread.start()
            val created = Fixture(thread, budget, packets, holdNextRead, writerFailure, heldReadBytes)
            fixture = created
            created.use(block)
        }
    }

    private class Fixture(writerThread: HandlerThread, budget: CapturePcmBudget, packets: List<ByteArray>, holdNextRead: Boolean,
        writerFailure: IOException?, heldReadBytes: ByteArray) : Closeable {
        val storage = CaptureIoCoordinator.Storage(budget)
        val writer = Handler(writerThread.looper)
        val writerEntered = CountDownLatch(1)
        val source = Source(packets, holdNextRead, heldReadBytes, writerEntered)
        val releaseWriter = CountDownLatch(1)
        val exhausted = CountDownLatch(1)
        val failureDelivered = CountDownLatch(1)
        val writerFailureDelivered = CountDownLatch(1)
        val allDelivered = CountDownLatch(packets.size)
        val delivered = mutableListOf<ByteArray>()
        val failures = AtomicInteger()
        val writerFailures = AtomicInteger()
        val writerDispatches = AtomicInteger()
        val readAdmissions = AtomicInteger()
        val deliveredAtFailure = AtomicInteger(-1)
        val inputFailure = AtomicReference<Throwable>()
        val unexpected = AtomicReference<Throwable>()
        var beforeFirstPacketCompletes: (() -> Unit)? = null
        private val identity = CaptureReadIdentity(1, 2, 3, 0, 8_000, 1, 2, 2, 0)
        lateinit var installed: CaptureIoCoordinator.Input
        private var detached = false
        val coordinator = CaptureIoCoordinator(writer,
            onPacket = { _, packet, bytes ->
                if (delivered.isEmpty()) {
                    writerEntered.countDown()
                    check(releaseWriter.await(5, TimeUnit.SECONDS)) { "writer release timed out" }
                    beforeFirstPacketCompletes?.invoke()
                }
                delivered.add(bytes.copyOf(packet.byteCount))
                allDelivered.countDown()
                if (writerFailure != null) throw writerFailure
            },
            onInputFailure = { _, error -> deliveredAtFailure.set(delivered.size); inputFailure.set(error); failures.incrementAndGet(); failureDelivered.countDown() },
            onWriterFailure = { unexpected.compareAndSet(null, it); writerFailures.incrementAndGet(); writerFailureDelivered.countDown() },
            onDispatchFailure = { unexpected.compareAndSet(null, it) },
            dispatchWriter = { work ->
                writerDispatches.incrementAndGet()
                writer.post(work)
            },
        )
        fun start() = onWriter { installAndResume() }
        fun installAndResume() {
            installed = coordinator.install(source, 1, 2, storage,
                admit = { ring ->
                    readAdmissions.incrementAndGet()
                    ring.reserve(identity, storage.budget.maxReadBytes).also {
                    if (it == null && ring.status().terminal == CapturePcmRing.Terminal.EXHAUSTED) exhausted.countDown()
                } }, mayComplete = { true }, captureClockRequested = { false })
            coordinator.resumeInput()
        }
        fun detach() {
            onWriter { check(coordinator.detach(source)) }
            installed.thread.join(5000)
            check(!installed.thread.isAlive) { "reader thread did not terminate" }
            detached = true
        }
        fun detachOnWriter() {
            check(android.os.Looper.myLooper() == writer.looper)
            check(coordinator.detach(source))
            detached = true
        }
        fun awaitDrained() {
            val completed = CountDownLatch(1)
            val rejected = AtomicReference<Throwable>()
            val admitted = coordinator.post(pauseInput = true, allowTerminal = true,
                rejected = { rejected.set(AssertionError("drain fence rejected")); completed.countDown() },
                work = { completed.countDown() })
            check(admitted == CaptureControlMailbox.Admission.ACCEPTED) { "drain fence not admitted: $admitted" }
            await(completed)
            rejected.get()?.let { throw it }
            check(storage.ring.isDrained()) { "drain fence left owned packets" }
        }
        fun <T> onWriter(block: () -> T): T = onHandler(writer, block)
        fun <T> onReader(block: () -> T): T = onHandler(installed.handler, block)
        fun await(latch: CountDownLatch) { assertTrue("timed out waiting for coordinator", latch.await(5, TimeUnit.SECONDS)) }
        fun cleanupAfterWriterTermination() {
            val owner = coordinator.currentInput() ?: (if (::installed.isInitialized) installed else null) ?: return
            if (!owner.thread.isAlive) return
            releaseWriter.countDown()
            source.releaseExtraRead.countDown()
            source.releaseReadAfterExtra.countDown()
            var failure: Throwable? = null
            fun attempt(work: () -> Unit) {
                try { work() } catch (error: Throwable) {
                    if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
                }
            }
            var acknowledged = false
            attempt { coordinator.stopInput(preserveInFlight = false) }
            attempt { onHandler(owner.handler) { Unit }; acknowledged = true }
            val drained = storage.ring.isDrained()
            if (acknowledged) attempt { owner.thread.quitSafely() }
            attempt {
                owner.thread.join(5000)
                check(!owner.thread.isAlive) { "reader thread did not terminate after writer" }
            }
            attempt { check(drained) { "writer stopped with retained packet ownership" } }
            failure?.let { throw it }
        }
        override fun close() {
            source.releaseSecondRead.countDown()
            releaseWriter.countDown()
            source.releaseExtraRead.countDown()
            source.releaseReadAfterExtra.countDown()
            var failure: Throwable? = null
            fun attempt(work: () -> Unit) {
                try { work() } catch (error: Throwable) {
                    if (failure == null) failure = error else if (failure !== error) failure!!.addSuppressed(error)
                }
            }
            var owner = coordinator.currentInput() ?: if (::installed.isInitialized) installed else null
            if (writer.looper.thread.isAlive) attempt { onWriter { owner = coordinator.currentInput() ?: owner } }
            val cleanupOwner = coordinator.currentInput() ?: owner
            if (cleanupOwner != null && !detached) {
                attempt { coordinator.stopInput(preserveInFlight = false) }
                if (coordinator.currentInput() === cleanupOwner) {
                    attempt { onHandler(cleanupOwner.handler) { Unit } }
                    attempt { awaitDrained() }
                    if (storage.ring.isDrained()) attempt { onWriter { check(coordinator.detach(source)) } }
                    else attempt { error("reader or packet ownership remains uncertain") }
                }
                attempt {
                    cleanupOwner.thread.join(5000)
                    check(!cleanupOwner.thread.isAlive) { "reader thread did not terminate" }
                }
            }
            failure?.let { throw it }
        }
        private fun <T> onHandler(handler: Handler, block: () -> T): T {
            val task = FutureTask(Callable { block() })
            check(handler.post(task)) { "handler rejected test task" }
            return task.get(5, TimeUnit.SECONDS)
        }
    }

    private class Source(private val packets: List<ByteArray>, private val holdNextRead: Boolean,
        private val heldReadBytes: ByteArray, private val writerEntered: CountDownLatch) : CaptureAudioInput {
        var heldReadStatus: Int? = null
        var holdSecondRead = false
        var holdReadAfterExtra = false
        val secondReadEntered = CountDownLatch(1)
        val releaseSecondRead = CountDownLatch(1)
        val reads = AtomicInteger()
        val extraReadEntered = CountDownLatch(1)
        val releaseExtraRead = CountDownLatch(1)
        val readAfterExtraEntered = CountDownLatch(1)
        val releaseReadAfterExtra = CountDownLatch(1)
        override val state = 1
        override val recordingState = 1
        override fun startRecording() = Unit
        override fun stop() = Unit
        override fun release() = Unit
        override fun read(buffer: ByteBuffer, sizeInBytes: Int, readMode: Int): Int {
            val index = reads.getAndIncrement()
            if (index == 1) {
                check(writerEntered.await(5, TimeUnit.SECONDS)) { "writer did not take first packet" }
                secondReadEntered.countDown()
                if (holdSecondRead) check(releaseSecondRead.await(5, TimeUnit.SECONDS)) { "second read release timed out" }
            }
            if (index < packets.size) return packets[index].also { buffer.put(it) }.size
            check(holdNextRead) { "unexpected read after accepted packets" }
            extraReadEntered.countDown()
            check(releaseExtraRead.await(5, TimeUnit.SECONDS)) { "input release timed out" }
            if (holdReadAfterExtra && index > packets.size) {
                readAfterExtraEntered.countDown()
                check(releaseReadAfterExtra.await(5, TimeUnit.SECONDS)) { "following read release timed out" }
            }
            check(heldReadBytes.size <= sizeInBytes) { "held read exceeds requested capacity" }
            buffer.put(heldReadBytes)
            return heldReadStatus ?: heldReadBytes.size
        }
    }
}
