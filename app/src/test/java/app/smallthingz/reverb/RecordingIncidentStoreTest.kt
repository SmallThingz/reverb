package app.smallthingz.reverb

import android.app.ApplicationExitInfo
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingIncidentStoreTest {
    @Test
    fun preparedHistory_preservesDetailsAndNewestFirstOrder() {
        val older = RecordingIncident(occurredAtMillis = 1_000L, acknowledgedAtMillis = 2_000L)
        val newer = RecordingIncident(
            occurredAtMillis = 86_401_000L,
            resumedAtMillis = 86_403_000L,
            pid = 42,
            exitReason = ApplicationExitInfo.REASON_CRASH,
            description = "Details",
        )
        val prepared = prepareIncidentHistory(
            listOf(older, newer),
            java.util.Locale.US,
            java.time.ZoneId.of("UTC"),
        )
        assertEquals(listOf(newer, older), prepared.rows.map { it.incident })
        assertEquals("Fri, 2 Jan 1970", prepared.rows.first().date)
        assertTrue(prepared.rows.first().stopSummary.startsWith("Stopped at 12:00:01 AM for "))
        assertTrue(prepared.rows.first().cause.contains("PID 42"))
        assertEquals("Details", prepared.rows.first().description)
        assertTrue(prepared.hasAlert)
        assertFalse(prepareIncidentHistory(listOf(older)).hasAlert)
    }

    @Test
    fun deletedIncident_staysDeletedWhenLateExitEvidenceArrives() {
        val deleted = RecordingIncident(
            occurredAtMillis = 100L,
            acknowledgedAtMillis = Long.MIN_VALUE,
            pid = 42,
            captureArmedAtMillis = 50L,
        )
        val enriched = mergeRecordingIncidentEvidence(
            deleted,
            deleted.copy(acknowledgedAtMillis = 0L, exitReason = ApplicationExitInfo.REASON_CRASH),
        )
        assertTrue(enriched.deleted)
        assertEquals(ApplicationExitInfo.REASON_CRASH, enriched.exitReason)
        assertTrue(toggleRecordingIncidentAcknowledgement(enriched, 200L).deleted)
    }

    @Test
    fun incidentCap_preservesDeletedIdentity() {
        val deleted = RecordingIncident(occurredAtMillis = 1L, acknowledgedAtMillis = Long.MIN_VALUE)
        val visible = RecordingIncident(occurredAtMillis = 2L)
        val appended = appendRecordingIncidentPreservingDeletions(
            listOf(deleted, visible), RecordingIncident(occurredAtMillis = 3L), limit = 2,
        )
        assertTrue(appended.contains(deleted))
        assertTrue(appended.contains(visible))
        assertEquals(2, appended.count { !it.deleted })
    }

    @Test
    fun incidentPayloadExactRead_acceptsExactEof() {
        val input = DataInputStream(ByteArrayInputStream(byteArrayOf(7)))

        val value = readIncidentPayloadExact(input, "incident test") { it.readUnsignedByte() }

        assertEquals(7, value)
    }

    @Test
    fun incidentPayloadExactRead_rejectsTrailingBytes() {
        val input = DataInputStream(ByteArrayInputStream(byteArrayOf(7, 9)))

        val error = org.junit.Assert.assertThrows(IOException::class.java) {
            readIncidentPayloadExact(input, "incident test") { it.readUnsignedByte() }
        }

        assertTrue(error.message.orEmpty().contains("Trailing bytes"))
    }

    @Test
    fun incidentAtomicRollbackFailure_keepsWriteFailurePrimary() {
        val primary = IOException("incident write failed")
        val rollback = IllegalStateException("incident rollback failed")
        var observed: Throwable? = null

        try {
            throwIncidentAtomicWriteFailure(
                primaryFailure = primary,
                committed = false,
                rollback = { throw rollback },
            )
        } catch (error: Throwable) {
            observed = error
        }

        assertSame(primary, observed)
        assertTrue(primary.suppressed.contains(rollback))
    }

    @Test
    fun incidentAtomicPostCommitFailure_neverRollsBackPublishedState() {
        val primary = IOException("incident directory sync failed")
        var rollbackCalled = false
        var observed: Throwable? = null

        try {
            throwIncidentAtomicWriteFailure(
                primaryFailure = primary,
                committed = true,
                rollback = { rollbackCalled = true },
            )
        } catch (error: Throwable) {
            observed = error
        }

        assertSame(primary, observed)
        assertFalse(rollbackCalled)
    }

    private val pendingOwner = PendingRecordingSession(ActiveRecordingSessionMarker(true, 41, 1, 2, 3, 4))

    @Test
    fun everyObservedProcessExitInterruptsAnArmedCapture() {
        listOf(
            ApplicationExitInfo.REASON_UNKNOWN,
            ApplicationExitInfo.REASON_EXIT_SELF,
            ApplicationExitInfo.REASON_SIGNALED,
            ApplicationExitInfo.REASON_LOW_MEMORY,
            ApplicationExitInfo.REASON_CRASH,
            ApplicationExitInfo.REASON_CRASH_NATIVE,
            ApplicationExitInfo.REASON_ANR,
            ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
            ApplicationExitInfo.REASON_PERMISSION_CHANGE,
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
            ApplicationExitInfo.REASON_USER_REQUESTED,
            ApplicationExitInfo.REASON_USER_STOPPED,
            ApplicationExitInfo.REASON_DEPENDENCY_DIED,
            ApplicationExitInfo.REASON_OTHER,
            ApplicationExitInfo.REASON_FREEZER,
            ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE,
            ApplicationExitInfo.REASON_PACKAGE_UPDATED,
            EXIT_REASON_MEMORY_LIMITER,
            EXIT_REASON_ANOMALY,
            999,
        ).forEach { reason ->
            val observed = RecordingIncident(occurredAtMillis = 10, exitReason = reason)
            val effects = mutableListOf<String>()
            assertFalse(resolvePendingCaptureExitEvidence(
                listOf(pendingOwner), { observed },
                { assertSame(observed, it); effects.add("publish") },
                { assertTrue(it.isEmpty()); effects.add("retire") },
            ))
            assertEquals("reason=$reason", listOf("publish", "retire"), effects)
        }
    }

    @Test
    fun missingExitEvidenceStaysPendingInsteadOfPretendingTheStopWasExpected() {
        assertTrue(resolvePendingCaptureExitEvidence(
            listOf(pendingOwner), { null }, { error("missing incident") }, { error("unexpected write") },
        ))
    }

    @Test fun captureSweepKeepsUnmatchedPrefixAndTailInOrder() {
        val owners = List(MAX_PENDING_INCIDENT_SESSIONS) {
            pendingOwner.copy(marker = pendingOwner.marker.copy(pid = it + 1))
        }
        for (first in owners.indices) {
            val resolved = setOf(owners[first], owners.last())
            val published = mutableListOf<Int>()
            var writes = 0
            assertTrue(resolvePendingCaptureExitEvidence(
                owners,
                { if (it in resolved) RecordingIncident(10L, pid = it.marker.pid) else null },
                { published.add(it.pid) },
                {
                    writes++
                    assertEquals(resolved.map { owner -> owner.marker.pid }, published)
                    assertEquals(owners.filterNot { owner -> owner in resolved }, it)
                },
            ))
            assertEquals(1, writes)
        }
    }

    @Test fun processExitReasonsAndSignalsMatchPlatformCodes() {
        for (reason in (-1..20) + listOf(Int.MIN_VALUE, Int.MAX_VALUE)) {
            for (status in (-1..32) + listOf(Int.MIN_VALUE, Int.MAX_VALUE)) {
                val expected = when (reason) {
                    ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE,
                    ApplicationExitInfo.REASON_ANR, ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
                    EXIT_REASON_ANOMALY -> true
                    ApplicationExitInfo.REASON_SIGNALED -> status in listOf(4, 6, 7, 8, 11)
                    else -> false
                }
                assertEquals(expected, RecordingMarkerWire.unexpectedAppExit(reason, status))
            }
        }
    }

    @Test
    fun pendingIncidentQueueFailsClosedBeforeEvidenceWouldBeDropped() {
        assertTrue(pendingIncidentQueueCanAppend(0))
        assertTrue(pendingIncidentQueueCanAppend(MAX_PENDING_INCIDENT_SESSIONS - 1))
        assertFalse(pendingIncidentQueueCanAppend(MAX_PENDING_INCIDENT_SESSIONS))
        assertFalse(pendingIncidentQueueCanAppend(MAX_PENDING_INCIDENT_SESSIONS + 1))
    }

    @Test
    fun processLocalIncidentRetry_bindsOnlyToTheArmedSessionFromThisProcessLifetime() {
        assertTrue(
            processLocalIncidentMarkerMatches(
                armed = true, markerPid = 41, markerProcessStartElapsedRealtimeMillis = 100L,
                markerArmedElapsedRealtimeMillis = 1_000L, expectedPid = 41,
                expectedProcessStartElapsedRealtimeMillis = 100L, stopOccurredAtElapsedRealtimeMillis = 2_000L,
            ),
        )
        assertFalse(
            processLocalIncidentMarkerMatches(
                armed = false, markerPid = 41, markerProcessStartElapsedRealtimeMillis = 100L,
                markerArmedElapsedRealtimeMillis = 1_000L, expectedPid = 41,
                expectedProcessStartElapsedRealtimeMillis = 100L, stopOccurredAtElapsedRealtimeMillis = 2_000L,
            ),
        )
        assertFalse(
            processLocalIncidentMarkerMatches(
                armed = true, markerPid = 40, markerProcessStartElapsedRealtimeMillis = 100L,
                markerArmedElapsedRealtimeMillis = 1_000L, expectedPid = 41,
                expectedProcessStartElapsedRealtimeMillis = 100L, stopOccurredAtElapsedRealtimeMillis = 2_000L,
            ),
        )
        assertFalse(
            processLocalIncidentMarkerMatches(
                armed = true, markerPid = 41, markerProcessStartElapsedRealtimeMillis = 99L,
                markerArmedElapsedRealtimeMillis = 1_000L, expectedPid = 41,
                expectedProcessStartElapsedRealtimeMillis = 100L, stopOccurredAtElapsedRealtimeMillis = 2_000L,
            ),
        )
        assertFalse(
            processLocalIncidentMarkerMatches(
                armed = true, markerPid = 41, markerProcessStartElapsedRealtimeMillis = 100L,
                markerArmedElapsedRealtimeMillis = 2_001L, expectedPid = 41,
                expectedProcessStartElapsedRealtimeMillis = 100L, stopOccurredAtElapsedRealtimeMillis = 2_000L,
            ),
        )
    }

    @Test
    fun externalStopReasonsHaveUsefulIncidentLabels() {
        assertTrue(recordingExitReasonLabel(ApplicationExitInfo.REASON_PACKAGE_UPDATED) == "Package updated")
        assertTrue(recordingExitReasonLabel(ApplicationExitInfo.REASON_USER_REQUESTED) == "User requested stop")
        assertTrue(recordingExitReasonLabel(ApplicationExitInfo.REASON_PERMISSION_CHANGE) == "Permission change")
        assertTrue(recordingExitReasonLabel(ApplicationExitInfo.REASON_OTHER) == "System stop")
    }



    @Test
    fun captureStartSeparatesTransparentRestartFromStaleSameProcessSession() {
        assertTrue(
            captureSessionStartDisposition(false, continuousRestart = false) ==
                CaptureSessionStartDisposition.NEW_SESSION,
        )
        assertTrue(
            captureSessionStartDisposition(true, continuousRestart = true) ==
                CaptureSessionStartDisposition.CONTINUE_SESSION,
        )
        assertTrue(
            captureSessionStartDisposition(true, continuousRestart = false) ==
                CaptureSessionStartDisposition.RESOLVE_INTERRUPTED_SESSION,
        )
    }

    @Test
    fun provisionalIncidentIsEnrichedWhenExitEvidenceArrives() {
        val provisional = RecordingIncident(
            occurredAtMillis = 5_000L,
            resumedAtMillis = 0L,
            exitReason = android.app.ApplicationExitInfo.REASON_UNKNOWN,
            pid = 77,
            captureArmedAtMillis = 1_000L,
            description = "pending",
        )
        val classified = provisional.copy(
            occurredAtMillis = 4_000L,
            resumedAtMillis = 6_000L,
            exitReason = android.app.ApplicationExitInfo.REASON_CRASH,
            description = "crash",
        )
        val merged = mergeRecordingIncidentEvidence(provisional, classified)
        assertTrue(recordingIncidentsShareCaptureSession(provisional, classified))
        assertEquals(4_000L, merged.occurredAtMillis)
        assertEquals(6_000L, merged.resumedAtMillis)
        assertEquals(android.app.ApplicationExitInfo.REASON_CRASH, merged.exitReason)
        assertEquals("crash", merged.description)
    }

    @Test
    fun incidentReferenceSurvivesEvidenceTimestampEnrichment() {
        val provisional = RecordingIncident(
            occurredAtMillis = 10_000L,
            pid = 42,
            captureArmedAtMillis = 9_000L,
        )
        val enriched = provisional.copy(
            occurredAtMillis = 10_500L,
            exitReason = ApplicationExitInfo.REASON_CRASH,
        )
        assertTrue(recordingIncidentReferenceMatches(enriched, provisional))
        assertTrue(recordingIncidentReferenceMatches(provisional, enriched))
        assertFalse(
            recordingIncidentReferenceMatches(
                enriched.copy(captureArmedAtMillis = 8_000L),
                provisional,
            ),
        )
    }

    @Test
    fun incidentReference_sameTimestampCannotOverrideConflictingKnownSessionIdentity() {
        val first = RecordingIncident(
            occurredAtMillis = 10_000L,
            pid = 42,
            processStartedAtMillis = 5_000L,
            captureArmedAtMillis = 9_000L,
        )

        assertFalse(
            recordingIncidentReferenceMatches(
                first.copy(pid = 43),
                first,
            ),
        )
        assertFalse(
            recordingIncidentReferenceMatches(
                first.copy(captureArmedAtMillis = 8_000L),
                first,
            ),
        )
        assertFalse(
            recordingIncidentReferenceMatches(
                first.copy(processStartedAtMillis = 6_000L),
                first,
            ),
        )
    }

    @Test
    fun incidentReference_sameTimestampRemainsLegacyFallbackWhenSessionIdentityMissing() {
        val current = RecordingIncident(
            occurredAtMillis = 10_000L,
            pid = 42,
            processStartedAtMillis = 5_000L,
            captureArmedAtMillis = 9_000L,
        )
        val legacy = current.copy(
            pid = 0,
            processStartedAtMillis = -1L,
            captureArmedAtMillis = -1L,
        )

        assertTrue(recordingIncidentReferenceMatches(legacy, current))
        assertTrue(recordingIncidentReferenceMatches(current, legacy))
    }

    @Test
    fun acknowledgementAndDeletion_preferExactCurrentIdentityOverEqualTimeLegacyRows() {
        val current = RecordingIncident(10_000L, pid = 42,
            processStartedAtMillis = 5_000L, captureArmedAtMillis = 9_000L)
        for (legacyAcknowledged in listOf(0L, Long.MIN_VALUE)) {
            val legacy = RecordingIncident(10_000L, acknowledgedAtMillis = legacyAcknowledged)
            for (rows in listOf(listOf(legacy, current), listOf(current, legacy))) {
                // Mixed legacy/current identity is valid persisted data, not just a synthetic UI list.
                val bytes = ByteArrayOutputStream()
                RecordingIncidentStore.writeHistoryPayload(DataOutputStream(bytes), rows)
                val decoded = DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use {
                    readIncidentPayloadExact(it, "acknowledgment regression", RecordingIncidentStore::readHistoryPayload)
                }
                assertEquals(rows, decoded)
                val checked = checkNotNull(toggleRecordingIncidentAcknowledgementInHistory(decoded, current, 20_000L))
                assertEquals(rows.map { if (it == current) it.copy(acknowledgedAtMillis = 20_000L) else it }, checked)
                assertEquals(rows, toggleRecordingIncidentAcknowledgementInHistory(checked, current, 21_000L))
                val deleted = checkNotNull(markRecordingIncidentsDeleted(decoded, listOf(current)))
                assertEquals(rows.map { if (it == current) it.copy(acknowledgedAtMillis = Long.MIN_VALUE) else it }, deleted)
                assertEquals(rows, decoded) // Neither mutation changes its input snapshot.
            }
        }
    }

    @Test
    fun acknowledgementAndDeletion_rejectAmbiguousLegacyTargets() {
        val legacy = RecordingIncident(10_000L)
        val first = legacy.copy(pid = 42, processStartedAtMillis = 5_000L, captureArmedAtMillis = 9_000L)
        val second = first.copy(pid = 43)
        for (rows in listOf(listOf(first, second), listOf(second, first), listOf(first, first))) {
            assertNull(toggleRecordingIncidentAcknowledgementInHistory(rows, legacy, 20_000L))
            assertNull(markRecordingIncidentsDeleted(rows, listOf(legacy)))
        }
        // Even an exact target is insufficient when two persisted records have that identity.
        assertNull(toggleRecordingIncidentAcknowledgementInHistory(listOf(first, first), first, 20_000L))
        assertNull(markRecordingIncidentsDeleted(listOf(first, first), listOf(first)))
    }

    @Test
    fun acknowledgementAndDeletion_preserveUniqueLegacyAndEnrichedSessionMatches() {
        val legacy = RecordingIncident(10_000L)
        val provisional = legacy.copy(pid = 42, processStartedAtMillis = 5_000L, captureArmedAtMillis = 9_000L)
        val enriched = provisional.copy(occurredAtMillis = 10_500L, exitReason = ApplicationExitInfo.REASON_CRASH)
        for ((stored, target) in listOf(provisional to legacy, legacy to provisional, enriched to provisional)) {
            assertEquals(listOf(stored.copy(acknowledgedAtMillis = 20_000L)),
                toggleRecordingIncidentAcknowledgementInHistory(listOf(stored), target, 20_000L))
            assertEquals(listOf(stored.copy(acknowledgedAtMillis = Long.MIN_VALUE)),
                markRecordingIncidentsDeleted(listOf(stored), listOf(target)))
        }
        val tombstone = enriched.copy(acknowledgedAtMillis = Long.MIN_VALUE)
        assertEquals(listOf(tombstone),
            toggleRecordingIncidentAcknowledgementInHistory(listOf(tombstone), provisional, 20_000L))
    }

    @Test
    fun acknowledgementAndDeletion_rejectConflictingKnownIdentities() {
        val target = RecordingIncident(10_000L, pid = 42,
            processStartedAtMillis = 5_000L, captureArmedAtMillis = 9_000L)
        val observation = target.copy(kind = RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION, observationId = 1L)
        val cases = listOf(
            target.copy(pid = 43) to target,
            target.copy(processStartedAtMillis = 6_000L) to target,
            target.copy(captureArmedAtMillis = 8_000L) to target,
            target.copy(kind = RecordingIncidentKind.UNEXPECTED_ERROR) to target,
            observation.copy(observationId = 2L) to observation,
        )
        for ((stored, requested) in cases) {
            assertNull(toggleRecordingIncidentAcknowledgementInHistory(listOf(stored), requested, 20_000L))
            assertNull(markRecordingIncidentsDeleted(listOf(stored), listOf(requested)))
        }
    }

    @Test
    fun priorProcessExitEvidenceIsBoundedBeforeCurrentProcessStart() {
        assertTrue(exitTimestampBelongsToPriorProcess(10_500L, 10_000L, 11_000L))
        assertTrue(exitTimestampBelongsToPriorProcess(11_000L, 10_000L, 11_000L))
        assertFalse(exitTimestampBelongsToPriorProcess(9_999L, 10_000L, 11_000L))
        assertFalse(exitTimestampBelongsToPriorProcess(11_001L, 10_000L, 11_000L))
    }

    @Test
    fun serviceStopRetry_deduplicatesActualQueueAndSignalsEveryAttempt() {
        val store = RecordingIncidentStore
        val retryType = PendingProcessIncidentRetry::class.java
        val enqueue = store.javaClass.getDeclaredMethod("enqueueServiceStopIncidentRetry", retryType)
            .apply { isAccessible = true }
        val queueField = store.javaClass.getDeclaredField("pendingServiceStopIncidentRetries")
            .apply { isAccessible = true }
        val revisionField = store.javaClass.getDeclaredField("mutableHistoryRevision")
            .apply { isAccessible = true }
        synchronized(store) {
            @Suppress("UNCHECKED_CAST")
            val queue = PendingProcessIncidentRetries::class.java.getDeclaredField("pending")
                .apply { isAccessible = true }
                .get(queueField.get(store)) as MutableList<PendingProcessIncidentRetry>
            @Suppress("UNCHECKED_CAST")
            val revision = revisionField.get(store) as kotlinx.coroutines.flow.MutableStateFlow<Long>
            val originalQueue = queue.toList()
            val originalRevision = revision.value
            try {
                queue.clear()
                val root = File("build/tmp/service-stop-retry-test/owner")
                val first = PendingProcessIncidentRetry(root, 10_000L, "first boundary", 42, 9_000L,
                    occurredAtElapsedRealtimeMillis = 9_500L, publicationEpoch = Any())
                val duplicate = first.copy(occurredAtMillis = 20_000L, description = "later boundary",
                    occurredAtElapsedRealtimeMillis = 19_500L, incident = RecordingIncident(occurredAtMillis = 20_000L))
                val otherPid = first.copy(description = "other pid", expectedPid = 43)
                val otherStart = first.copy(description = "other start", expectedProcessStartElapsedRealtimeMillis = 9_001L)
                val otherRoot = first.copy(root = File("build/tmp/service-stop-retry-test/other-owner"))
                for (retry in listOf(first, duplicate, otherPid, otherStart, otherRoot, first)) {
                    val before = revision.value
                    enqueue.invoke(store, retry)
                    assertEquals(before + 1L, revision.value)
                }
                assertEquals(4, queue.size)
                assertSame(first, queue[0])
                assertSame(otherPid, queue[1])
                assertSame(otherStart, queue[2])
                assertSame(otherRoot, queue[3])
            } finally {
                queue.clear()
                queue.addAll(originalQueue)
                revision.value = originalRevision
            }
        }
    }

    @Test
    fun captureSessionMerge_rejectsDifferentKnownProcessStarts() {
        val first = RecordingIncident(
            occurredAtMillis = 10_000L,
            pid = 42,
            processStartedAtMillis = 5_000L,
            captureArmedAtMillis = 9_000L,
        )
        val reusedPid = first.copy(
            occurredAtMillis = 20_000L,
            processStartedAtMillis = 15_000L,
        )

        assertFalse(recordingIncidentsShareCaptureSession(first, reusedPid))
        assertTrue(recordingIncidentsShareCaptureSession(first, first.copy(occurredAtMillis = 11_000L)))
        assertTrue(
            recordingIncidentsShareCaptureSession(
                first.copy(processStartedAtMillis = -1L),
                first,
            ),
        )
    }

    @Test
    fun provisionalServiceStopMergesLaterExitEvidenceWithoutDuplicatingSession() {
        val provisional = RecordingIncident(
            occurredAtMillis = 10_000L,
            resumedAtMillis = 12_000L,
            acknowledgedAtMillis = 13_000L,
            exitReason = ApplicationExitInfo.REASON_UNKNOWN,
            pid = 42,
            captureArmedAtMillis = 9_000L,
            description = "Recorder service stopped while capture was running",
        )
        val classified = RecordingIncident(
            occurredAtMillis = 10_500L,
            resumedAtMillis = 0L,
            exitReason = ApplicationExitInfo.REASON_PACKAGE_UPDATED,
            exitStatus = 7,
            pid = 42,
            captureArmedAtMillis = 9_000L,
            description = "package updated",
        )

        assertTrue(recordingIncidentsShareCaptureSession(provisional, classified))
        val merged = mergeRecordingIncidentEvidence(provisional, classified)
        assertTrue(merged.exitReason == ApplicationExitInfo.REASON_PACKAGE_UPDATED)
        assertTrue(merged.exitStatus == 7)
        assertTrue(merged.occurredAtMillis == 10_000L)
        assertTrue(merged.resumedAtMillis == 12_000L)
        assertTrue(merged.acknowledgedAtMillis == 13_000L)
        assertTrue(merged.description == "package updated")
    }

    @Test
    fun incidentKindUsesStableByteIdentity() {
        assertTrue(RecordingIncidentKind.UNEXPECTED_SHUTDOWN.storageCode == 1.toByte())
        assertTrue(RecordingIncidentKind.UNEXPECTED_ERROR.storageCode == 2.toByte())
        assertTrue(
            RecordingIncidentKind.fromStorageCode(1) ==
                RecordingIncidentKind.UNEXPECTED_SHUTDOWN,
        )
        assertTrue(
            RecordingIncidentKind.fromStorageCode(2) ==
                RecordingIncidentKind.UNEXPECTED_ERROR,
        )
        assertTrue(RecordingIncidentKind.fromStorageCode(0x7f) == null)
    }

    @Test
    fun unexpectedErrorIncident_isNotCaptureRecoveryAndHasErrorSummary() {
        val incident = RecordingIncident(
            occurredAtMillis = 10_000L,
            resumedAtMillis = 0L,
            kind = RecordingIncidentKind.UNEXPECTED_ERROR,
            pid = 42,
            description = "Range preview: java.lang.IllegalStateException: broken",
        )

        assertFalse(incident.recoveryPending)
        val summary = formatIncidentSummary(
            incident = incident,
            clockFormatter = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss", java.util.Locale.US),
            zone = java.time.ZoneId.of("UTC"),
        )
        assertEquals("Unexpected error at 00:00:10", summary)
        val prepared = prepareIncidentHistory(
            listOf(incident),
            java.util.Locale.US,
            java.time.ZoneId.of("UTC"),
        )
        assertTrue(prepared.rows.single().cause.contains("App error"))
        assertEquals(incident.description, prepared.rows.single().description)
    }

    @Test fun policySummaryShowsOnlyRecordedDurationEvenAcrossLongIntervals() {
        val start = 10_000L
        val incident = RecordingIncident(start, kind = RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION,
            description = CaptureInputObservationReason.POLICY_SILENCED.description)
        val clock = java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss", java.util.Locale.US)
        val zone = java.time.ZoneId.of("UTC")
        assertEquals("Microphone input issue at 00:00:10 · duration unknown", formatIncidentSummary(incident, clock, zone))
        assertEquals("Microphone input issue at 00:00:10 for 1:23",
            formatIncidentSummary(incident.copy(resumedAtMillis = start + 83_000L), clock, zone))
        assertEquals("Microphone input issue at 00:00:10 for 27:01:01",
            formatIncidentSummary(incident.copy(resumedAtMillis = start + 97_261_000L), clock, zone))
    }

    @Test
    fun genericProcessExitRecovery_recordsOnlyCrashLikeUnexpectedReasons() {
        assertTrue(RecordingMarkerWire.unexpectedAppExit(ApplicationExitInfo.REASON_CRASH, 0))
        assertTrue(RecordingMarkerWire.unexpectedAppExit(ApplicationExitInfo.REASON_CRASH_NATIVE, 0))
        assertTrue(RecordingMarkerWire.unexpectedAppExit(ApplicationExitInfo.REASON_ANR, 0))
        assertTrue(RecordingMarkerWire.unexpectedAppExit(ApplicationExitInfo.REASON_INITIALIZATION_FAILURE, 0))
        assertTrue(RecordingMarkerWire.unexpectedAppExit(ApplicationExitInfo.REASON_SIGNALED, 11))
        assertFalse(RecordingMarkerWire.unexpectedAppExit(ApplicationExitInfo.REASON_SIGNALED, 15))
        assertFalse(RecordingMarkerWire.unexpectedAppExit(ApplicationExitInfo.REASON_LOW_MEMORY, 0))
        assertFalse(RecordingMarkerWire.unexpectedAppExit(ApplicationExitInfo.REASON_USER_REQUESTED, 0))
        assertFalse(RecordingMarkerWire.unexpectedAppExit(ApplicationExitInfo.REASON_USER_STOPPED, 0))
        assertFalse(RecordingMarkerWire.unexpectedAppExit(ApplicationExitInfo.REASON_PACKAGE_UPDATED, 0))
    }

    @Test
    fun genericProcessExitRecovery_doesNotDuplicateAlreadyRecordedUncaughtException() {
        val uncaught = RecordingIncident(
            occurredAtMillis = 10_000L,
            kind = RecordingIncidentKind.UNEXPECTED_ERROR,
            pid = 42,
            description = "Uncaught exception on main: java.lang.IllegalStateException: boom",
        )
        val caughtButRecovered = RecordingIncident(
            occurredAtMillis = 10_500L,
            kind = RecordingIncidentKind.UNEXPECTED_ERROR,
            pid = 42,
            description = "Audio visualization analysis: java.lang.IllegalStateException: bad frame",
        )

        assertTrue(unexpectedProcessExitAlreadyRecorded(listOf(uncaught), 42, 10_250L))
        assertFalse(unexpectedProcessExitAlreadyRecorded(listOf(caughtButRecovered), 42, 10_250L))
        assertFalse(unexpectedProcessExitAlreadyRecorded(listOf(uncaught), 43, 10_250L))
        assertFalse(unexpectedProcessExitAlreadyRecorded(listOf(uncaught), 42, 30_000L))
    }

    @Test
    fun unexpectedErrorDescription_capturesSourceTypeMessageLocationAndBoundsLength() {
        val root = IOException("disk exploded")
        val error = IllegalStateException("preview cleanup failed", root).apply {
            stackTrace = arrayOf(
                StackTraceElement("app.smallthingz.reverb.RangeExportAudio", "releaseTrack", "RangeExportAudio.kt", 1168),
            )
        }

        val description = unexpectedErrorIncidentDescription(
            source = "Range preview cleanup",
            error = error,
            maxChars = 160,
        )

        assertTrue(description.startsWith("Range preview cleanup: java.lang.IllegalStateException"))
        assertTrue(description.contains("preview cleanup failed"))
        assertTrue(description.contains("RangeExportAudio.releaseTrack:1168"))
        assertTrue(description.contains("cause java.io.IOException: disk exploded"))
        assertTrue(description.length <= 160)
    }

    @Test
    fun unexpectedErrorDescription_withoutCauseKeepsTheOriginalDescription() {
        val error = IllegalStateException("  standalone  ").apply { stackTrace = emptyArray() }

        assertEquals(
            "Unexpected app error: java.lang.IllegalStateException: standalone",
            unexpectedErrorIncidentDescription("  ", error),
        )
    }

    @Test(timeout = 1_000)
    fun unexpectedErrorDescription_mutualCauseCycleUsesTheLastDistinctCause() {
        val outer = IOException("Outer").apply { stackTrace = emptyArray() }
        val inner = IOException("Inner", outer)
        outer.initCause(inner)

        assertEquals(
            "Failure: java.io.IOException: Outer; cause java.io.IOException: Inner",
            unexpectedErrorIncidentDescription("Failure", outer),
        )
    }

    @Test(timeout = 1_000)
    fun unexpectedErrorDescription_cycleAfterAPrefixUsesTheLastDistinctCause() {
        val first = IOException("First")
        val second = IOException("Second")
        val third = IOException("Third", first)
        first.initCause(second)
        second.initCause(third)
        val outer = IllegalStateException("Outer", first).apply { stackTrace = emptyArray() }

        assertEquals(
            "Failure: java.lang.IllegalStateException: Outer; cause java.io.IOException: Third",
            unexpectedErrorIncidentDescription("Failure", outer),
        )
    }

    @Test
    fun unexpectedErrorDescription_preservesTheDeepestFiniteCause() {
        var error: Throwable = IOException("Deepest").apply { stackTrace = emptyArray() }
        repeat(128) { index ->
            error = IllegalStateException("Wrapper $index", error).apply { stackTrace = emptyArray() }
        }

        assertTrue(
            unexpectedErrorIncidentDescription("Failure", error)
                .endsWith("; cause java.io.IOException: Deepest"),
        )
    }

    @Test
    fun unexpectedErrorDescription_comparesCauseIdentityRatherThanEquality() {
        class EqualCause(message: String, cause: Throwable? = null) : Exception(message, cause) {
            override fun equals(other: Any?): Boolean = other is EqualCause
            override fun hashCode(): Int = 0
        }
        val deepest = EqualCause("Deepest")
        val middle = EqualCause("Middle", deepest)
        val outer = EqualCause("Outer", middle).apply { stackTrace = emptyArray() }

        assertTrue(
            unexpectedErrorIncidentDescription("Failure", outer, maxChars = 1_024)
                .endsWith("; cause ${deepest.javaClass.name}: Deepest"),
        )
    }

    @Test
    fun pendingIncidentCanCarryAnAlreadyObservedResumeTime() {
        val incident = RecordingIncident(
            occurredAtMillis = 10_000L,
            resumedAtMillis = 12_500L,
            exitReason = ApplicationExitInfo.REASON_CRASH,
        )
        assertFalse(incident.recoveryPending)
        assertTrue(recordingIncidentDowntimeMillis(incident) == 2_500L)
    }

    @Test
    fun captureResumeWithoutEligibleIncidentRetainsTheOriginalList() {
        val empty = emptyList<RecordingIncident>()
        assertSame(empty, completeRecordingIncidentDowntimes(empty, 3_000L))
        val incidents = listOf(
            RecordingIncident(occurredAtMillis = 1_000L, resumedAtMillis = 2_000L),
            RecordingIncident(occurredAtMillis = 4_000L, resumedAtMillis = 0L),
            RecordingIncident(occurredAtMillis = 1_000L, resumedAtMillis = 0L,
                kind = RecordingIncidentKind.UNEXPECTED_ERROR),
        )
        assertSame(incidents, completeRecordingIncidentDowntimes(incidents, 3_000L))
    }

    @Test
    fun captureResumeCopiesOnlyEligibleRowsAndNeverMutatesTheOriginalList() {
        for (pendingIndex in 0..2) {
            val incidents = MutableList(3) { index ->
                RecordingIncident(occurredAtMillis = 1_000L + index, resumedAtMillis = 2_000L)
            }
            incidents[pendingIndex] = incidents[pendingIndex].copy(
                resumedAtMillis = 0L, acknowledgedAtMillis = Long.MIN_VALUE,
            )
            val original = incidents.toList()
            val updated = completeRecordingIncidentDowntimes(incidents, 3_000L)
            assertFalse(updated === incidents)
            assertEquals(original, incidents)
            for (index in incidents.indices) {
                if (index == pendingIndex) {
                    assertEquals(original[index].copy(resumedAtMillis = 3_000L), updated[index])
                    assertTrue(updated[index].deleted)
                } else assertSame(original[index], updated[index])
            }
            assertSame(updated, completeRecordingIncidentDowntimes(updated, 4_000L))
        }
    }

    @Test
    fun oneCaptureResumeCompletesEveryStillOpenIncident() {
        val incidents = listOf(
            RecordingIncident(occurredAtMillis = 1_000L, resumedAtMillis = 0L),
            RecordingIncident(occurredAtMillis = 2_000L, resumedAtMillis = 0L),
            RecordingIncident(occurredAtMillis = 500L, resumedAtMillis = 900L),
        )
        val updated = completeRecordingIncidentDowntimes(incidents, 3_000L)
        assertTrue(updated[0].resumedAtMillis == 3_000L)
        assertTrue(updated[1].resumedAtMillis == 3_000L)
        assertTrue(updated[2].resumedAtMillis == 900L)
    }


    @Test
    fun acknowledgementCanBeCheckedAndUncheckedWithoutChangingIncidentIdentity() {
        val incident = RecordingIncident(
            occurredAtMillis = 1_000L,
            resumedAtMillis = 2_000L,
            exitReason = ApplicationExitInfo.REASON_PACKAGE_UPDATED,
        )
        val checked = toggleRecordingIncidentAcknowledgement(incident, acknowledgedAtMillis = 3_000L)
        assertTrue(checked.acknowledged)
        assertTrue(checked.acknowledgedAtMillis == 3_000L)
        assertTrue(checked.occurredAtMillis == incident.occurredAtMillis)
        assertTrue(checked.resumedAtMillis == incident.resumedAtMillis)

        val unchecked = toggleRecordingIncidentAcknowledgement(checked, acknowledgedAtMillis = 4_000L)
        assertFalse(unchecked.acknowledged)
        assertTrue(unchecked.acknowledgedAtMillis == 0L)
        assertTrue(unchecked.occurredAtMillis == incident.occurredAtMillis)
    }

    @Test
    fun incidentStopSummaryShowsStopTimeAndDurationWithoutRestartTime() {
        val incident = RecordingIncident(
            occurredAtMillis = 10_000L,
            resumedAtMillis = 15_250L,
        )
        val summary = formatIncidentStopSummary(incident)
        assertTrue(summary.startsWith("Stopped at "))
        assertTrue(summary.contains(" for 0:06"))
        assertFalse(summary.contains("→"))
        assertFalse(summary.contains("stopped for"))
    }

    @Test
    fun incidentStopSummary_roundsLargePersistedDowntimeWithoutOverflow() {
        val incident = RecordingIncident(
            occurredAtMillis = 1L,
            resumedAtMillis = Long.MAX_VALUE,
        )
        val expectedSeconds = (Long.MAX_VALUE - 1L) / 1_000L + 1L

        val summary = formatIncidentStopSummary(incident)

        assertTrue(summary.contains(" for ${formatDurationInput(expectedSeconds)}"))
    }

    @Test
    fun downtimeAndAcknowledgementStayIndependentFromHistoryRetention() {
        val incident = RecordingIncident(
            occurredAtMillis = 1_000L,
            resumedAtMillis = 6_250L,
            acknowledgedAtMillis = 7_000L,
            exitReason = ApplicationExitInfo.REASON_SIGNALED,
        )
        assertTrue(incident.acknowledged)
        assertFalse(incident.recoveryPending)
        assertTrue(recordingIncidentDowntimeMillis(incident) == 5_250L)
        assertTrue(recordingExitReasonLabel(incident.exitReason) == "Signaled")
        assertTrue(recordingIncidentDowntimeMillis(incident.copy(resumedAtMillis = 0L)) == null)
    }

    @Test
    fun incidentHistoryMutation_reportsFailureWithoutEscapingProcessOwner() {
        val expected = IOException("history unavailable")
        var observed: Exception? = null

        runIncidentHistoryMutation(
            mutation = { throw expected },
            onFailure = { observed = it },
        )

        assertSame(expected, observed)
    }

    @Test
    fun incidentHistoryMutation_failureReporterCannotKillProcessOwner() {
        var mutationRan = false

        runIncidentHistoryMutation(
            mutation = {
                mutationRan = true
                throw IOException("history unavailable")
            },
            onFailure = { throw IllegalStateException("feedback unavailable") },
        )

        assertTrue(mutationRan)
    }

    @Test
    fun atomicReadMiss_isAbsenceOnlyWhenEveryBackingPathIsMissing() {
        assertTrue(atomicReadMissIsAuthoritativeAbsence(StoragePathState.MISSING))
        assertFalse(atomicReadMissIsAuthoritativeAbsence(StoragePathState.PRESENT))
        assertFalse(atomicReadMissIsAuthoritativeAbsence(StoragePathState.UNAVAILABLE))
    }
}
