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
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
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

    @Config(instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
        "app.smallthingz.reverb.retentionreloadisolated"])
    @Test fun consecutiveRestartsWithoutPositivePcmFailAfterThreeReplacements() = exerciseRestartBudget(false)

    @Config(instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
        "app.smallthingz.reverb.retentionreloadisolated", "app.smallthingz.reverb.actualserviceisolated"])
    @Test fun consumedReplacementPcmResetsTheConsecutiveRestartBudget() = exerciseRestartBudget(true)

    @Config(instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
        "app.smallthingz.reverb.incidentcontextisolated", "app.smallthingz.reverb.actualserviceisolated"])
    @Test fun stopThenStartRejectsAnOldReplacementWithoutRetiringTheNewInput() = exerciseSupersededRecovery(false)

    @Config(instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
        "app.smallthingz.reverb.incidentcontextisolated", "app.smallthingz.reverb.captureboundaryisolated"])
    @Test fun oldReplacementConstructionFailureCannotStopANewerStart() = exerciseSupersededRecovery(true)

    @Config(instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
        "app.smallthingz.reverb.retentionreloadisolated", "app.smallthingz.reverb.captureboundaryisolated"])
    @Test fun stopBeforeReplacementPcmDisarmsWithoutReportingRestart() {
        Fixture(RuntimeEnvironment.getApplication()).use { fixture ->
            fixture.create()
            fixture.startCapture()
            val marker = File(fixture.app.noBackupFilesDir, "recording-session.bin")
            val armed = java.io.DataInputStream(marker.inputStream()).use(RecordingIncidentStore::readSessionPayload)
            fixture.input.returnFirstRead.countDown()
            fixture.replacement.firstReadEntered.awaitOrFail("Replacement read did not start")
            val replacement = checkNotNull(fixture.captureIo.currentInput())
            assertTrue(fixture.service.disableListening().accepted)
            fixture.replacement.returnFirstRead.countDown()
            fixture.awaitWriter("Known Stop did not finish") {
                fixture.captureIo.currentInput() == null && serviceField(fixture.service, "pendingKnownCaptureStop") == null
            }
            assertArrayEquals(packet(0) + packet(256), readPcm(fixture.store))
            assertEquals("The rejected read really returned positive PCM", 512, fixture.replacement.returnedBytes)
            assertEquals(0L, replacement.processedFrames)
            assertTrue(replacement.storage.ring.isDrained())
            assertTrue("A stopped unproven replacement is not a successful restart", fixture.history().isEmpty())
            assertEquals(2, fixture.service.inputCreations)
            assertEquals(1, fixture.input.releases)
            assertEquals(1, fixture.replacement.releases)
            assertFalse(getRecorderPreferences(fixture.app).getBoolean(PrefKey.AUDIO_MEMORY_ENABLED, true))
            assertEquals(armed.copy(armed = false),
                java.io.DataInputStream(marker.inputStream()).use(RecordingIncidentStore::readSessionPayload))
        }
    }

    @Config(instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
        "app.smallthingz.reverb.incidentcontextisolated"])
    @Test fun completedReplacementPcmStillReportsRestartDuringStopDrain() {
        Fixture(RuntimeEnvironment.getApplication()).use { fixture ->
            fixture.create()
            fixture.startCapture()
            val original = checkNotNull(fixture.captureIo.currentInput())
            fixture.input.returnFirstRead.countDown()
            fixture.replacement.firstReadEntered.awaitOrFail("Replacement read did not start")
            val replacement = checkNotNull(fixture.captureIo.currentInput())
            val writerEntered = CountDownLatch(1)
            val returnWriter = CountDownLatch(1)
            try {
                check((serviceField(fixture.service, "audioHandler") as Handler).post {
                    writerEntered.countDown()
                    check(returnWriter.await(30, TimeUnit.SECONDS)) { "Stop-drain writer was not released" }
                })
                writerEntered.awaitOrFail("Writer did not park before replacement PCM")
                fixture.replacement.returnFirstRead.countDown()
                fixture.replacement.endReadEntered.awaitOrFail("Replacement PCM did not complete")
                assertTrue(replacement.storage.ring.hasQueuedPackets())
                assertEquals(0L, replacement.processedFrames)
                assertTrue("Native return alone must not report recovery before writer consumption",
                    fixture.history(awaitWriterFence = false).isEmpty())
                assertTrue(fixture.service.disableListening().accepted)
            } finally {
                fixture.replacement.releaseReads()
                returnWriter.countDown()
            }
            fixture.awaitWriter("Stop did not drain replacement PCM") {
                fixture.captureIo.currentInput() == null && serviceField(fixture.service, "pendingKnownCaptureStop") == null
            }
            assertArrayEquals(packet(0) + packet(256) + packet(512), readPcm(fixture.store))
            assertEquals(256L, replacement.processedFrames)
            val restart = fixture.history().single()
            assertEquals(CaptureInputObservationReason.INPUT_RESTARTED.description, restart.description)
            assertEquals((original.failure as NativeReadFailure).observedAtMillis, restart.occurredAtMillis)
            assertEquals(2, fixture.service.inputCreations)
            assertEquals(1, fixture.replacement.releases)
            assertFalse(getRecorderPreferences(fixture.app).getBoolean(PrefKey.AUDIO_MEMORY_ENABLED, true))
            assertFalse(java.io.DataInputStream(File(fixture.app.noBackupFilesDir,
                "recording-session.bin").inputStream()).use(RecordingIncidentStore::readSessionPayload).armed)
        }
    }

    @Config(instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
        "app.smallthingz.reverb.retentionreloadisolated", "app.smallthingz.reverb.actualserviceisolated",
        "app.smallthingz.reverb.captureboundaryisolated"])
    @Test fun recoveryRetiresAlreadyWitnessedPolicyDropoutBeforeDelayedDelivery() {
        Fixture(RuntimeEnvironment.getApplication()).use { fixture ->
            val policy = HeldPolicy()
            fixture.input.policy = policy
            fixture.create()
            fixture.startCapture()
            fixture.fenceWriter() // Start activation completes after the reader is kicked.
            val historyBeforeDelivery = withHeldPolicyDelivery(fixture, policy) {
                fixture.input.returnFirstRead.countDown()
                fixture.replacement.firstReadEntered.awaitOrFail("Recovery did not replace the old input")
                policy.closed.awaitOrFail("Recovery did not close the old subscription")
                // Retirement must persist the witness without waiting for its callback.
                val observation = fixture.history().single()
                assertEquals(CaptureInputObservationReason.POLICY_SILENCED.description, observation.description)
                assertEquals(HeldPolicy.WALL_MILLIS, observation.occurredAtMillis)
                assertEquals(-1L, observation.resumedAtMillis)
                fixture.replacement.returnFirstRead.countDown()
                fixture.replacement.endReadEntered.awaitOrFail("Replacement did not produce PCM")
                fixture.awaitWriter("Replacement PCM did not reach storage") {
                    fixture.captureIo.currentInput()?.processedFrames == 256L
                }
                val history = fixture.history()
                assertEquals(2, history.size)
                assertEquals(observation, history.single {
                    it.description == CaptureInputObservationReason.POLICY_SILENCED.description
                })
                assertEquals(1, history.count {
                    it.description == CaptureInputObservationReason.INPUT_RESTARTED.description
                })
                history
            }
            assertArrayEquals(packet(0) + packet(256) + packet(512), readPcm(fixture.store))
            // Delivering an old owner's callback after successor progress must not
            // duplicate the witness, invent restoration, or retire the new input.
            assertEquals(historyBeforeDelivery, fixture.history())
            assertSame(fixture.replacement, fixture.captureIo.currentInput()?.record)
            assertEquals(0, fixture.replacement.releases)
        }
    }

    @Config(instrumentedPackages = ["app.smallthingz.reverb.inputrecoveryisolated",
        "app.smallthingz.reverb.incidentcontextisolated", "app.smallthingz.reverb.retentionreloadisolated"])
    @Test fun stopSealsReplacementPolicyWitnessBeforeItsDelayedCallback() {
        Fixture(RuntimeEnvironment.getApplication()).use { fixture ->
            val policy = HeldPolicy()
            fixture.replacement.policy = policy
            fixture.create()
            fixture.startCapture()
            fixture.input.returnFirstRead.countDown()
            fixture.replacement.firstReadEntered.awaitOrFail("Replacement read did not start")
            fixture.fenceWriter()
            policy.elapsedMillis = android.os.SystemClock.elapsedRealtime()
            val historyBeforeDelivery = withHeldPolicyDelivery(fixture, policy) {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(250L, TimeUnit.MILLISECONDS)
                assertTrue(fixture.service.disableListening().accepted)
                fixture.replacement.returnFirstRead.countDown()
                fixture.awaitWriter("Stop did not retire the replacement with a held policy callback") {
                    fixture.captureIo.currentInput() == null &&
                        serviceField(fixture.service, "pendingKnownCaptureStop") == null
                }
                policy.closed.awaitOrFail("Stop did not close the policy subscription")
                fixture.history().also { history ->
                    val observation = history.single()
                    assertEquals(CaptureInputObservationReason.POLICY_SILENCED.description, observation.description)
                    assertEquals(HeldPolicy.WALL_MILLIS, observation.occurredAtMillis)
                    assertEquals(HeldPolicy.WALL_MILLIS + 250L, observation.resumedAtMillis)
                }
            }
            assertEquals(historyBeforeDelivery, fixture.history())
            assertArrayEquals(packet(0) + packet(256), readPcm(fixture.store))
            assertEquals(512, fixture.replacement.returnedBytes)
            assertEquals(1, fixture.input.releases)
            assertEquals(1, fixture.replacement.releases)
            assertEquals(2, fixture.service.inputCreations)
            assertFalse(getRecorderPreferences(fixture.app).getBoolean(PrefKey.AUDIO_MEMORY_ENABLED, true))
            assertFalse(java.io.DataInputStream(File(fixture.app.noBackupFilesDir,
                "recording-session.bin").inputStream()).use(RecordingIncidentStore::readSessionPayload).armed)
        }
    }

    private fun <T> withHeldPolicyDelivery(fixture: Fixture, policy: HeldPolicy, work: () -> T): T {
        val callback = FutureTask { policy.emitSilenced() }
        val callbackThread = Thread(callback, "held-policy-callback")
        // Registration precedes start and remains until Fixture.close: a bounded failed
        // join must never relinquish the callback's access to Service/files/global state.
        fixture.ownPolicyCallback(policy, callbackThread)
        var primaryFailure: Throwable? = null
        try {
            callbackThread.start()
            policy.witnessed.awaitOrFail("Policy callback did not retain its witness")
            return work()
        } catch (error: Throwable) {
            primaryFailure = error
            throw error
        } finally {
            policy.deliver.countDown()
            var cleanupFailure: Throwable? = null
            try { joinThread(callbackThread) }
            catch (error: Throwable) { cleanupFailure = error }
            // Future completion alone is not thread termination. Read its result only
            // after joining; never cancel the Future as a substitute for worker exit.
            try { if (callback.isDone) callback.get(0, TimeUnit.MILLISECONDS) }
            catch (error: Throwable) {
                val earlier = cleanupFailure
                if (earlier == null) cleanupFailure = error else if (earlier !== error) earlier.addSuppressed(error)
            }
            cleanupFailure?.let { error ->
                val primary = primaryFailure
                if (primary == null) throw error else if (primary !== error) primary.addSuppressed(error)
            }
        }
    }

    private fun exerciseSupersededRecovery(failConstruction: Boolean) {
        Fixture(RuntimeEnvironment.getApplication()).use { fixture ->
            // The stale attempt has distinct bytes: even one wrongly admitted packet
            // cannot hide in the old prefix or the genuinely new capture session.
            val stale = ReadSequence(listOf(packet(4_096)), failAtEnd = false)
            val successor = ReadSequence(listOf(packet(8_192)), failAtEnd = false)
            fixture.useReplacements(listOf(stale, successor))
            val constructing = CountDownLatch(1)
            val returnConstruction = CountDownLatch(1)
            fixture.service.beforeReplacement = {
                constructing.countDown()
                check(returnConstruction.await(WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                    "Old replacement construction was not released"
                }
                if (failConstruction) throw IOException("Old replacement construction failed after a newer Start")
            }
            fixture.create()
            fixture.startCapture()
            fixture.input.returnFirstRead.countDown()
            try {
                constructing.awaitOrFail("Recovery did not enter replacement construction")
                assertArrayEquals(packet(0) + packet(256), readPcm(fixture.store))
                assertEquals(1, fixture.input.releases)
                assertTrue(fixture.service.disableListening().accepted)
                assertTrue(fixture.service.enableListening(ReverbService.BufferSlot.LOOPING).accepted)
                assertEquals(Service.START_STICKY,
                    fixture.service.onStartCommand(checkNotNull(fixture.service.captureStart), 0, 2))
            } finally {
                returnConstruction.countDown()
            }
            successor.firstReadEntered.awaitOrFail("The newer Start never acquired an input")
            fixture.fenceWriter()
            val current = checkNotNull(fixture.captureIo.currentInput())
            assertSame(successor, current.record)
            assertEquals(3, fixture.service.inputCreations)
            assertEquals(if (failConstruction) 0 else 1, stale.releases)
            assertEquals("An unowned replacement must never read", 1L, stale.firstReadEntered.count)
            assertNull(serviceField(fixture.service, "pendingKnownCaptureStop"))
            assertTrue("A superseded failure must not become a restart/interruption", fixture.history().isEmpty())
            successor.returnFirstRead.countDown()
            successor.endReadEntered.awaitOrFail("The newer input did not return PCM")
            fixture.awaitWriter("The newer input's PCM was not consumed") { current.processedFrames == 256L }
            assertArrayEquals(packet(0) + packet(256) + packet(8_192), readPcm(fixture.store))
            assertEquals(ReverbService.STATE_LISTENING, serviceField(fixture.service, "state"))
            assertTrue(getRecorderPreferences(fixture.app).getBoolean(PrefKey.AUDIO_MEMORY_ENABLED, false))
            val marker = File(fixture.app.noBackupFilesDir, "recording-session.bin")
            val armed = java.io.DataInputStream(marker.inputStream()).use(RecordingIncidentStore::readSessionPayload)
            assertTrue(armed.armed)
            assertTrue(fixture.history().isEmpty())
            assertTrue(fixture.service.disableListening().accepted)
            successor.releaseReads()
            fixture.awaitWriter("The successor Stop did not retire its exact input") {
                fixture.captureIo.currentInput() == null && serviceField(fixture.service, "pendingKnownCaptureStop") == null
            }
            assertEquals(1, successor.releases)
            assertEquals(armed.copy(armed = false),
                java.io.DataInputStream(marker.inputStream()).use(RecordingIncidentStore::readSessionPayload))
            assertArrayEquals(packet(0) + packet(256) + packet(8_192), readPcm(fixture.store))
            assertTrue(fixture.history().isEmpty())
        }
    }

    private fun exerciseRestartBudget(withProgress: Boolean) {
        Fixture(RuntimeEnvironment.getApplication()).use { fixture ->
            fun emptyFailure() = ReadSequence(listOf(ByteArray(0)), failAtEnd = true)
            val replacements = if (withProgress) listOf(emptyFailure(), emptyFailure(),
                ReadSequence(listOf(packet(512)), failAtEnd = true), emptyFailure(), emptyFailure(), emptyFailure())
                else List(3) { emptyFailure() }
            fixture.useReplacements(replacements)
            fixture.create()
            fixture.startCapture()
            val original = checkNotNull(fixture.captureIo.currentInput())
            fixture.input.returnFirstRead.countDown()
            replacements.forEachIndexed { index, replacement ->
                fixture.awaitWriter("Replacement $index did not start", advanceEmptyReadRetries = true) {
                    replacement.firstReadEntered.count == 0L
                }
                assertEquals("A blocked native read is not progress", index + 2, fixture.service.inputCreations)
                val hasConsumedProgress = withProgress && index > 2
                assertArrayEquals(packet(0) + packet(256) +
                    if (hasConsumedProgress) packet(512) else ByteArray(0), readPcm(fixture.store))
                assertEquals(if (hasConsumedProgress) 1 else 0, fixture.history().count {
                    it.description == CaptureInputObservationReason.INPUT_RESTARTED.description
                })
                replacement.returnFirstRead.countDown()
            }
            fixture.awaitWriter("No-progress recovery did not fail closed", advanceEmptyReadRetries = true) {
                serviceField(fixture.service, "durableListeningIntentEnabled") == false &&
                    serviceField(fixture.service, "audioRecord") == null
            }
            assertEquals(1 + replacements.size, fixture.service.inputCreations)
            assertTrue(original.storage.ring.isDrained())
            assertEquals(512L, original.processedFrames)
            assertEquals(1, fixture.input.releases)
            replacements.forEach { assertEquals(1, it.releases) }
            assertArrayEquals(packet(0) + packet(256) + if (withProgress) packet(512) else ByteArray(0),
                readPcm(fixture.store))
            assertFalse(getRecorderPreferences(fixture.app).getBoolean(PrefKey.AUDIO_MEMORY_ENABLED, true))
            val history = fixture.history()
            val restarts = history.filter { it.description == CaptureInputObservationReason.INPUT_RESTARTED.description }
            assertEquals(if (withProgress) 1 else 0, restarts.size)
            if (withProgress) assertEquals((original.failure as NativeReadFailure).observedAtMillis,
                restarts.single().occurredAtMillis)
            assertEquals("Capture stopped after audio input failure",
                history.single { it.kind == RecordingIncidentKind.UNEXPECTED_SHUTDOWN }.description)
            val marker = File(fixture.app.noBackupFilesDir, "recording-session.bin")
            if (marker.exists()) assertFalse(java.io.DataInputStream(marker.inputStream()).use(
                RecordingIncidentStore::readSessionPayload).armed)
            assertEquals(history, fixture.history())
        }
    }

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
                fixture.replacement.firstReadEntered.awaitOrFail("Replacement native read did not start")
                assertArrayEquals(prefix, readPcm(fixture.store))
                assertTrue("Installing a replacement without PCM must not report recovery", fixture.history().isEmpty())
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
        internal var replacementFactory: ((Int) -> ReadSequence)? = null
        internal val callbackAssertion = AtomicReference<AssertionError?>()
        @Volatile internal var inputCreations = 0
            private set
        internal var captureStart: Intent? = null
            private set

        override fun checkSelfPermission(permission: String): Int =
            if (permission == Manifest.permission.RECORD_AUDIO) PackageManager.PERMISSION_GRANTED
            else super.checkSelfPermission(permission)

        override fun startForegroundService(intent: Intent): ComponentName {
            check(intent.action == null)
            captureStart = Intent(intent)
            return checkNotNull(intent.component)
        }

        override fun createAudioRecord(): CaptureAudioInput {
            val attempt = ++inputCreations
            if (attempt == 2) {
                try { beforeReplacement() } catch (error: AssertionError) {
                    // Keep callback oracles on the test thread; killing the writer would
                    // otherwise turn the useful failure into an unrelated fence timeout.
                    callbackAssertion.compareAndSet(null, error)
                    throw IOException("Replacement callback assertion failed", error)
                }
            }
            if (attempt > 1 && replacementFactory != null) return checkNotNull(replacementFactory).invoke(attempt - 2)
            return when (attempt) {
                1 -> input
                2 -> replacement
                else -> error("Recovery unexpectedly created a third input")
            }
        }
    }

    internal class ReadSequence(private val packets: List<ByteArray>, private val failAtEnd: Boolean) : CaptureAudioInput {
        var policy: HeldPolicy? = null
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
        @Volatile var returnedBytes = 0
            private set
        val released: Boolean get() = releases == 1
        override val state: Int get() = AudioRecord.STATE_INITIALIZED
        override val recordingState: Int get() = if (recording) AudioRecord.RECORDSTATE_RECORDING
            else AudioRecord.RECORDSTATE_STOPPED
        override fun startRecording() { recording = true }
        override fun observeClientSilencing(onState: (Boolean?, Long) -> Unit,
            onFailure: (Exception) -> Unit, onCallbackStateChanged: () -> Unit,
            onDropoutsAvailable: () -> Unit): CapturePolicySubscription? =
            policy?.subscribe(onState, onFailure, onCallbackStateChanged, onDropoutsAvailable)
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
            returnedBytes += packet.size
            return packet.size
        }
        override fun stop() { recording = false }
        override fun release() { check(++releases == 1) }
        fun releaseReads() { finishRead.countDown(); returnFirstRead.countDown() }
    }

    /** Pause only callback delivery; the production witness has already accepted the mute. */
    internal class HeldPolicy {
        var elapsedMillis = 100L
        val witnessed = CountDownLatch(1)
        val deliver = CountDownLatch(1)
        val closed = CountDownLatch(1)
        private lateinit var witnesses: CapturePolicyWitnesses
        fun subscribe(onState: (Boolean?, Long) -> Unit, onFailure: (Exception) -> Unit,
            onCallbackStateChanged: () -> Unit, onDropoutsAvailable: () -> Unit): CapturePolicySubscription {
            witnesses = CapturePolicyWitnesses(execute = { it() }, snapshot = { false to 1L },
                deliver = { onState(true, it) }, failed = onFailure,
                callbackStateChanged = onCallbackStateChanged,
                dropoutsAvailable = {
                    if (witnesses.callbackSilenced == true) {
                        witnessed.countDown()
                        check(deliver.await(30, TimeUnit.SECONDS)) { "Policy callback was not released" }
                    }
                    onDropoutsAvailable()
                })
            return object : CapturePolicySubscription {
                override val callbackSilenced: Boolean? get() = witnesses.callbackSilenced
                override fun pollDropout(): CapturePolicyDropout? = witnesses.pollDropout()
                override fun sealDropouts(endedAtElapsedMillis: () -> Long) = witnesses.sealDropouts(endedAtElapsedMillis)
                override fun activate() = witnesses.activate()
                override fun close() { witnesses.close(); closed.countDown() }
            }
        }
        fun emitSilenced() = witnesses.observe(true, WALL_MILLIS, elapsedMillis)
        companion object { const val WALL_MILLIS = 10_000L }
    }

    private class Fixture(val app: Application) : AutoCloseable {
        private val noBackup = app.noBackupFilesDir
        private val root = checkNotNull(app.filesDir.parentFile).toPath().toAbsolutePath().normalize()
        private val preferences = getRecorderPreferences(app)
        private val originalPid = Process.myPid()
        private val controller = Robolectric.buildService(SyntheticService::class.java)
        val input = ReadSequence(listOf(packet(0), packet(256)), failAtEnd = true)
        val replacement = ReadSequence(listOf(packet(512)), failAtEnd = false)
        private var extraInputs = emptyList<ReadSequence>()
        val service = controller.get().apply {
            input = this@Fixture.input
            replacement = this@Fixture.replacement
        }
        private var ownsFixture = false
        private var createCalled = false
        private val policyCallbacks = mutableListOf<Pair<HeldPolicy, Thread>>()

        fun ownPolicyCallback(policy: HeldPolicy, thread: Thread) {
            check(ownsFixture)
            policyCallbacks += policy to thread
        }

        fun useReplacements(inputs: List<ReadSequence>) {
            check(!createCalled)
            extraInputs = inputs
            service.replacementFactory = { index -> inputs.getOrNull(index)
                ?: throw IOException("Recovery exceeded the fixture replacement budget") }
        }

        fun startCapture() {
            assertTrue(service.enableListening(ReverbService.BufferSlot.LOOPING).accepted)
            assertEquals(Service.START_STICKY, service.onStartCommand(checkNotNull(service.captureStart), 0, 1))
            input.firstReadEntered.awaitOrFail("Initial native read did not start")
        }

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

        private fun <T> onWriter(timeoutNanos: Long = TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS), work: () -> T): T {
            service.callbackAssertion.getAndSet(null)?.let { throw it }
            val handler = serviceField(service, "audioHandler") as Handler
            val task = FutureTask(java.util.concurrent.Callable { work() })
            check(handler.post(task)) { "Service writer rejected the fixture fence" }
            try {
                val result = task.get(timeoutNanos, TimeUnit.NANOSECONDS)
                service.callbackAssertion.getAndSet(null)?.let { throw it }
                return result
            } catch (error: Throwable) {
                val assertion = service.callbackAssertion.getAndSet(null)
                if (assertion != null) {
                    if (assertion !== error) assertion.addSuppressed(error)
                    throw assertion
                }
                throw error
            } finally {
                if (!task.isDone) {
                    task.cancel(false)
                    handler.removeCallbacks(task)
                }
            }
        }

        fun awaitWriter(message: String, advanceEmptyReadRetries: Boolean = false, done: () -> Boolean) {
            val deadline = hostNanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MILLIS)
            val pause = CountDownLatch(1)
            while (true) {
                val remaining = deadline - hostNanoTime()
                if (remaining <= 0L) throw AssertionError(message)
                try {
                    if (onWriter(remaining, done)) return
                } catch (error: TimeoutException) {
                    throw AssertionError(message, error)
                }
                // PAUSED mode also freezes delayed native zero-read retries. Drive only
                // those cases; never idle a reader looper into its blocking fake read.
                if (advanceEmptyReadRetries) org.robolectric.shadows.ShadowSystemClock.advanceBy(20L, TimeUnit.MILLISECONDS)
                pause.await(minOf(TimeUnit.MILLISECONDS.toNanos(10L),
                    (deadline - hostNanoTime()).coerceAtLeast(0L)), TimeUnit.NANOSECONDS)
            }
        }

        val captureIo: CaptureIoCoordinator get() = serviceField(service, "captureIo") as CaptureIoCoordinator
        val store: PersistentAudioChunkStore get() =
            serviceField(service, "loopingAudioChunkStore") as PersistentAudioChunkStore

        fun history(awaitWriterFence: Boolean = true): List<RecordingIncident> {
            if (awaitWriterFence) fenceWriter()
            awaitJobs(children(RecordingIncidentStore, "observationMutationScope"), "Observation persistence")
            awaitJobs(children(RecordingIncidentStore, "historyMutationScope"), "History persistence")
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

            policyCallbacks.forEach { (policy, _) -> policy.deliver.countDown() }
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
                extraInputs.forEach { it.releaseReads() }
            }

            var drained = true
            fun drain(block: () -> Unit) {
                if (!cleanup(block)) drained = false
            }
            // Include callbacks even when their local finally already timed out. Only
            // this terminal owner may decide whether the fixture can be relinquished.
            policyCallbacks.forEach { (_, thread) -> drain { joinThread(thread) } }
            if (createCalled) {
                val writer = serviceField(service, "audioThread") as HandlerThread?
                val reader = (serviceField(service, "captureIo") as CaptureIoCoordinator?)?.currentInput()?.thread
                drain { controller.destroy() }
                drain { joinThread(writer) }
                drain { joinThread(reader) }
                drain { joinThread(input.reader) }
                drain { joinThread(replacement.reader) }
                extraInputs.forEach { owned ->
                    drain { joinThread(owned.reader) }
                    cleanup { if (owned.reader != null) check(owned.releases == 1) }
                }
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
                            shutdownWorker(it, name, requireAlreadyShutdown = true)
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
                    val notifications = children(DurableSaveNotifications, "scope")
                    notifications.forEach { it.cancel() }
                    awaitJobs(notifications, "Notification cleanup")
                    awaitJobs(children(RecordingIncidentStore, "observationMutationScope"), "Observation cleanup")
                    awaitJobs(children(RecordingIncidentStore, "historyMutationScope"), "History cleanup")
                }
            }

            // Only relinquish the host fixture after its potential file owners have stopped.
            if (drained) {
                drain { JournalHostIoShadow.finishFixture()?.let { throw it } }
                drain { check(ProbeAudioRecordShadow.liveCount() == 0) }
                drain { check(ProbeAudioRecordShadow.created.get() == ProbeAudioRecordShadow.released.get()) }
            }
            if (drained) {
                ProbeAudioRecordShadow.created.set(0)
                ProbeAudioRecordShadow.released.set(0)
                ServiceStateOsShadow.fixtureRoot = null
                ShadowProcess.setPid(originalPid)
                cleanup { check(preferences.edit().clear().commit()) }
                cleanup { check(noBackup.listFiles()?.all { it.deleteRecursively() } == true) }
            } else {
                cleanup { error("Recovery cleanup retained files, PID and globals at $root") }
            }
            failure?.let { throw it }
        }
    }

    private companion object {
        const val WAIT_MILLIS = 8_000L
        const val REJOIN_MILLIS = 2_000L
        // Reflection reaches the JDK native clock without Robolectric rewriting a direct
        // System.nanoTime() call to its frozen PAUSED clock.
        private val hostNanoTimeMethod = System::class.java.getMethod("nanoTime")
        fun hostNanoTime(): Long = hostNanoTimeMethod.invoke(null) as Long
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
            boundedCleanup { attempt ->
                attempt { thread.join(WAIT_MILLIS) }
                if (thread.isAlive) {
                    attempt { error("${thread.name} did not stop; interrupting") }
                    attempt { (thread as? HandlerThread)?.quitSafely() }
                    attempt { thread.interrupt() }
                    attempt { thread.join(REJOIN_MILLIS) }
                    attempt { check(!thread.isAlive) { "${thread.name} survived bounded interrupt/rejoin" } }
                }
            }
        }
        fun shutdownWorker(worker: ExecutorService, name: String, requireAlreadyShutdown: Boolean = false) {
            boundedCleanup { attempt ->
                if (requireAlreadyShutdown) attempt { check(worker.isShutdown) { "$name was not shut down by Service" } }
                attempt { worker.shutdown() }
                attempt { check(worker.awaitTermination(WAIT_MILLIS, TimeUnit.MILLISECONDS)) { "$name did not stop" } }
                if (!worker.isTerminated) {
                    attempt {
                        val discarded = worker.shutdownNow()
                        check(discarded.isEmpty()) { "$name discarded ${discarded.size} owned cleanup tasks" }
                    }
                    attempt {
                        check(worker.awaitTermination(REJOIN_MILLIS, TimeUnit.MILLISECONDS)) {
                            "$name survived bounded interrupt/rejoin"
                        }
                    }
                }
            }
        }
        fun boundedCleanup(work: (attempt: (() -> Unit) -> Unit) -> Unit) {
            var failure: Throwable? = null
            var restoreInterrupt = Thread.interrupted()
            fun attempt(action: () -> Unit) {
                try { action() } catch (error: Throwable) {
                    if (error is InterruptedException) restoreInterrupt = true
                    val primary = failure
                    if (primary == null) failure = error else if (primary !== error) primary.addSuppressed(error)
                }
            }
            try {
                if (restoreInterrupt) attempt { throw InterruptedException("Recovery cleanup began interrupted") }
                work(::attempt)
            } finally {
                if (restoreInterrupt) Thread.currentThread().interrupt()
            }
            failure?.let { throw it }
        }
        fun field(type: Class<*>, name: String) = type.getDeclaredField(name).apply { isAccessible = true }
        fun serviceField(service: ReverbService, name: String): Any? = field(ReverbService::class.java, name).get(service)
        fun children(owner: Any, scopeField: String): List<Job> {
            val scope = field(owner.javaClass, scopeField).get(owner) as CoroutineScope
            return checkNotNull(scope.coroutineContext[Job]).children.toList()
        }
        fun awaitJobs(jobs: List<Job>, operation: String) {
            // Java's timed latch uses real host time even when Robolectric freezes
            // coroutine/Android clocks. No helper thread can outlive a timed-out wait.
            val completed = CountDownLatch(jobs.size)
            val registrations = jobs.map { it.invokeOnCompletion { completed.countDown() } }
            try {
                completed.awaitOrFail("$operation did not finish within the host-time budget")
            } finally {
                registrations.forEach { it.dispose() }
            }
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
