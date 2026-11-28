package app.smallthingz.reverb.inputrecoveryisolated

import android.Manifest
import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import app.smallthingz.reverb.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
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
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowProcess

/** Real Service/read queue/chunk store/incident persistence; only native input and host OS IO are supplied.
 * This proves response to an injected dead recorder, not native loss or a handset reproduction.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class,
    shadows = [JournalHostIoShadow::class, ProbeAudioRecordShadow::class, ProbeAudioRecordBuilderShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated"])
@LooperMode(LooperMode.Mode.PAUSED)
class ActualServiceInputRecoveryTest {
    @Test fun successfulRecreationPreservesQueuedPrefixAndPersistsOneRestartObservation() = exercise(Outcome.RESTART)

    // Each case borrows process-lifetime workers/PID and therefore owns a distinct sandbox.
    @Config(instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
        "app.smallthingz.reverb.actualserviceisolated"])
    @Test fun failedRecreationPreservesPrefixAndReportsInterruptionInsteadOfRestart() = exercise(Outcome.FAIL)

    @Config(instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
        "app.smallthingz.reverb.captureboundaryisolated"])
    @Test fun stopDuringRecreationPreservesPrefixAndCannotPublishRestartOrReplacementPcm() = exercise(Outcome.STOP)

    @Config(shadows = [JournalHostIoShadow::class, ProbeAudioRecordShadow::class,
        ProbeAudioRecordBuilderShadow::class, NativeInputStartupShadow::class],
        // Shadows alone do not isolate process singletons; use a distinct real-package combination.
        instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
            "app.smallthingz.reverb.actualserviceisolated", "app.smallthingz.reverb.captureboundaryisolated"])
    @Test fun failedReplacementWorkerPreservesPrefixAndCannotReportSuccessfulRestart() = exercise(Outcome.QUEUE_FAILURE)

    private enum class Outcome { RESTART, FAIL, STOP, QUEUE_FAILURE }

    private fun exercise(outcome: Outcome) {
        val loader = javaClass.classLoader
        listOf(ReverbService::class.java, RecordingIncidentStore::class.java, JournalHostIoShadow::class.java,
            ServiceStateOsShadow::class.java).forEach { assertSame(loader, it.classLoader) }
        Fixture(RuntimeEnvironment.getApplication()).use { fixture ->
            fixture.create()
            val service = fixture.service
            val prefix = packet(0) + packet(256)
            service.beforeReplacement = {
                // The actual recovery callback must seal and drain the entire old input first.
                assertEquals(1, fixture.input.releases)
                assertArrayEquals(prefix, readPcm(fixture.store))
                when (outcome) {
                    Outcome.RESTART -> Unit
                    Outcome.FAIL -> throw IOException("Injected replacement construction failure")
                    Outcome.STOP -> assertTrue(service.disableListening().accepted)
                    Outcome.QUEUE_FAILURE -> NativeInputStartupShadow.arm()
                }
            }
            assertTrue(service.enableListening(ReverbService.BufferSlot.LOOPING).accepted)
            assertEquals(Service.START_STICKY, service.onStartCommand(checkNotNull(service.captureStart), 0, 1))
            fixture.input.firstReadEntered.awaitOrFail("Initial native read did not start")
            val original = checkNotNull(fixture.captureIo.currentInput())
            val session = File(fixture.app.noBackupFilesDir, "recording-session.bin").readBytes()
            val writerEntered = CountDownLatch(1)
            val returnWriter = CountDownLatch(1)
            try {
                val writer = serviceField(service, "audioHandler") as Handler
                check(writer.post {
                    writerEntered.countDown()
                    check(returnWriter.await(30, TimeUnit.SECONDS)) { "Fixture writer was not released" }
                })
                writerEntered.awaitOrFail("Could not park writer before PCM delivery")
                fixture.input.returnFirstRead.countDown()
                fixture.input.endReadEntered.awaitOrFail("Dead-object read was not reached")
                val readerFence = FutureTask { Unit }
                check(original.handler.post(readerFence))
                readerFence.get(WAIT_MILLIS, TimeUnit.MILLISECONDS)
                assertEquals(2, original.storage.ring.status().occupiedPackets)
                assertEquals(0L, original.processedFrames)
                assertEquals(1, service.inputCreations)
                assertEquals(AudioRecord.ERROR_DEAD_OBJECT, (original.failure as NativeReadFailure).status)
            } finally {
                returnWriter.countDown()
            }
            fixture.awaitWriter("Recovery did not settle") {
                service.inputCreations == 2 && if (outcome == Outcome.RESTART)
                    fixture.captureIo.currentInput()?.record === fixture.replacement
                else serviceField(service, "audioRecord") == null
            }
            val durableHistory: List<RecordingIncident>
            if (outcome == Outcome.RESTART) {
                fixture.replacement.returnFirstRead.countDown()
                fixture.replacement.endReadEntered.awaitOrFail("Replacement did not deliver PCM")
                fixture.awaitWriter("Replacement PCM did not reach the actual store") {
                    fixture.captureIo.currentInput()?.processedFrames == 256L
                }
                assertArrayEquals(prefix + packet(512), readPcm(fixture.store))
                assertArrayEquals("Transparent recovery retains the armed session", session,
                    File(fixture.app.noBackupFilesDir, "recording-session.bin").readBytes())
                assertEquals(ReverbService.STATE_LISTENING, serviceField(service, "state"))
                assertEquals(true, serviceField(service, "durableListeningIntentEnabled"))
                durableHistory = fixture.history()
                val observation = durableHistory.single()
                assertEquals(RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION, observation.kind)
                assertEquals(CaptureInputObservationReason.INPUT_RESTARTED.description, observation.description)
                assertEquals((original.failure as NativeReadFailure).observedAtMillis, observation.occurredAtMillis)
                assertTrue(observation.observationId > 0)
                assertEquals(Process.myPid(), observation.pid)
            } else {
                fixture.awaitWriter("Terminal capture state did not settle") {
                    serviceField(service, "pendingKnownCaptureStop") == null
                }
                assertArrayEquals(prefix, readPcm(fixture.store))
                assertEquals(false, serviceField(service, "durableListeningIntentEnabled"))
                assertEquals(1L, fixture.replacement.firstReadEntered.count)
                durableHistory = fixture.history()
                val history = durableHistory
                if (outcome == Outcome.QUEUE_FAILURE) {
                    val failedWorker = checkNotNull(NativeInputStartupShadow.failedThread.get())
                    joinThread(failedWorker)
                    assertEquals(Thread.State.TERMINATED, failedWorker.state)
                    assertNull("Worker really ended before it acquired a Looper", failedWorker.looper)
                    assertFalse(NativeInputStartupShadow.failNextInput.get())
                    assertNull(fixture.captureIo.currentInput())
                    assertEquals(1, fixture.replacement.releases)
                }
                assertFalse("Failed recreation must not publish INPUT_RESTARTED: $history",
                    history.any { it.description == CaptureInputObservationReason.INPUT_RESTARTED.description })
                if (outcome == Outcome.FAIL || outcome == Outcome.QUEUE_FAILURE) {
                    assertEquals(RecordingIncidentKind.UNEXPECTED_SHUTDOWN, history.single().kind)
                    assertEquals("Capture stopped after audio input failure", history.single().description)
                } else {
                    assertTrue(history.isEmpty())
                    assertEquals(1, fixture.replacement.releases)
                    assertFalse(getRecorderPreferences(service).getBoolean(PrefKey.AUDIO_MEMORY_ENABLED, true))
                    val armedMarker = java.io.DataInputStream(session.inputStream()).use {
                        RecordingIncidentStore.readSessionPayload(it)
                    }
                    val stoppedMarker = java.io.DataInputStream(
                        File(fixture.app.noBackupFilesDir, "recording-session.bin").inputStream()).use {
                        RecordingIncidentStore.readSessionPayload(it).also { _ -> assertEquals(-1, it.read()) }
                    }
                    assertEquals("Stop durably disarms this exact session", armedMarker.copy(armed = false), stoppedMarker)
                }
            }
            assertEquals(1, fixture.input.releases)
            assertEquals(2, service.inputCreations)
            assertEquals(512L, original.processedFrames)
            assertTrue(original.storage.ring.isDrained())
            // Re-reading persisted evidence must neither duplicate the restart nor append a new one.
            assertEquals(durableHistory, fixture.history())
        }
    }

    class SyntheticService : ReverbService() {
        internal lateinit var input: ReadSequence
        internal lateinit var replacement: ReadSequence
        internal var beforeReplacement: () -> Unit = {}
        @Volatile internal var inputCreations = 0
            private set
        internal var captureStart: Intent? = null
            private set

        override fun checkSelfPermission(permission: String): Int =
            if (permission == Manifest.permission.RECORD_AUDIO) PackageManager.PERMISSION_GRANTED
            else super.checkSelfPermission(permission)

        override fun startForegroundService(intent: Intent): ComponentName {
            check(captureStart == null && intent.action == null)
            captureStart = Intent(intent)
            return checkNotNull(intent.component)
        }

        override fun createAudioRecord(): CaptureAudioInput {
            return when (++inputCreations) {
                1 -> input
                2 -> { beforeReplacement(); replacement }
                else -> error("Recovery unexpectedly created a third input")
            }
        }
    }

    internal class ReadSequence(private val packets: List<ByteArray>, private val failAtEnd: Boolean) : CaptureAudioInput {
        val firstReadEntered = CountDownLatch(1)
        val returnFirstRead = CountDownLatch(1)
        val endReadEntered = CountDownLatch(1)
        private val finishRead = CountDownLatch(1)
        private var reads = 0
        @Volatile var reader: Thread? = null
            private set
        @Volatile private var recording = false
        @Volatile var releases = 0
            private set
        val released: Boolean get() = releases == 1
        override val state: Int get() = AudioRecord.STATE_INITIALIZED
        override val recordingState: Int get() = if (recording) AudioRecord.RECORDSTATE_RECORDING
            else AudioRecord.RECORDSTATE_STOPPED
        override fun startRecording() { recording = true }
        override fun read(buffer: ByteBuffer, sizeInBytes: Int, readMode: Int): Int {
            reader = Thread.currentThread()
            check(readMode == AudioRecord.READ_BLOCKING)
            if (reads == 0) {
                firstReadEntered.countDown()
                check(returnFirstRead.await(30, TimeUnit.SECONDS)) { "Fixture first read was not released" }
            }
            if (finishRead.count == 0L) return 0
            if (reads == packets.size) {
                reads++
                endReadEntered.countDown()
                if (failAtEnd) return AudioRecord.ERROR_DEAD_OBJECT
                check(finishRead.await(30, TimeUnit.SECONDS)) { "Fixture final read was not released" }
                return 0
            }
            val packet = packets[reads++]
            check(packet.size <= sizeInBytes)
            buffer.put(packet)
            return packet.size
        }
        override fun stop() { recording = false }
        override fun release() { check(++releases == 1) }
        fun releaseReads() { finishRead.countDown(); returnFirstRead.countDown() }
    }

    private class Fixture(val app: Application) : AutoCloseable {
        private val noBackup = app.noBackupFilesDir
        private val root = checkNotNull(app.filesDir.parentFile).toPath().toAbsolutePath().normalize()
        private val preferences = getRecorderPreferences(app)
        private val originalPid = Process.myPid()
        private val controller = Robolectric.buildService(SyntheticService::class.java)
        val input = ReadSequence(listOf(packet(0), packet(256)), failAtEnd = true)
        val replacement = ReadSequence(listOf(packet(512)), failAtEnd = false)
        val service = controller.get().apply {
            input = this@Fixture.input
            replacement = this@Fixture.replacement
        }
        private var ownsFixture = false
        private var createCalled = false

        fun create() {
            check(noBackup.toPath().toAbsolutePath().normalize().parent == root)
            check(noBackup.listFiles()?.isEmpty() == true && preferences.all.isEmpty())
            check(ServiceStateOsShadow.fixtureRoot == null && originalPid == 0)
            JournalHostIoShadow.reset()
            check(ProbeAudioRecordShadow.liveCount() == 0 && ProbeAudioRecordShadow.created.get() == 0 &&
                ProbeAudioRecordShadow.released.get() == 0)
            ownsFixture = true
            ServiceStateOsShadow.fixtureRoot = root
            ShadowProcess.setPid(47_193)
            check(restoreRetentionConfigurationToPreferences(preferences, defaultRetentionConfiguration()))
            check(preferences.edit()
                .putBoolean(PrefKey.AUDIO_MEMORY_ENABLED, false)
                .putInt(PrefKey.SAMPLE_RATE, 8_000)
                .putInt(PrefKey.CHANNEL_MODE, ChannelMode.MONO.storageCode.toInt())
                .putInt(PrefKey.AUDIO_SOURCE, AudioSourceMode.VOICE_RECOGNITION.storageCode.toInt())
                .putInt(PrefKey.INPUT_ROUTE, InputRouteMode.AUTO.storageCode.toInt())
                .putInt(PrefKey.PCM_SAMPLE_FORMAT, PcmSampleFormat.PCM_16.storageCode.toInt())
                .putString(PrefKey.SILENCE_GATE, encodeSilenceGate(SilenceGateConfig()))
                .commit())
            createCalled = true
            controller.create()
            awaitWriter("Service storage initialization did not settle") {
                serviceField(service, "captureInitializationPending") == false &&
                    !service.isCaptureConfigurationUnavailable()
            }
            val saveAdmission = serviceField(service, "durableSaveAdmissionExecutor") as ExecutorService
            saveAdmission.submit {}.get(WAIT_MILLIS, TimeUnit.MILLISECONDS)
            ShadowLooper.idleMainLooper()
        }

        fun fenceWriter() = onWriter { Unit }

        private fun <T> onWriter(work: () -> T): T {
            val handler = serviceField(service, "audioHandler") as Handler
            val task = FutureTask(java.util.concurrent.Callable { work() })
            check(handler.post(task)) { "Service writer rejected the fixture fence" }
            return task.get(WAIT_MILLIS, TimeUnit.MILLISECONDS)
        }

        fun awaitWriter(message: String, done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)
            do {
                if (onWriter(done)) return
            } while (System.nanoTime() < deadline)
            error(message)
        }

        val captureIo: CaptureIoCoordinator get() = serviceField(service, "captureIo") as CaptureIoCoordinator
        val store: PersistentAudioChunkStore get() =
            serviceField(service, "loopingAudioChunkStore") as PersistentAudioChunkStore

        fun history(): List<RecordingIncident> {
            fenceWriter()
            runBlocking {
                withTimeout(WAIT_MILLIS) {
                    children(RecordingIncidentStore, "observationMutationScope").forEach { it.join() }
                    children(RecordingIncidentStore, "historyMutationScope").forEach { it.join() }
                }
            }
            val file = java.io.File(noBackup, "recording-incidents.bin")
            return if (!file.exists()) emptyList() else java.io.DataInputStream(file.inputStream()).use {
                RecordingIncidentStore.readHistoryPayload(it).also { _ -> assertEquals(-1, it.read()) }
            }
        }

        override fun close() {
            if (!ownsFixture) return
            var failure: Throwable? = null
            fun cleanup(block: () -> Unit): Boolean =
                try {
                    block()
                    true
                } catch (error: Throwable) {
                    val primary = failure
                    if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
                    false
                }

            try {
                // Synchronize with recovery that may still be unwinding after an assertion.
                if (createCalled && input.reader != null) cleanup { fenceWriter() }
                JournalHostIoShadow.failDirectorySyncs = 0
                if (createCalled && service.captureStart != null) cleanup {
                    check(service.disableListening().accepted) { "Fixture Stop was rejected" }
                }
            } finally {
                input.releaseReads()
                replacement.releaseReads()
            }

            var drained = true
            fun drain(block: () -> Unit) {
                if (!cleanup(block)) drained = false
            }
            if (createCalled) {
                val writer = serviceField(service, "audioThread") as HandlerThread?
                val reader = (serviceField(service, "captureIo") as CaptureIoCoordinator?)?.currentInput()?.thread
                drain { controller.destroy() }
                drain { joinThread(writer) }
                drain { joinThread(reader) }
                drain { joinThread(input.reader) }
                drain { joinThread(replacement.reader) }
                cleanup { if (input.reader != null) check(input.releases == 1) { "Original input release count: ${input.releases}" } }
                cleanup {
                    if (replacement.reader != null) check(replacement.releases == 1) {
                        "Successful replacement release count: ${replacement.releases}"
                    }
                }
                val executors = listOf("durableSaveAdmissionExecutor", "bufferClearExecutor",
                    "durabilitySyncExecutor", "exportWorkExecutor")
                for (name in executors) {
                    drain {
                        (serviceField(service, name) as ExecutorService?)?.let {
                            check(it.isShutdown && it.awaitTermination(WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                                "$name did not stop"
                            }
                        }
                    }
                }
                drain { ShadowLooper.idleMainLooper() }
                for ((owner, name) in listOf(RecordingQuickTileStateCache to "persistedReadExecutor",
                    BootResumeNotification to "worker")) {
                    drain { shutdownWorker(field(owner.javaClass, name).get(owner) as ExecutorService, name) }
                }
                drain { ShadowLooper.idleMainLooper() }
                drain {
                    val watchdog = field(ReverbService::class.java, "stopReadWatchdog\$delegate").get(null) as Lazy<*>
                    if (watchdog.isInitialized()) {
                        shutdownWorker(watchdog.value as ExecutorService, "Stop watchdog")
                    }
                }
                drain {
                    runBlocking {
                        withTimeout(WAIT_MILLIS) {
                            children(DurableSaveNotifications, "scope").forEach { it.cancelAndJoin() }
                            children(RecordingIncidentStore, "historyMutationScope").forEach { it.join() }
                            children(RecordingIncidentStore, "observationMutationScope").forEach { it.join() }
                        }
                    }
                }
            }

            // Only relinquish the host fixture after its potential file owners have stopped.
            if (drained) {
                cleanup { JournalHostIoShadow.finishFixture()?.let { throw it } }
                cleanup { check(ProbeAudioRecordShadow.liveCount() == 0) }
                cleanup { check(ProbeAudioRecordShadow.created.get() == ProbeAudioRecordShadow.released.get()) }
                ProbeAudioRecordShadow.created.set(0)
                ProbeAudioRecordShadow.released.set(0)
                ServiceStateOsShadow.fixtureRoot = null
                ShadowProcess.setPid(originalPid)
                cleanup { check(preferences.edit().clear().commit()) }
                cleanup { check(noBackup.listFiles()?.all { it.deleteRecursively() } == true) }
            }
            failure?.let { throw it }
        }
    }

    private companion object {
        const val WAIT_MILLIS = 8_000L
        fun packet(firstFrame: Int): ByteArray = ByteBuffer.allocate(512).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(256) { putShort((firstFrame + it).toShort()) }
        }.array()

        fun readPcm(store: PersistentAudioChunkStore): ByteArray {
            val bytes = ByteArrayOutputStream()
            checkNotNull(store.acquireRange(0.0, 60.0)).use { lease ->
                val result = lease.readNormalized(8_000, 1, PcmSampleFormat.PCM_16) { data, offset, count ->
                    bytes.write(data, offset, count)
                    count
                }
                assertEquals(bytes.size().toLong(), result.sampleBytes)
            }
            return bytes.toByteArray()
        }

        fun CountDownLatch.awaitOrFail(message: String) {
            assertTrue(message, await(WAIT_MILLIS, TimeUnit.MILLISECONDS))
        }
        fun joinThread(thread: Thread?) {
            thread ?: return
            thread.join(WAIT_MILLIS)
            check(!thread.isAlive) { "${thread.name} did not stop" }
        }
        fun shutdownWorker(worker: ExecutorService, name: String) {
            worker.shutdown()
            check(worker.awaitTermination(WAIT_MILLIS, TimeUnit.MILLISECONDS)) { "$name did not stop" }
        }
        fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        fun serviceField(service: ReverbService, name: String): Any? = field(ReverbService::class.java, name).get(service)
        fun children(owner: Any, scopeField: String): List<Job> {
            val scope = field(owner.javaClass, scopeField).get(owner) as CoroutineScope
            return checkNotNull(scope.coroutineContext[Job]).children.toList()
        }
    }
}

/** Fail one actual worker's startup before Looper.prepare(), without replacing Service/coordinator state.
 * The unmodified HandlerThread.getLooper() observes the terminated thread and returns null;
 * the real Handler constructor then throws during CaptureIoCoordinator.install().
 * Other threads, including the original native reader and service writer, run normally.
 */
@Implements(HandlerThread::class)
class NativeInputStartupShadow {
    @RealObject lateinit var thread: HandlerThread

    @Implementation fun run() {
        if (thread.name == "reverb-native-input" && failNextInput.compareAndSet(true, false)) {
            check(failedThread.compareAndSet(null, thread))
            return
        }
        Shadow.directlyOn<Any?, HandlerThread>(thread, HandlerThread::class.java, "run")
    }

    companion object {
        val failNextInput = AtomicBoolean()
        val failedThread = AtomicReference<HandlerThread?>()
        fun arm() {
            check(failedThread.get() == null)
            check(failNextInput.compareAndSet(false, true))
        }
    }
}
