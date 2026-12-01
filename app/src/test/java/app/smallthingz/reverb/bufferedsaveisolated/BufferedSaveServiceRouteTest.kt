package app.smallthingz.reverb.bufferedsaveisolated

import android.app.Application
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.HandlerThread
import app.smallthingz.reverb.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowService
import org.robolectric.util.ReflectionHelpers.ClassParameter

/** Public Save -> real capture mailbox -> real lease -> durable PCM admission.
 * Dependencies are installed on an attached, stopped Service; onCreate/onDestroy and
 * microphone capture remain ActualServiceLifecycleTest's responsibility. The only
 * intercepted production method delegates to its original body after the race gate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, BufferedSaveRouteShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.bufferedsaveisolated"])
@LooperMode(LooperMode.Mode.PAUSED)
class BufferedSaveServiceRouteTest {
    @Test
    fun failedRemovalBarrierRetainsCachedProofsUntilMissingFileRetry() =
        exerciseFailedBatchRetirement(removeBeforeRelease = false)

    @Test
    fun recoveredMissingBatchBarrierFailureRetainsCachedProofsUntilRetry() =
        exerciseFailedBatchRetirement(removeBeforeRelease = true)

    private fun exerciseFailedBatchRetirement(removeBeforeRelease: Boolean) = withFixture { fixture ->
        fixture.service.dumpRecording(5f, fixture.receiver, "cached-retry")
        fixture.finishAdmission()
        val id = fixture.receiver.queued.single()
        val record = fixture.journal.read(id)
        val directory = File(fixture.root, "durable-saves/$id")
        val proof = record.source.objects.first()
        val marker = DurablePcmPins.referenceFile(directory, proof)
        // Real verification populates the native-identity cache; no injected cache entry.
        DurablePcmPins.verify(directory, proof)
        assertEquals(listOf(record.source.objects.size), cachedProofCounts(listOf(marker.absolutePath)))
        fixture.rejectMaterializationAndDrain()
        val cancelled = fixture.journal.read(id).copy(stage = DurableSaveStage.CANCELLED)
        fixture.journal.write(cancelled)
        if (removeBeforeRelease) assertTrue(marker.delete())

        val failure = IOException("batch retirement directory sync failed")
        assertSame(failure, assertThrows(IOException::class.java) {
            DurablePcmPins.release(directory, cancelled.source.objects, syncDirectory = { throw failure })
        })
        assertFalse(marker.exists())
        assertTrue(DurablePcmPins.hasReference(directory, proof))
        assertTrue(cancelled.source.objects.all { DurablePcmPins.isProtected(File(it.sourcePath)) })
        assertEquals("Uncertain retirement must retain the cached batch", listOf(record.source.objects.size),
            cachedProofCounts(listOf(marker.absolutePath)))

        DurablePcmPins.release(directory, cancelled.source.objects)
        assertFalse(DurablePcmPins.hasReference(directory, proof))
        assertTrue(cancelled.source.objects.none { DurablePcmPins.isProtected(File(it.sourcePath)) })
        assertEquals(listOf(0), cachedProofCounts(listOf(marker.absolutePath)))
        // Journal retirement repeats the missing-file release: accounting stays idempotent.
        fixture.journal.retire(cancelled)
        DurableSaveJobs.remove(id)
        assertEquals(listOf(0), cachedProofCounts(listOf(marker.absolutePath)))
    }

    @Test
    fun repeatedSaveRetirementDropsOnlyRetiredBatchProofs() = withFixture { fixture ->
        repeat(3) { index ->
            fixture.service.dumpRecording(5f, fixture.receiver, "cached-save-$index")
            fixture.finishAdmission()
        }
        val records = fixture.receiver.queued.map(fixture.journal::read)
        assertEquals(3, records.size)
        assertEquals(0, leaseCount(fixture.store))
        // This is the same membership query used by retention while admitted saves
        // still own their PCM. Each job has a distinct batch even for overlapping PCM.
        val markers = records.map { record ->
            val directory = File(fixture.root, "durable-saves/${record.id}")
            val proof = record.source.objects.first()
            assertTrue(DurablePcmPins.isProtected(File(proof.sourcePath)))
            val marker = DurablePcmPins.referenceFile(directory, proof)
            // Explicitly visit every batch: isProtected may return after the first
            // overlapping owner. Verification is another real production cache reader.
            DurablePcmPins.verify(directory, proof)
            marker.absolutePath
        }
        assertEquals(records.map { it.source.objects.size }, cachedProofCounts(markers))

        fixture.rejectMaterializationAndDrain()
        assertEquals("Service failure preserves recoverable pin metadata", records.map { it.source.objects.size },
            cachedProofCounts(markers))
        records.forEachIndexed { index, record ->
            // Exercise the real terminal journal/reference retirement without an
            // Android encoder. Both cancellation recovery and success use this release.
            val cancelled = fixture.journal.read(record.id).copy(stage = DurableSaveStage.CANCELLED)
            fixture.journal.write(cancelled)
            fixture.journal.retire(cancelled)
            DurableSaveJobs.remove(record.id)
            assertFalse(File(markers[index]).exists())
            assertEquals("Retired job must release its decoded proof graph; other jobs keep theirs",
                records.indices.map { if (it <= index) 0 else records[it].source.objects.size },
                cachedProofCounts(markers))
        }
    }

    @Test
    fun publicSaveAdmitsExactNewestFiveSecondsAcrossRetention() = withFixture { fixture ->
        val entered = CountDownLatch(1)
        val retention = FutureTask {
            entered.countDown()
            fixture.store.performRetentionMaintenanceStep()
        }
        val worker = Thread(retention, "public-save-retention").apply { isDaemon = true }
        fixture.extraWorkers += worker
        fixture.extraWorkerResults[worker] = retention
        var calls = 0
        fixture.shadow.beforeAcquire = { store, start, end ->
            // Exception (not AssertionError) lets the production preparation waiter
            // receive a fixture failure instead of stranding its ready latch.
            check(store === fixture.store)
            check(start == 12.0 && end == 17.0) { "Unexpected public Save selection: $start..$end" }
            calls++
            worker.start()
            check(entered.await(8, TimeUnit.SECONDS)) { "Retention worker did not enter" }
            // Fixed route owns the monitor across duration + acquisition. For the
            // split-call mutation force retention to finish in the exposed gap.
            // Thus the byte oracle deterministically sees 4 seconds instead of 5;
            // it does not depend on a scheduler winning an unobserved race.
            if (!Thread.holdsLock(store)) retention.get(8, TimeUnit.SECONDS)
        }
        fixture.service.dumpRecording(5f, fixture.receiver, "selected-five-seconds")
        fixture.finishAdmission()
        assertEquals(1, calls)
        assertTrue(retention.get(8, TimeUnit.SECONDS).progressed)
        assertEquals(16.0, fixture.store.durationSeconds(), 0.0)
        val id = fixture.receiver.queued.single()
        val record = fixture.journal.read(id)
        assertEquals(DurableSaveStage.QUEUED, record.stage)
        val expected = fixture.pcm.copyOfRange(12 * RATE * FRAME_BYTES, fixture.pcm.size)
        assertArrayEquals("Public Save must admit every requested source frame", expected, readPcm(record))
        assertEquals("Durable admission must relinquish its transient lease", 0, leaseCount(fixture.store))

        fixture.store.clear()
        assertEquals(0L, fixture.store.countFilledBytes())
        assertArrayEquals("Accepted PCM must survive source-buffer Clear", expected, readPcm(fixture.journal.read(id)))
        fixture.rejectMaterializationAndDrain()
        assertEquals(listOf(id), fixture.receiver.queued)
        assertEquals(1, fixture.receiver.failures.size)
        assertTrue(fixture.receiver.failures.single() is DurableSaveLifetimeRejectedException)
        assertArrayEquals("Terminal Service cleanup must preserve the recoverable job", expected,
            readPcm(fixture.journal.read(id)))
    }

    @Test
    fun failedPublicSaveSelectionPreservesOtherLeaseAndAllowsFreshAdmission() = withFixture { fixture ->
        val failure = CancellationException("fixture selection boundary cancelled")
        var calls = 0
        val existing = requireNotNull(fixture.store.acquireRange(0.0, 1.0)).also(fixture.externalLeases::add)
        fixture.shadow.beforeAcquire = { _, _, _ -> calls++; throw failure }
        fixture.service.dumpRecording(5f, fixture.receiver, "cancelled-selection")
        fixture.finishAdmission()
        assertEquals(1, calls)
        assertTrue(fixture.receiver.queued.isEmpty())
        assertEquals(listOf(failure), fixture.receiver.failures)
        assertSame(failure, fixture.receiver.failures.single())
        assertTrue(fixture.owners().isEmpty())
        assertEquals(1, leaseCount(fixture.store))
        val actual = ByteArrayOutputStream()
        existing.readNormalized(RATE, 2, PcmSampleFormat.PCM_16) { bytes, offset, count ->
            actual.write(bytes, offset, count); count
        }
        assertArrayEquals(fixture.pcm.copyOfRange(0, RATE * FRAME_BYTES), actual.toByteArray())

        fixture.shadow.beforeAcquire = null
        fixture.service.dumpRecording(5f, fixture.receiver, "retry-after-selection-failure")
        fixture.finishAdmission()
        assertEquals("Fresh admission closes only its own transient lease", 1, leaseCount(fixture.store))
        val admitted = fixture.journal.read(fixture.receiver.queued.single())
        assertArrayEquals(fixture.pcm.copyOfRange(12 * RATE * FRAME_BYTES, fixture.pcm.size), readPcm(admitted))
        existing.close()
        assertEquals(0, leaseCount(fixture.store))
        fixture.rejectMaterializationAndDrain()
        assertEquals(2, fixture.receiver.failures.size)
        assertSame(failure, fixture.receiver.failures.first())
        assertTrue(fixture.receiver.failures.last() is DurableSaveLifetimeRejectedException)
    }

    internal class Receiver : ReverbService.AudioFileReceiver {
        val queued = mutableListOf<String>()
        val failures = mutableListOf<Throwable?>()
        override fun saveQueued(jobId: String) { queued += jobId }
        override fun fileReady(recording: RecordingEntity) { fail("Materialization must remain held") }
        override fun fileFailed(message: String, error: Throwable?) { failures += error }
        override fun fileCancelled() { fail("Failure must keep its terminal error") }
    }

    internal class Fixture(val context: Context, val root: File) {
        val store = PersistentAudioChunkStore(File(root, "source"))
        val service = Robolectric.buildService(ReverbService::class.java).get()
        val shadow = Shadow.extract<BufferedSaveRouteShadow>(service)
        val receiver = Receiver()
        val writer = HandlerThread("buffered-route-writer")
        lateinit var handler: Handler
        val admission = Executors.newSingleThreadExecutor()
        val exporter = Executors.newSingleThreadExecutor()
        val extraWorkers = mutableListOf<Thread>()
        val extraWorkerResults = mutableMapOf<Thread, Future<*>>()
        val externalLeases = mutableListOf<PersistentAudioChunkStore.RangeLease>()
        val releaseExport = CountDownLatch(1)
        var exportGate: Future<*>? = null
        val journal = DurableSaveJournal(File(root, "durable-saves"))
        val base = ContextWrapper::class.java.getDeclaredField("mBase").apply { isAccessible = true }
        val oldBase = base.get(service)
        val pcm = ByteBuffer.allocate(17 * RATE * FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(17 * RATE) { putInt((it * 0x045d9f3b) xor 0x5a1234ef) }
        }.array()

        fun initialize() {
            base.set(service, context)
            store.configure(RetentionMode.TIME, 16L, RATE, 2, PcmSampleFormat.PCM_16, deferRetentionCleanup = true)
            assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
            assertEquals(17.0, store.durationSeconds(), 0.0)
            writer.start()
            handler = Handler(writer.looper)
            field("audioHandler").set(service, handler)
            field("captureIo").set(service, CaptureIoCoordinator(handler,
                onPacket = { _, _, _ -> error("Stopped fixture received microphone PCM") },
                onInputFailure = { _, error -> throw AssertionError(error) },
                onWriterFailure = { throw AssertionError(it) },
                onDispatchFailure = { throw AssertionError(it) }))
            field("loopingAudioChunkStore").set(service, store)
            field("captureStoresReady").setBoolean(service, true)
            field("captureInitializationPending").setBoolean(service, false)
            field("durableSaveAdmissionExecutor").set(service, admission)
            field("exportWorkExecutor").set(service, exporter)
            field("sampleRate").setInt(service, RATE)
            field("channelMode").set(service, ChannelMode.STEREO)
            field("cachedConfigSnapshot").set(service, ReverbService.RecorderConfigurationSnapshot(
                ExportFormat.WAV, ExportCodec.PCM_16, PcmSampleFormat.PCM_16, RATE,
                AudioSourceMode.VOICE_RECOGNITION, ChannelMode.STEREO, InputRouteMode.AUTO))
            // A private instance avoids borrowing/replacing the process singleton.
            val coordinator = DurableSaveCoordinator::class.java.getDeclaredConstructor(Context::class.java)
                .apply { isAccessible = true }.newInstance(context)
            field("durableSaveCoordinator\$delegate").set(service, lazyOf(coordinator))
            exportGate = exporter.submit { check(releaseExport.await(30, TimeUnit.SECONDS)) { "Export gate timed out" } }
        }

        fun finishAdmission() {
            val fence = FutureTask { Unit }
            check(handler.post(fence))
            fence.get(8, TimeUnit.SECONDS)
            admission.submit {}.get(8, TimeUnit.SECONDS)
            check(exportGate?.isDone == false) { "Materialization escaped its test gate" }
            ShadowLooper.idleMainLooper()
        }

        fun owners(): Map<*, *> = synchronized(field("exportStateLock").get(service)) {
            (field("durableSaveOwners").get(service) as Map<*, *>).toMap()
        }

        fun rejectMaterializationAndDrain() {
            // Model revocation after durable acceptance, before any output is created.
            // Keep the generation live so its original receiver owns terminal delivery.
            synchronized(field("exportStateLock").get(service)) {
                field("exportAdmissionClosed").setBoolean(service, true)
            }
            releaseExport.countDown()
            requireNotNull(exportGate).get(8, TimeUnit.SECONDS)
            exporter.submit {}.get(8, TimeUnit.SECONDS)
            ShadowLooper.idleMainLooper()
            assertTrue("Every Save owner must retire", owners().isEmpty())
            assertEquals(0, leaseCount(store))
            assertEquals(0, field("foregroundServiceTypes").getInt(service))
        }
    }

    internal fun withFixture(body: (Fixture) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        check(ServiceStateOsShadow.fixtureRoot == null)
        check(DurableSaveJobs.state.value.isEmpty())
        check(DurableSaveFaultHooks.onBoundary == null)
        JournalHostIoShadow.reset()
        val started = DurableSaveNotifications::class.java.getDeclaredField("started").apply { isAccessible = true }
        check(!started.getBoolean(DurableSaveNotifications))
        val scope = DurableSaveNotifications::class.java.getDeclaredField("scope").apply { isAccessible = true }
            .get(DurableSaveNotifications) as CoroutineScope
        val parent = requireNotNull(scope.coroutineContext[Job])
        check(parent.children.none())
        val incidentScope = RecordingIncidentStore::class.java.getDeclaredField("historyMutationScope")
            .apply { isAccessible = true }.get(RecordingIncidentStore) as CoroutineScope
        val incidentParent = requireNotNull(incidentScope.coroutineContext[Job])
        check(incidentParent.children.none())
        val incidentRevision = RecordingIncidentStore.historyRevision.value
        val snapshotScope = Class.forName("app.smallthingz.reverb.TimelineSnapshotWorkKt")
            .getDeclaredField("timelineSnapshotCleanupScope").apply { isAccessible = true }.get(null) as CoroutineScope
        val snapshotParent = requireNotNull(snapshotScope.coroutineContext[Job])
        check(snapshotParent.children.none())
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "buffered-service-route-").toFile()
        val context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = root
            override fun getSharedPreferences(name: String, mode: Int) =
                app.getSharedPreferences("${root.name}-$name", mode)
        }
        val manager = requireNotNull(app.getSystemService(NotificationManager::class.java))
        val priorNotifications = manager.activeNotifications.map { it.tag to it.id }.toSet()
        val priorChannels = manager.notificationChannels.map { it.id }.toSet()
        var fixture: Fixture? = null
        var failure: Throwable? = null
        var drained = true
        var interrupted = false
        val droppedTasks = mutableListOf<Runnable>()
        fun cleanup(block: () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (error is InterruptedException) interrupted = true
                val reported = if (error is ExecutionException) error.cause ?: error else error
                val primary = failure
                if (primary == null) failure = error
                else if (generateSequence(primary) { it.cause }.none { it === reported }) {
                    primary.addSuppressed(error)
                }
            }
        }
        fun drain(block: () -> Unit) = cleanup {
            try { block() } catch (error: Throwable) { drained = false; throw error }
        }
        fun stopExecutor(executor: ExecutorService, name: String) {
            cleanup { executor.shutdown() }
            cleanup { executor.awaitTermination(8, TimeUnit.SECONDS) }
            if (!executor.isTerminated) {
                cleanup { throw AssertionError("$name exceeded its graceful drain") }
                cleanup { droppedTasks += executor.shutdownNow() }
                cleanup { executor.awaitTermination(8, TimeUnit.SECONDS) }
            }
            drain { check(executor.isTerminated) { "$name survived interrupt/drain; preserving $root" } }
        }
        fun joinWorker(worker: Thread, forceStop: () -> Unit = {}) {
            cleanup { worker.join(8_000) }
            if (worker.isAlive) {
                cleanup { throw AssertionError("${worker.name} exceeded its graceful join") }
                cleanup(forceStop)
                cleanup { worker.interrupt() }
                cleanup { worker.join(8_000) }
            }
            drain { check(!worker.isAlive) { "${worker.name} survived interrupt/drain; preserving $root" } }
        }
        try {
            ServiceStateOsShadow.fixtureRoot = root.toPath()
            val owned = Fixture(context, root)
            fixture = owned
            owned.initialize()
            body(owned)
        } catch (error: Throwable) {
            failure = error
            if (error is InterruptedException) interrupted = true
        } finally {
            // A cancelled test thread still owes every worker a real bounded drain.
            interrupted = Thread.interrupted() || interrupted
            fixture?.let { owned ->
                // This volatile lifecycle signal avoids taking a possibly worker-owned
                // exportStateLock before shutdown. Main callbacks are drained later.
                cleanup { field("serviceDestroying").setBoolean(owned.service, true) }
                owned.releaseExport.countDown()
                stopExecutor(owned.admission, "Save admission executor")
                stopExecutor(owned.exporter, "Save materialization executor")
                cleanup { owned.writer.quitSafely() }
                joinWorker(owned.writer) { owned.writer.quit() }
                // The writer is the only possible starter of these race workers.
                // A NEW worker is terminally unstarted only after that writer stops.
                owned.extraWorkers.forEach { worker ->
                    joinWorker(worker)
                    if (worker.state == Thread.State.TERMINATED) {
                        // FutureTask retains failures even when the body exits before get().
                        cleanup { owned.extraWorkerResults.remove(worker)?.get(0, TimeUnit.SECONDS) }
                    }
                }
                if (owned.exporter.isTerminated) cleanup { owned.exportGate?.get(0, TimeUnit.SECONDS) }
                if (drained) {
                    owned.shadow.beforeAcquire = null
                    cleanup { droppedTasks.forEach { (it as? Future<*>)?.cancel(false) } }
                }
            }
            // Cancellation can transfer an unclaimed prepared lease to this IO scope.
            // Join that terminal owner before any main-thread lease/store cleanup.
            drain { snapshotParent.children.toList().forEach { child ->
                runBlocking { withTimeout(8_000) { child.join() } }
            } }
            if (drained) fixture?.let { owned ->
                cleanup { ShadowLooper.idleMainLooper() }
                cleanup { check(owned.owners().isEmpty()) }
                owned.externalLeases.forEach { lease -> cleanup { lease.close() } }
                cleanup { assertEquals(0, leaseCount(owned.store)) }
                cleanup { owned.service.stopForeground(android.app.Service.STOP_FOREGROUND_REMOVE) }
            }
            drain { parent.children.toList().forEach { child ->
                runBlocking { withTimeout(8_000) { child.cancelAndJoin() } }
            } }
            // Unexpected fixture/runtime errors may have queued incident work. Join it
            // before releasing its filesystem root, even on an assertion failure.
            drain { incidentParent.children.toList().forEach { child ->
                runBlocking { withTimeout(8_000) { child.join() } }
            } }
            cleanup { assertEquals("Modeled cancellation must not create an incident", incidentRevision,
                RecordingIncidentStore.historyRevision.value) }
            if (drained) {
                cleanup { started.setBoolean(DurableSaveNotifications, false) }
                fixture?.let { owned ->
                    cleanup {
                        val ids = File(root, "durable-saves").listFiles().orEmpty().map { it.name }.toSet()
                        val sources = linkedSetOf<File>()
                        ids.forEach { id ->
                            cleanup {
                                val cancelled = owned.journal.read(id).copy(stage = DurableSaveStage.CANCELLED)
                                sources += cancelled.source.objects.map { File(it.sourcePath) }
                                owned.journal.write(cancelled)
                                owned.journal.retire(cancelled)
                                DurableSaveJobs.remove(id)
                            }
                        }
                        // Overlapping saves legitimately protect one another's sources.
                        // Drain every owner before checking physical pin retirement.
                        check(sources.none(DurablePcmPins::isProtected)) { "Retired jobs retained PCM pins" }
                        check(DurableSaveJobs.state.value.isEmpty())
                    }
                    cleanup { owned.store.close() }
                    cleanup { owned.base.set(owned.service, owned.oldBase) }
                }
                cleanup { manager.activeNotifications.filter { (it.tag to it.id) !in priorNotifications }
                    .forEach { manager.cancel(it.tag, it.id) } }
                cleanup { manager.notificationChannels.filter { it.id !in priorChannels }
                    .forEach { manager.deleteNotificationChannel(it.id) } }
                cleanup { check(getRecorderPreferences(context).edit().clear().commit()) }
                drain { JournalHostIoShadow.finishFixture()?.let { throw it } }
                if (drained) ServiceStateOsShadow.fixtureRoot = null
                if (failure == null) cleanup { check(root.deleteRecursively()) }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        failure?.let { throw it }
    }

    private companion object {
        const val RATE = 8_000
        const val FRAME_BYTES = 4
        fun field(name: String) = ReverbService::class.java.getDeclaredField(name).apply { isAccessible = true }
        fun leaseCount(store: PersistentAudioChunkStore): Int = synchronized(store) {
            PersistentAudioChunkStore::class.java.getDeclaredField("activeRangeLeases")
                .apply { isAccessible = true }.getInt(store)
        }
        fun cachedProofCounts(paths: List<String>): List<Int> = synchronized(DurablePcmPins.mutationLock) {
            val cache = DurablePcmBatchReferences::class.java.getDeclaredField("cache")
                .apply { isAccessible = true }.get(DurablePcmBatchReferences) as Map<*, *>
            fun proofCount(entry: Any?): Int =
                if (entry == null) 0 else (entry.javaClass.getDeclaredField("proofs")
                    .apply { isAccessible = true }.get(entry) as Map<*, *>).size
            val accounted = DurablePcmBatchReferences::class.java.getDeclaredField("cachedObjects")
                .apply { isAccessible = true }.getInt(DurablePcmBatchReferences)
            assertEquals("Cache accounting must match retained proof maps", cache.values.sumOf(::proofCount), accounted)
            paths.map { proofCount(cache[it]) }
        }
        fun readPcm(record: DurableSaveRecord): ByteArray = ByteArrayOutputStream().also { output ->
            record.source.range.readNormalized(RATE, 2, PcmSampleFormat.PCM_16, Long.MAX_VALUE) { bytes, offset, count ->
                output.write(bytes, offset, count); count
            }
        }.toByteArray()
    }
}

/** A scheduling seam only: range calculation, acquisition, pinning and cleanup stay real. */
@Implements(ReverbService::class)
internal class BufferedSaveRouteShadow : ShadowService() {
    @RealObject private lateinit var service: ReverbService
    var beforeAcquire: ((PersistentAudioChunkStore, Double, Double) -> Unit)? = null

    @Implementation
    fun acquireExportRange(store: PersistentAudioChunkStore, start: Double, end: Double): PersistentAudioChunkStore.RangeLease? {
        beforeAcquire?.invoke(store, start, end)
        return Shadow.directlyOn<PersistentAudioChunkStore.RangeLease?, ReverbService>(
            service, ReverbService::class.java, "acquireExportRange",
            ClassParameter.from(PersistentAudioChunkStore::class.java, store),
            ClassParameter.from(Double::class.javaPrimitiveType, start),
            ClassParameter.from(Double::class.javaPrimitiveType, end))
    }
}
