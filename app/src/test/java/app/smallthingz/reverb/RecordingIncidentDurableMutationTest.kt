package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.ContextWrapper
import android.os.Process
import android.os.SystemClock
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowActivityManager
import org.robolectric.shadows.ShadowProcess
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [JournalHostIoShadow::class])
class RecordingIncidentDurableMutationTest {
    @get:Rule val directory = TemporaryFolder()
    private lateinit var context: Context
    private lateinit var history: File
    private val store = RecordingIncidentStore
    private val original = RecordingIncident(occurredAtMillis = 10_000, pid = 42,
        processStartedAtMillis = 1_000, captureArmedAtMillis = 9_000)

    @Before fun setUp() {
        val root = directory.root.canonicalFile
        context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = root
        }
        history = File(root, "recording-incidents.bin")
        check(ServiceStateOsShadow.fixtureRoot == null)
        JournalHostIoShadow.reset()
        ServiceStateOsShadow.fixtureRoot = root.toPath()
    }

    @After fun tearDown() {
        try {
            JournalHostIoShadow.finishFixture()?.let { throw it }
        } finally {
            ServiceStateOsShadow.fixtureRoot = null
        }
    }

    @Test fun sameTimestampShutdownFromAnotherProcessSurvivesIndividualMutations() {
        val partial = original.copy(captureArmedAtMillis = -1)
        val reused = original.copy(processStartedAtMillis = 2_000)
        val reusedPartial = reused.copy(captureArmedAtMillis = -1)
        for ((captured, stored) in listOf(
            partial to reused, original to reusedPartial, partial to reusedPartial,
            partial.copy(pid = 0) to reused, original to reusedPartial.copy(pid = 0),
            partial to partial.copy(pid = 43),
        )) {
            seed(stored)
            val before = history.readBytes()
            mutate { store.toggleIncidentAcknowledgedInBackground(context, captured) }
            assertArrayEquals(before, history.readBytes())
            mutate { store.deleteIncidentInBackground(context, captured) }
            assertArrayEquals(before, history.readBytes())
        }
    }

    @Test fun sameTimestampConflictDoesNotHideTheOneCompatibleEnrichedShutdown() {
        val captured = original.copy(captureArmedAtMillis = -1)
        val reused = original.copy(processStartedAtMillis = 2_000)
        seed(reused, original)
        mutate { store.deleteIncidentInBackground(context, captured) }
        assertEquals(listOf(reused, original.copy(acknowledgedAtMillis = Long.MIN_VALUE)), rows())
    }

    @Test fun bulkDeletionOfShutdownSnapshotSkipsReusedPidAndDeletesTheValidTarget() {
        val captured = original.copy(captureArmedAtMillis = -1)
        val replacement = captured.copy(processStartedAtMillis = 2_000)
        val valid = original.copy(occurredAtMillis = 15_000, captureArmedAtMillis = 14_000)
        val later = valid.copy(occurredAtMillis = 18_000, captureArmedAtMillis = 17_000)
        seed(replacement, valid, later)
        mutate { store.deleteIncidentsInBackground(context, listOf(captured, valid)) }
        assertEquals(listOf(replacement, valid.copy(acknowledgedAtMillis = Long.MIN_VALUE), later), rows())
    }

    @Test fun timestampOnlyV1AndEnrichedReferencesCanMutateEachOthersRows() {
        DataOutputStream(history.outputStream()).use { output ->
            output.writeInt(0x52494831)
            output.writeByte(1)
            output.writeShort(1)
            output.writeByte(RecordingIncidentKind.UNEXPECTED_SHUTDOWN.storageCode.toInt())
            output.writeLong(original.occurredAtMillis)
        }
        val legacy = rows().single()
        assertEquals(RecordingIncident(original.occurredAtMillis), legacy)
        mutate { store.toggleIncidentAcknowledgedInBackground(context, original) }
        val acknowledged = rows().single()
        assertTrue(acknowledged.acknowledged)
        assertEquals(legacy, acknowledged.copy(acknowledgedAtMillis = 0))

        seed(original)
        mutate { store.deleteIncidentInBackground(context, legacy) }
        assertEquals(listOf(original.copy(acknowledgedAtMillis = Long.MIN_VALUE)), rows())
    }

    @Test fun incompleteIdentifiersAndLaterSessionEvidenceRemainMutable() {
        val partialStart = original.copy(processStartedAtMillis = -1, captureArmedAtMillis = -1)
        val partialPid = original.copy(pid = 0, captureArmedAtMillis = -1)
        val enriched = original.copy(occurredAtMillis = 10_500, description = "exit evidence")
        for ((captured, stored) in listOf(
            partialStart to original, original to partialStart, partialPid to original, original to partialPid,
            original.copy(processStartedAtMillis = -1) to enriched,
        )) {
            seed(stored)
            mutate { store.toggleIncidentAcknowledgedInBackground(context, captured) }
            val acknowledged = rows().single()
            assertTrue(acknowledged.acknowledged)
            assertEquals(stored, acknowledged.copy(acknowledgedAtMillis = 0))
            mutate { store.deleteIncidentsInBackground(context, listOf(captured)) }
            assertEquals(listOf(stored.copy(acknowledgedAtMillis = Long.MIN_VALUE)), rows())
        }
    }

    @Test fun recoveredExitAtTheSameTickAsAnotherProcessCreatesASeparateShutdown() {
        val older = original.copy(captureArmedAtMillis = -1, description = "earlier shutdown", acknowledgedAtMillis = 11_000)
        seed(older)
        addCrashExit()
        replayPendingExit()

        val persisted = rows()
        assertEquals(2, persisted.size)
        assertEquals(older, persisted.single { it.processStartedAtMillis == older.processStartedAtMillis })
        val recovered = persisted.single { it.processStartedAtMillis == 2_000L }
        assertRecoveredExit(recovered)
        assertEquals(0L, recovered.acknowledgedAtMillis)
        assertFalse(recordingIncidentReferenceMatches(older, recovered.copy(captureArmedAtMillis = -1)))
    }

    @Test fun replayWithAReusedPidDoesNotInheritAnOlderShutdownTombstone() {
        val deleted = original.copy(captureArmedAtMillis = -1, acknowledgedAtMillis = Long.MIN_VALUE)
        seed(deleted)
        // Keep the old capture's independent replay owner live during compaction.
        val active = File(context.noBackupFilesDir, "recording-session.bin")
        DataOutputStream(active.outputStream()).use { store.writeSessionPayload(it, marker(deleted.processStartedAtMillis)) }
        addCrashExit()
        replayPendingExit()
        val persisted = rows()
        assertEquals(listOf(deleted), persisted.filter { it.deleted })
        val visible = persisted.single { !it.deleted }
        assertRecoveredExit(visible)
        assertEquals(0L, visible.acknowledgedAtMillis)

        val settled = history.readBytes()
        replayPendingExit()
        assertArrayEquals(settled, history.readBytes())
    }

    @Test fun recoveredExitEnrichesCompatibleLegacyRowsAndPreservesTheirDisposition() {
        addCrashExit()
        for (disposition in listOf(11_000L, Long.MIN_VALUE)) {
            seed(RecordingIncident(original.occurredAtMillis, acknowledgedAtMillis = disposition))
            replayPendingExit()
            val enriched = rows().single()
            assertRecoveredExit(enriched)
            assertEquals(disposition, enriched.acknowledgedAtMillis)
        }
    }

    @Test
    @Config(instrumentedPackages = ["app.smallthingz.reverb.incidentcontextisolated"])
    fun equalTickObservationAdmissionsAndMutationsUseTheirProcessAndObservationId() {
        val previousPid = Process.myPid()
        try {
            // Match the process identity used by the incident-recovery Robolectric sandbox.
            ShadowProcess.setPid(4242)
            val start = Process.getStartElapsedRealtime()
            ShadowSystemClock.advanceBy((start - SystemClock.elapsedRealtime()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            repeat(2) {
                mutate {
                    assertTrue(store.recordCaptureInputObservation(context, original.occurredAtMillis,
                        CaptureInputObservationReason.INPUT_RESTARTED))
                }
            }
            val admissions = rows()
            assertEquals(2, admissions.size)
            val (first, second) = admissions
            assertEquals(RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION, first.kind)
            assertEquals(first.copy(observationId = second.observationId), second)
            assertTrue(first.observationId > 0 && second.observationId > 0 && first.observationId != second.observationId)
            val before = history.readBytes()
            mutate { store.deleteIncidentInBackground(context, first.copy(processStartedAtMillis = first.processStartedAtMillis + 1)) }
            assertArrayEquals(before, history.readBytes())
            mutate { store.deleteIncidentInBackground(context, first.copy(occurredAtMillis = original.occurredAtMillis + 1)) }
            assertEquals(listOf(first.copy(acknowledgedAtMillis = Long.MIN_VALUE), second), rows())
        } finally {
            ShadowProcess.setPid(previousPid)
        }
    }

    private fun marker(processStart: Long) = ActiveRecordingSessionMarker(
        armed = true, pid = original.pid, processStartElapsedRealtimeMillis = processStart,
        armedAtMillis = original.captureArmedAtMillis, armedElapsedRealtimeMillis = original.captureArmedAtMillis,
        packageLastUpdateTimeMillis = 0, bootCount = 1,
    )

    private fun addCrashExit() {
        val manager = context.getSystemService(ActivityManager::class.java)
        Shadow.extract<ShadowActivityManager>(manager).addApplicationExitInfo(
            ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setPid(original.pid).setProcessName(context.packageName).setTimestamp(original.occurredAtMillis)
                .setReason(ApplicationExitInfo.REASON_CRASH).setStatus(17).setDescription("recovered crash").build()
        )
    }

    private fun replayPendingExit() {
        val pending = File(context.noBackupFilesDir, "recording-incident-pending.bin")
        DataOutputStream(pending.outputStream()).use {
            store.writePendingSessionsPayload(it, listOf(PendingRecordingSession(marker(2_000), endedByMillis = 12_000)))
        }
        assertFalse(store.retryPendingCaptureExitEvidence(context))
        assertFalse(pending.exists())
    }

    private fun assertRecoveredExit(row: RecordingIncident) {
        assertEquals(RecordingIncidentKind.UNEXPECTED_SHUTDOWN, row.kind)
        assertEquals(original.occurredAtMillis, row.occurredAtMillis)
        assertEquals(original.pid, row.pid)
        assertEquals(2_000L, row.processStartedAtMillis)
        assertEquals(original.captureArmedAtMillis, row.captureArmedAtMillis)
        assertEquals(ApplicationExitInfo.REASON_CRASH, row.exitReason)
        assertEquals(17, row.exitStatus)
        assertEquals("recovered crash", row.description)
    }

    private fun seed(vararg incidents: RecordingIncident) {
        DataOutputStream(history.outputStream()).use { store.writeHistoryPayload(it, incidents.toList()) }
    }

    private fun rows(): List<RecordingIncident> = DataInputStream(history.inputStream()).use {
        readIncidentPayloadExact(it, "persisted mutation test history", store::readHistoryPayload)
    }

    private fun mutate(submit: () -> Unit) {
        val scope = store.javaClass.getDeclaredField("historyMutationScope").apply { isAccessible = true }
            .get(store) as CoroutineScope
        val owner = requireNotNull(scope.coroutineContext[Job])
        val feedback = AppFeedbackCenter.events.value
        // The disk writer takes this monitor. Capture the submitted job even for a successful no-op.
        val job = synchronized(store) {
            val previous = owner.children.toSet()
            submit()
            owner.children.single { it !in previous }
        }
        runBlocking { withTimeout(10_000) { job.join() } }
        assertFalse(job.isCancelled)
        assertEquals(feedback, AppFeedbackCenter.events.value)
    }
}
