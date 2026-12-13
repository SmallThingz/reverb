package app.smallthingz.reverb

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.AtomicFile
import android.util.Log
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.IdentityHashMap

internal const val EXIT_REASON_MEMORY_LIMITER = 17
internal const val EXIT_REASON_ANOMALY = 18
internal const val MAX_PENDING_INCIDENT_SESSIONS = 128
internal const val MAX_VISIBLE_RECORDING_INCIDENTS = 128
// Visible history, all bounded pending capture owners, and a legacy-history-sized reserve for
// deletion identities whose old payload lacks enough identity to prove that replay has ended.
// The four extra slots cover the active capture, two process-local retry owners, and app exit.
internal const val MAX_RECORDING_INCIDENT_HISTORY_RECORDS =
    MAX_VISIBLE_RECORDING_INCIDENTS * 2 + MAX_PENDING_INCIDENT_SESSIONS + 4

internal fun pendingIncidentQueueCanAppend(existingCount: Int): Boolean =
    existingCount in 0 until MAX_PENDING_INCIDENT_SESSIONS

internal fun atomicReadMissIsAuthoritativeAbsence(backingState: StoragePathState): Boolean =
    backingState == StoragePathState.MISSING

private fun incidentAtomicStateMissing(baseFile: File): Boolean =
    when (atomicFileRegularBackingState(baseFile)) {
        StoragePathState.MISSING -> true
        StoragePathState.PRESENT -> false
        StoragePathState.UNAVAILABLE -> throw IOException(
            "Unable to confirm incident-state absence: ${baseFile.absolutePath}",
        )
    }

private fun requireIncidentAtomicStateMissing(baseFile: File) {
    if (!incidentAtomicStateMissing(baseFile)) throw IOException(
        "Incident state is present during removal confirmation: ${baseFile.absolutePath}",
    )
}

private fun incidentStateParent(baseFile: File): File =
    baseFile.parentFile ?: throw IOException("Incident state has no durability parent: ${baseFile.absolutePath}")

/** A visible unlink is not durable absence until this directory barrier succeeds. */
private fun requireDurableIncidentAtomicAbsence(
    baseFile: File,
    syncDirectory: (File) -> Unit,
) {
    requireIncidentAtomicStateMissing(baseFile)
    syncDirectory(incidentStateParent(baseFile))
    requireIncidentAtomicStateMissing(baseFile)
}

/** Both files share the store monitor and directory. A present member needs normal recovery. */
internal fun confirmMissingCaptureFiles(
    pendingFile: File,
    sessionFile: File,
    syncDirectory: (File) -> Unit = ::forceRecordingDirectoryDurable,
): Boolean {
    if (!incidentAtomicStateMissing(pendingFile) || !incidentAtomicStateMissing(sessionFile)) return false
    val parent = incidentStateParent(pendingFile)
    if (parent != incidentStateParent(sessionFile)) throw IOException("Capture files have different parents")
    syncDirectory(parent)
    requireIncidentAtomicStateMissing(pendingFile)
    requireIncidentAtomicStateMissing(sessionFile)
    return true
}

internal fun deleteIncidentAtomicStateDurably(
    baseFile: File,
    removePresent: () -> Unit,
    syncDirectory: (File) -> Unit = ::forceRecordingDirectoryDurable,
) {
    when (atomicFileRegularBackingState(baseFile)) {
        StoragePathState.MISSING -> Unit // Retry a prior unlink whose directory barrier failed.
        StoragePathState.PRESENT -> removePresent()
        StoragePathState.UNAVAILABLE -> throw IOException(
            "Unable to inspect durable incident state: ${baseFile.absolutePath}",
        )
    }
    requireDurableIncidentAtomicAbsence(baseFile, syncDirectory)
}

internal fun completeMissingIncidentMarkerRetry(
    baseFile: File,
    preserveIncident: () -> Unit,
    retireRetry: () -> Unit,
    syncDirectory: (File) -> Unit = ::forceRecordingDirectoryDurable,
) {
    // Missing-marker retry owns confirmation only, never deletion of a replacement marker.
    requireDurableIncidentAtomicAbsence(baseFile, syncDirectory)
    preserveIncident()
    retireRetry()
}

internal inline fun <T> readIncidentPayloadExact(
    input: DataInputStream,
    label: String,
    decode: (DataInputStream) -> T,
): T {
    val decoded = decode(input)
    if (input.read() >= 0) throw IOException("Trailing bytes in $label")
    return decoded
}

internal enum class RecordingIncidentKind(val storageCode: Byte) {
    UNEXPECTED_SHUTDOWN(1),
    UNEXPECTED_ERROR(2),
    CAPTURE_INPUT_OBSERVATION(3),
    ;

    companion object {
        fun fromStorageCode(code: Byte): RecordingIncidentKind? = entries.firstOrNull { it.storageCode == code }
    }
}

internal data class RecordingIncident(
    val occurredAtMillis: Long,
    val resumedAtMillis: Long = -1L,
    val acknowledgedAtMillis: Long = 0L,
    val kind: RecordingIncidentKind = RecordingIncidentKind.UNEXPECTED_SHUTDOWN,
    val exitReason: Int = 0,
    val exitStatus: Int = Int.MIN_VALUE,
    val pid: Int = 0,
    val importance: Int = Int.MIN_VALUE,
    val pssKb: Long = -1L,
    val rssKb: Long = -1L,
    val processStartedAtMillis: Long = -1L,
    val captureArmedAtMillis: Long = -1L,
    val description: String? = null,
    val observationId: Long = 0L,
    /** Live process handle, projected on read and never serialized. */
    val ongoingPolicyDuration: CaptureObservationDuration? = null,
) {
    // Keep an identity tombstone so delayed exit evidence cannot resurrect user-deleted cards.
    // This sentinel uses the existing signed history field and survives format-compatible reads.
    val deleted: Boolean get() = acknowledgedAtMillis == Long.MIN_VALUE
    val acknowledged: Boolean get() = acknowledgedAtMillis > 0L
    val recoveryPending: Boolean
        get() = kind == RecordingIncidentKind.UNEXPECTED_SHUTDOWN && resumedAtMillis == 0L
}

internal fun toggleRecordingIncidentAcknowledgement(
    incident: RecordingIncident,
    acknowledgedAtMillis: Long,
): RecordingIncident = if (incident.deleted) incident else incident.copy(
    acknowledgedAtMillis = if (incident.acknowledged) 0L else acknowledgedAtMillis.coerceAtLeast(1L),
)

internal fun appendRecordingIncidentPreservingDeletions(
    existing: List<RecordingIncident>,
    incident: RecordingIncident,
    limit: Int,
): List<RecordingIncident> {
    require(limit > 0)
    val updated = (existing + incident).sortedBy { it.occurredAtMillis }.toMutableList()
    var visibleCount = updated.count { !it.deleted }
    while (visibleCount > limit) {
        updated.removeAt(updated.indexOfFirst { !it.deleted })
        visibleCount--
    }
    return updated
}

internal data class RecordingIncidentReplayOwners(
    val captureSessions: List<RecordingIncident> = emptyList(),
    val exactIncidents: List<RecordingIncident> = emptyList(),
    val appProcessPid: Int = 0,
    val appProcessStartedAtMillis: Long = -1L,
    val pendingAppProcesses: List<AppProcessMarker> = emptyList(),
)

/** Missing owner proof never authorizes pruning; the caller supplies only a complete snapshot. */
internal fun retainRecordingIncidentDeletions(
    incidents: List<RecordingIncident>,
    owners: RecordingIncidentReplayOwners,
    incoming: RecordingIncident,
): List<RecordingIncident> = incidents.filter { incident ->
    if (!incident.deleted) true
    else if (recordingIncidentReferenceMatches(incident, incoming) ||
        owners.exactIncidents.any { recordingIncidentReferenceMatches(incident, it) }) true
    else when (incident.kind) {
        RecordingIncidentKind.UNEXPECTED_SHUTDOWN -> owners.captureSessions.any { session ->
            if (recordingIncidentHasSessionIdentity(incident)) {
                recordingIncidentsShareCaptureSession(incident, session)
            } else {
                // Legacy cards can be matched only by occurrence time. Any still-owned session
                // armed before that time could supply delayed evidence with that exact timestamp.
                incident.occurredAtMillis >= session.captureArmedAtMillis
            }
        }
        RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION -> false // Only the exact incoming/pending facts above can replay.
        RecordingIncidentKind.UNEXPECTED_ERROR -> owners.pendingAppProcesses.any { marker ->
            (incident.pid <= 0 || incident.pid == marker.pid) &&
                (incident.processStartedAtMillis <= 0L ||
                    incident.processStartedAtMillis == marker.processStartedAtMillis)
        } || owners.appProcessPid > 0 &&
            (incident.pid <= 0 || incident.pid == owners.appProcessPid) && when {
                incident.pid <= 0 -> incident.occurredAtMillis >= owners.appProcessStartedAtMillis
                incident.exitReason != ApplicationExitInfo.REASON_UNKNOWN ->
                    incident.processStartedAtMillis <= 0L || owners.appProcessStartedAtMillis <= 0L ||
                        incident.processStartedAtMillis == owners.appProcessStartedAtMillis
                incident.description?.startsWith("Uncaught exception on ") == true ->
                    // The uncaught-handler timestamp uses the live clock, whereas the process
                    // marker was sampled at startup. Keep the same tolerance as exit deduplication.
                    incident.occurredAtMillis >= (owners.appProcessStartedAtMillis - 10_000L).coerceAtLeast(0L)
                else -> false
            }
    }
}

internal fun compactRecordingIncidentDeletions(
    incidents: List<RecordingIncident>,
    incoming: RecordingIncident,
    readOwners: () -> RecordingIncidentReplayOwners,
): List<RecordingIncident> {
    if (incidents.none { it.deleted }) return incidents
    val owners = try {
        readOwners()
    } catch (_: IOException) {
        // Compaction is optional. Unavailable owner metadata must preserve every identity.
        return incidents
    }
    return retainRecordingIncidentDeletions(incidents, owners, incoming)
}

internal fun validateRecordingIncidentHistorySize(incidents: List<RecordingIncident>) {
    if (incidents.size > MAX_RECORDING_INCIDENT_HISTORY_RECORDS ||
        incidents.count { !it.deleted } > MAX_VISIBLE_RECORDING_INCIDENTS) {
        throw IOException("Recording incident history exceeds its bounded live/history capacity")
    }
}

/** Owns an exact history payload across an uncertain AtomicFile publication, never a toggle. */
internal class IncidentHistoryPublication {
    private data class Pending(val file: File, val incidents: List<RecordingIncident>)
    private val pending = mutableMapOf<File, Pending>()
    private val refreshPending = mutableSetOf<File>()

    fun confirmPending(
        file: File,
        publish: (File, List<RecordingIncident>, () -> Unit) -> Unit,
    ) {
        val owner = file.absoluteFile
        val target = pending[owner] ?: return
        // Retain the same target and wake-up obligation through repeated failures. The history
        // reader already owns bounded backoff; another signal here would reset that backoff.
        publish(target.file, target.incidents) {}
        pending.remove(owner)
    }

    fun completeHistoryRead(file: File): Boolean = refreshPending.remove(file.absoluteFile)

    fun write(
        file: File,
        incidents: List<RecordingIncident>,
        publish: (File, List<RecordingIncident>, () -> Unit) -> Unit,
        onHistoryChanged: () -> Unit,
    ) {
        val owner = file.absoluteFile
        confirmPending(owner, publish)
        val target = incidents.toList()
        var publicationStarted = false
        try {
            publish(file, target) { publicationStarted = true }
        } catch (error: Throwable) {
            // A pre-publication failure must not acquire authority to replay over rollback
            // artifacts. Wake the strict reader, but retain a target only past publication.
            if (publicationStarted) pending[owner] = Pending(file, target)
            if (refreshPending.add(owner)) {
                onHistoryChanged()
            }
            throw error
        }
    }
}

internal inline fun throwIncidentAtomicWriteFailure(
    primaryFailure: Throwable,
    committed: Boolean,
    rollback: () -> Unit,
): Nothing {
    if (!committed) throwAfterClosePreservingPrimary(primaryFailure, rollback)
    throw primaryFailure
}

internal inline fun runIncidentHistoryMutation(
    mutation: () -> Unit,
    onFailure: (Exception) -> Unit,
) {
    try {
        mutation()
    } catch (error: Exception) {
        runCatching { onFailure(error) }
    }
}

internal fun recordingIncidentsShareCaptureSession(
    left: RecordingIncident,
    right: RecordingIncident,
): Boolean {
    if (left.kind == RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION ||
        right.kind == RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION) return false
    if (left.pid <= 0 || right.pid != left.pid) return false
    if (left.captureArmedAtMillis <= 0L || right.captureArmedAtMillis != left.captureArmedAtMillis) return false
    if (left.processStartedAtMillis > 0L && right.processStartedAtMillis > 0L &&
        left.processStartedAtMillis != right.processStartedAtMillis
    ) {
        return false
    }
    return true
}

internal fun recordingIncidentHasSessionIdentity(
    incident: RecordingIncident,
): Boolean = incident.pid > 0 && incident.captureArmedAtMillis > 0L

internal fun recordingIncidentReferenceMatches(
    candidate: RecordingIncident,
    reference: RecordingIncident,
): Boolean {
    if (candidate.kind != reference.kind) return false
    if (candidate.kind == RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION) {
        return candidate.pid == reference.pid && candidate.processStartedAtMillis == reference.processStartedAtMillis &&
            candidate.observationId > 0L && candidate.observationId == reference.observationId
    }
    if (recordingIncidentsShareCaptureSession(candidate, reference)) return true
    if (candidate.kind == RecordingIncidentKind.UNEXPECTED_ERROR &&
        ((candidate.pid > 0 && reference.pid > 0 && candidate.pid != reference.pid) ||
            (candidate.processStartedAtMillis > 0L && reference.processStartedAtMillis > 0L &&
                candidate.processStartedAtMillis != reference.processStartedAtMillis))
    ) return false

    // Exact interruption timestamp is retained only as a legacy identity fallback. Once both
    // records carry capture-session identity, a session mismatch is authoritative even when two
    // independent incidents happen to land on the same wall-clock millisecond.
    if (recordingIncidentHasSessionIdentity(candidate) &&
        recordingIncidentHasSessionIdentity(reference)
    ) {
        return false
    }
    return candidate.occurredAtMillis == reference.occurredAtMillis
}

/** Shared mutation authority: retain legacy compatibility, but never choose an arbitrary match. */
internal fun recordingIncidentMutationIndex(
    existing: List<RecordingIncident>,
    target: RecordingIncident,
): Int? {
    val matches = existing.indices.filter { recordingIncidentReferenceMatches(existing[it], target) }
    return matches.singleOrNull() ?: matches.singleOrNull { index ->
        val candidate = existing[index]
        candidate.pid == target.pid && candidate.processStartedAtMillis == target.processStartedAtMillis &&
            candidate.captureArmedAtMillis == target.captureArmedAtMillis && candidate.occurredAtMillis == target.occurredAtMillis
    }
}

internal fun toggleRecordingIncidentAcknowledgementInHistory(
    existing: List<RecordingIncident>,
    target: RecordingIncident,
    acknowledgedAtMillis: Long,
): List<RecordingIncident>? {
    val index = recordingIncidentMutationIndex(existing, target) ?: return null
    return existing.toMutableList().apply {
        this[index] = toggleRecordingIncidentAcknowledgement(this[index], acknowledgedAtMillis)
    }
}

/** Targets are captured before background admission. New arrivals, including those with the
 * same message, keep their own identity and survive deletion of this snapshot. */
internal fun markRecordingIncidentsDeleted(
    existing: List<RecordingIncident>,
    targets: List<RecordingIncident>,
): List<RecordingIncident>? {
    val indices = targets.mapNotNullTo(mutableSetOf()) { target ->
        recordingIncidentMutationIndex(existing, target)
    }
    if (indices.isEmpty()) return null
    return existing.mapIndexed { index, incident ->
        if (index in indices) incident.copy(acknowledgedAtMillis = Long.MIN_VALUE) else incident
    }
}

internal fun exitTimestampBelongsToPriorProcess(
    exitTimestampMillis: Long,
    captureArmedAtMillis: Long,
    endedByMillis: Long,
): Boolean = endedByMillis > 0L && exitTimestampMillis >= captureArmedAtMillis &&
    exitTimestampMillis <= endedByMillis

// Int.MIN_VALUE is the history format's explicit absent-status sentinel. Android status 0
// is still an observed exit, including when its reason is UNKNOWN and description is null.
internal fun recordingIncidentHasObservedExitEvidence(incident: RecordingIncident): Boolean =
    incident.exitReason != ApplicationExitInfo.REASON_UNKNOWN || incident.exitStatus != Int.MIN_VALUE

internal fun mergeRecordingIncidentEvidence(
    existing: RecordingIncident,
    incoming: RecordingIncident,
    incomingExitObserved: Boolean = false,
): RecordingIncident {
    val incomingHasKnownReason = incoming.exitReason != ApplicationExitInfo.REASON_UNKNOWN
    val existingHasKnownReason = existing.exitReason != ApplicationExitInfo.REASON_UNKNOWN
    val incomingHasExitEvidence = incomingExitObserved || recordingIncidentHasObservedExitEvidence(incoming)
    val existingHasExitEvidence = recordingIncidentHasObservedExitEvidence(existing)
    val useIncoming = incomingHasKnownReason && !existingHasKnownReason ||
        incomingHasExitEvidence && !existingHasExitEvidence
    val base = if (useIncoming) incoming else existing
    val baseHasExitEvidence = if (useIncoming) incomingHasExitEvidence else existingHasExitEvidence
    return base.copy(
        // Android process death can occur after capture already stopped. Preserve the earliest
        // observed interruption boundary while enriching it with later process-exit evidence.
        occurredAtMillis = minOf(existing.occurredAtMillis, incoming.occurredAtMillis),
        resumedAtMillis = existing.resumedAtMillis.takeIf { it > 0L }
            ?: incoming.resumedAtMillis,
        acknowledgedAtMillis = existing.acknowledgedAtMillis.takeIf { it > 0L || existing.deleted }
            ?: incoming.acknowledgedAtMillis,
        // An observed null description is resolved evidence too. Never revive a provisional
        // "evidence pending" description on this merge or after a history codec round-trip.
        description = if (baseHasExitEvidence) base.description
            else base.description ?: existing.description ?: incoming.description,
    )
}

internal data class AppProcessMarker(
    val pid: Int,
    val processStartedAtMillis: Long,
)

internal data class PendingAppProcessExit(
    val marker: AppProcessMarker,
    val endedByMillis: Long,
)

private const val PROCESS_FORMAT_VERSION = 2

internal data class AppProcessRecoveryState(
    val current: AppProcessMarker,
    val pending: List<PendingAppProcessExit> = emptyList(),
    private val sourceVersion: Int = PROCESS_FORMAT_VERSION,
    private val oversizedOwnerDigest: List<Byte> = emptyList(),
) {
    val needsCompaction: Boolean get() = oversizedOwnerDigest.isNotEmpty()
}

// Optional crash diagnostics favor recent exits, which Android may still expose. Four passes
// of eight owners cover the whole retained queue. Armed capture has separate fail-closed storage.
internal const val MAX_PENDING_APP_PROCESSES = 32
private const val APP_EXIT_INSPECTIONS_PER_PASS = 8
private val appExitAge = compareBy<PendingAppProcessExit>(
    { it.endedByMillis }, { it.marker.processStartedAtMillis }, { it.marker.pid },
)

internal class AppProcessInspectionCursor {
    var nextIndex = 0
}

/** Store-monitor confined. A visible rename alone cannot authorize owner or tombstone retirement. */
internal class AppProcessStatePublication {
    private data class Attempt(val prior: AppProcessRecoveryState?, val target: AppProcessRecoveryState)
    private val uncertain = mutableMapOf<File, Attempt>()

    fun write(
        file: File,
        prior: AppProcessRecoveryState?,
        target: AppProcessRecoveryState,
        publish: (() -> Unit) -> Unit,
    ) {
        publish { uncertain[file] = Attempt(prior, target) }
        uncertain.remove(file)
    }

    fun confirmRead(
        file: File,
        observed: AppProcessRecoveryState?,
        republish: (AppProcessRecoveryState) -> Unit,
    ): AppProcessRecoveryState? {
        val attempt = uncertain[file] ?: return observed
        if (observed != attempt.prior && observed != attempt.target) {
            throw IOException("App process state changed during publication recovery: ${file.path}")
        }
        // Strict decoding preceded this check. Re-publish the exact target with the normal
        // payload/descriptor/directory proof, including when finishWrite left the old base.
        republish(attempt.target)
        uncertain.remove(file)
        return attempt.target
    }
}

internal fun appExitTimestampMatches(owner: PendingAppProcessExit, pid: Int, timestamp: Long): Boolean =
    pid == owner.marker.pid && timestamp >= owner.marker.processStartedAtMillis &&
        timestamp <= owner.endedByMillis

/** Optional Android evidence must not make readable history unavailable during an IPC outage. */
internal fun <T> queryOptionalAppExitEvidence(query: () -> T?): T? = try {
    query()
} catch (_: Exception) {
    null
}

/** Publish ownership before replacing the current marker; retire only classified durable evidence. */
internal fun recoverAppProcessExits(
    previous: AppProcessRecoveryState?,
    current: AppProcessMarker,
    writeState: (AppProcessRecoveryState) -> Unit,
    findExit: (PendingAppProcessExit) -> RecordingIncident?,
    publishIncident: (RecordingIncident) -> Unit,
    cursor: AppProcessInspectionCursor = AppProcessInspectionCursor(),
): AppProcessRecoveryState {
    var pending = previous?.pending.orEmpty()
    if (pending.size > MAX_PENDING_APP_PROCESSES) throw IOException("Unbounded pending app process state")
    if (previous != null && previous.current != current) {
        val owner = PendingAppProcessExit(previous.current, current.processStartedAtMillis)
        if (owner !in pending) {
            pending = if (pending.size < MAX_PENDING_APP_PROCESSES) pending + owner else {
                // Legacy inspection rotated the stored order. Use exit boundaries to evict the oldest.
                val oldest = pending.minWith(appExitAge)
                if (appExitAge.compare(owner, oldest) > 0) pending - oldest + owner else pending
            }
        }
    }
    val state = if (previous != null && previous.current == current && !previous.needsCompaction) previous else {
        AppProcessRecoveryState(current, pending).also(writeState)
    }
    if (pending.isEmpty()) {
        cursor.nextIndex = 0
        return state
    }
    var next = cursor.nextIndex % pending.size
    val retired = mutableListOf<Int>()
    repeat(minOf(pending.size, APP_EXIT_INSPECTIONS_PER_PASS)) {
        val index = next
        next = (next + 1) % pending.size
        val exit = findExit(pending[index])
        if (exit != null) {
            if (unexpectedAppExitShouldCreateIncident(exit.exitReason, exit.exitStatus)) publishIncident(exit)
            retired += index
        }
    }
    if (retired.isEmpty()) {
        cursor.nextIndex = next
        return state
    }
    val updated = state.copy(pending = pending.filterIndexed { index, _ -> index !in retired })
    writeState(updated)
    cursor.nextIndex = next - retired.count { it < next }
    return updated
}

internal fun unexpectedAppExitShouldCreateIncident(reason: Int, status: Int): Boolean = when (reason) {
    ApplicationExitInfo.REASON_CRASH,
    ApplicationExitInfo.REASON_CRASH_NATIVE,
    ApplicationExitInfo.REASON_ANR,
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE,
    EXIT_REASON_ANOMALY,
    -> true
    ApplicationExitInfo.REASON_SIGNALED -> when (status) {
        4, 6, 7, 8, 11 -> true // SIGILL/ABRT/BUS/FPE/SEGV
        else -> false
    }
    else -> false
}

internal fun unexpectedProcessExitAlreadyRecorded(
    incidents: List<RecordingIncident>,
    pid: Int,
    exitTimestampMillis: Long,
    toleranceMillis: Long = 10_000L,
    processStartedAtMillis: Long = -1L,
): Boolean {
    val tolerance = toleranceMillis.coerceAtLeast(0L)
    val lowerBound = (exitTimestampMillis - tolerance).coerceAtLeast(0L)
    val upperBound = if (Long.MAX_VALUE - exitTimestampMillis < tolerance) {
        Long.MAX_VALUE
    } else {
        exitTimestampMillis + tolerance
    }
    return incidents.any { incident ->
        incident.kind == RecordingIncidentKind.UNEXPECTED_ERROR &&
            incident.pid == pid &&
            (processStartedAtMillis <= 0L || incident.processStartedAtMillis <= 0L ||
                incident.processStartedAtMillis == processStartedAtMillis) &&
            incident.description?.startsWith("Uncaught exception on ") == true &&
            incident.occurredAtMillis in lowerBound..upperBound
    }
}

internal fun confirmAlreadyRecordedAppExit(
    incidents: List<RecordingIncident>,
    pid: Int,
    exitTimestampMillis: Long,
    processStartedAtMillis: Long = -1L,
    confirmHistory: (List<RecordingIncident>) -> Unit,
): Boolean {
    if (!unexpectedProcessExitAlreadyRecorded(
            incidents, pid, exitTimestampMillis, processStartedAtMillis = processStartedAtMillis,
        )) return false
    // Visible history may come from a previous process whose publication barrier failed.
    // The old process marker remains its recovery owner until this proof succeeds.
    confirmHistory(incidents)
    return true
}

internal data class ActiveRecordingSessionMarker(
    val armed: Boolean,
    val pid: Int,
    val processStartElapsedRealtimeMillis: Long,
    val armedAtMillis: Long,
    val armedElapsedRealtimeMillis: Long,
    val packageLastUpdateTimeMillis: Long,
    // Optional public Settings.Global.BOOT_COUNT; -1 also represents deployed legacy markers.
    val bootCount: Int = -1,
)

internal fun readOptionalRecordingBootCount(readCount: () -> Int): Int = try {
    readCount().takeIf { it >= 0 } ?: -1
} catch (_: Exception) {
    // Boot metadata improves recovery evidence; its absence must never block normal capture.
    -1
}

internal data class PendingRecordingSession(
    val marker: ActiveRecordingSessionMarker,
    val resumedAtMillis: Long = 0L,
    // Zero is a legacy owner whose first known-dead boundary was never persisted.
    val endedByMillis: Long = 0L,
)

internal fun recordingSessionProcessStartedAtMillis(marker: ActiveRecordingSessionMarker): Long {
    val elapsedBeforeArmed = marker.armedElapsedRealtimeMillis - marker.processStartElapsedRealtimeMillis
    return if (elapsedBeforeArmed >= 0L && elapsedBeforeArmed <= marker.armedAtMillis) {
        marker.armedAtMillis - elapsedBeforeArmed
    } else {
        -1L
    }
}

internal fun appendPendingRecordingSession(
    existing: List<PendingRecordingSession>,
    marker: ActiveRecordingSessionMarker,
    endedByMillis: Long,
): List<PendingRecordingSession> {
    if (existing.any { session ->
            session.marker.pid == marker.pid &&
                session.marker.processStartElapsedRealtimeMillis == marker.processStartElapsedRealtimeMillis &&
                session.marker.armedAtMillis == marker.armedAtMillis
        }
    ) return existing // Never replace an earlier bound, including an unknown legacy bound.
    if (!pendingIncidentQueueCanAppend(existing.size)) {
        throw IOException("Pending recording incident queue is full; refusing to discard interruption evidence")
    }
    if (endedByMillis <= 0L) throw IOException("Missing pending capture process-exit boundary")
    return existing + PendingRecordingSession(marker = marker, endedByMillis = endedByMillis)
}

internal fun pendingCaptureExitTimestampMatches(
    owner: PendingRecordingSession,
    pid: Int,
    timestamp: Long,
): Boolean = owner.marker.pid == pid && exitTimestampBelongsToPriorProcess(
    exitTimestampMillis = timestamp,
    captureArmedAtMillis = owner.marker.armedAtMillis,
    endedByMillis = owner.endedByMillis,
)

internal fun publishPendingRecordingSession(
    existing: List<PendingRecordingSession>,
    marker: ActiveRecordingSessionMarker,
    endedByMillis: Long,
    publish: (List<PendingRecordingSession>) -> Unit,
) {
    // Confirm an existing owner too, including after an uncertain publication. The caller may
    // retire the active marker only after this complete queue publication returns successfully.
    publish(appendPendingRecordingSession(existing, marker, endedByMillis))
}

internal data class PendingProcessIncidentRetry(
    val root: File,
    val occurredAtMillis: Long,
    val description: String,
    val expectedPid: Int,
    val expectedProcessStartElapsedRealtimeMillis: Long,
    val occurredAtElapsedRealtimeMillis: Long,
    val publicationEpoch: Any,
    var incident: RecordingIncident? = null,
    val stopToken: KnownCaptureStopToken? = null,
)

/** Caller serialization owns this queue; a failed retry retains its exact root and position. */
internal class PendingProcessIncidentRetries {
    private val pending = mutableListOf<PendingProcessIncidentRetry>()

    fun enqueue(retry: PendingProcessIncidentRetry) {
        if (pending.none {
                it.root == retry.root && it.expectedPid == retry.expectedPid &&
                    it.expectedProcessStartElapsedRealtimeMillis == retry.expectedProcessStartElapsedRealtimeMillis &&
                    it.stopToken?.marker == retry.stopToken?.marker &&
                    it.publicationEpoch === retry.publicationEpoch
            }
        ) pending += retry
    }

    fun retryOwned(root: File, retry: (PendingProcessIncidentRetry) -> Unit) {
        val iterator = pending.iterator()
        while (iterator.hasNext()) {
            val current = iterator.next()
            if (current.root != root) continue
            retry(current)
            iterator.remove()
        }
    }

    fun incidents(root: File): List<RecordingIncident> =
        pending.mapNotNull { if (it.root == root) it.incident else null }
}

internal enum class RecordingExitDisposition {
    INCIDENT,
    PENDING,
}

internal fun recordingExitDisposition(reason: Int?): RecordingExitDisposition =
    if (reason == null) RecordingExitDisposition.PENDING else RecordingExitDisposition.INCIDENT

/** Every observed exit, including UNKNOWN, must be durable before its pending owner retires. */
internal fun resolvePendingCaptureExitEvidence(
    pending: List<PendingRecordingSession>,
    findIncident: (PendingRecordingSession) -> RecordingIncident?,
    publishObservedIncident: (RecordingIncident) -> Unit,
    writeRemaining: (List<PendingRecordingSession>) -> Unit,
): Boolean {
    val remaining = ArrayList<PendingRecordingSession>(pending.size)
    var resolvedAny = false
    pending.forEach { owner ->
        val incident = findIncident(owner)
        when (recordingExitDisposition(incident?.exitReason)) {
            RecordingExitDisposition.PENDING -> remaining += owner
            RecordingExitDisposition.INCIDENT -> {
                publishObservedIncident(requireNotNull(incident))
                resolvedAny = true
            }
        }
    }
    if (resolvedAny) writeRemaining(remaining)
    return remaining.isNotEmpty()
}

internal enum class CaptureSessionStartDisposition { NEW_SESSION, CONTINUE_SESSION, RESOLVE_INTERRUPTED_SESSION }

internal data class CaptureResumeTargets(
    val appContext: Context,
    val pendingMarkers: Set<ActiveRecordingSessionMarker>,
    val historyTargets: List<RecordingIncident>,
)

/** A Stop token is process-local; its durable marker stays armed until accepted PCM is sealed. */
internal class KnownCaptureStopToken internal constructor(
    internal val root: File,
    internal val marker: ActiveRecordingSessionMarker?,
    internal val publicationEpoch: Any,
) {
    val armed: Boolean get() = marker?.armed == true
    internal var retirementAttempted = false
    // Only an arm token can hand off these previous outages on the first accepted packet.
    internal var resumeTargets: CaptureResumeTargets? = null

    internal fun owns(currentRoot: File, currentEpoch: Any, current: ActiveRecordingSessionMarker?): Boolean {
        if (root != currentRoot || publicationEpoch !== currentEpoch) return false
        if (current == marker) return true
        val original = marker ?: return false
        // Only this token's attempted retirement may confirm false/absence exposed by a
        // failed publication barrier. An absent reservation cannot acquire a fresh marker.
        return retirementAttempted && (current == null || current == original.copy(armed = false))
    }
}

internal enum class DeferredKnownCaptureStopResult { DURABLE, FAILED_REARMED, FAILED_UNCERTAIN, SUPERSEDED }

internal enum class KnownCaptureStopResult {
    DURABLE,
    FAILED_REARMED,
    FAILED_UNCERTAIN,
}

/**
 * The caller holds the incident-store monitor. Resolve old-process evidence before granting a
 * known Stop authority over its marker; an unreadable marker is never authority to delete it.
 */
internal fun <Marker : Any> completeKnownCaptureStop(
    retryPendingEvidence: () -> Unit,
    readMarker: () -> Marker?,
    isArmed: (Marker) -> Boolean,
    belongsToCurrentProcess: (Marker) -> Boolean,
    recoverPriorSession: () -> Unit,
    confirmDisarmed: (Marker) -> Unit,
    retainUncertainEvidence: (Marker) -> Unit,
    disarm: (Marker) -> Unit,
    remove: () -> Unit,
    restore: (Marker) -> Unit,
    ownsMarker: (Marker?) -> Boolean = { true },
): KnownCaptureStopResult {
    val existing = try {
        retryPendingEvidence()
        var marker = readMarker()
        if (marker != null && isArmed(marker) && !belongsToCurrentProcess(marker)) {
            recoverPriorSession()
            marker = readMarker()
        }
        marker
    } catch (_: Exception) {
        return KnownCaptureStopResult.FAILED_UNCERTAIN
    }
    // Evidence retries may change the marker. Check deferred ownership after those callbacks,
    // before even the absent-marker deletion fallback can obtain mutation authority.
    if (!ownsMarker(existing)) return KnownCaptureStopResult.FAILED_UNCERTAIN
    if (existing == null) {
        // Confirm durable absence, including an earlier unlink whose directory sync failed.
        return if (runCatching(remove).isSuccess) KnownCaptureStopResult.DURABLE
        else KnownCaptureStopResult.FAILED_UNCERTAIN
    }
    if (!isArmed(existing)) {
        // A failed publication barrier can leave a readable disarmed marker. Reading it alone
        // does not turn the earlier uncertain Stop into a durability acknowledgement.
        return if (runCatching { confirmDisarmed(existing) }.isSuccess) KnownCaptureStopResult.DURABLE
        else KnownCaptureStopResult.FAILED_UNCERTAIN
    }
    // Recovery must retire the old owner before this Stop can grant any disarm/delete authority.
    if (!belongsToCurrentProcess(existing)) return KnownCaptureStopResult.FAILED_UNCERTAIN
    if (runCatching { disarm(existing) }.isSuccess) return KnownCaptureStopResult.DURABLE
    if (runCatching(remove).isSuccess) return KnownCaptureStopResult.DURABLE
    return if (runCatching { restore(existing) }.isSuccess) {
        KnownCaptureStopResult.FAILED_REARMED
    } else {
        // finishWrite may have exposed a disarmed marker before its directory barrier failed.
        // Keep the original armed identity before the caller's interrupted-session lookup can
        // see that changed marker (or an unlink whose barrier failed).
        retainUncertainEvidence(existing)
        KnownCaptureStopResult.FAILED_UNCERTAIN
    }
}

internal fun captureSessionStartDisposition(
    sameProcessArmedSession: Boolean,
    continuousRestart: Boolean,
): CaptureSessionStartDisposition = when {
    !sameProcessArmedSession -> CaptureSessionStartDisposition.NEW_SESSION
    continuousRestart -> CaptureSessionStartDisposition.CONTINUE_SESSION
    else -> CaptureSessionStartDisposition.RESOLVE_INTERRUPTED_SESSION
}

/** Elapsed time orders an arm and outage within the same process lifetime. */
internal fun processLocalIncidentMarkerMatches(
    armed: Boolean,
    markerPid: Int,
    markerProcessStartElapsedRealtimeMillis: Long,
    markerArmedElapsedRealtimeMillis: Long,
    expectedPid: Int,
    expectedProcessStartElapsedRealtimeMillis: Long,
    stopOccurredAtElapsedRealtimeMillis: Long,
): Boolean = armed &&
    markerPid == expectedPid &&
    markerProcessStartElapsedRealtimeMillis == expectedProcessStartElapsedRealtimeMillis &&
    markerArmedElapsedRealtimeMillis >= markerProcessStartElapsedRealtimeMillis &&
    markerArmedElapsedRealtimeMillis <= stopOccurredAtElapsedRealtimeMillis


internal fun unexpectedErrorIncidentDescription(
    source: String,
    error: Throwable,
    maxChars: Int = 384,
): String {
    require(maxChars > 0)
    // Bound each append before copying provider text; truncating a completed description can
    // otherwise allocate several full-size copies while reporting an already failing operation.
    val result = StringBuilder(minOf(maxChars, 384))
    fun append(value: String, start: Int = 0) {
        val count = minOf(value.length - start, maxChars - result.length)
        result.append(value, start, start + count)
    }
    fun trimmedPrefix(value: String): String {
        var start = 0
        var end = value.length
        while (start < end && value[start].isWhitespace()) start++
        while (end > start && value[end - 1].isWhitespace()) end--
        return value.substring(start, start + minOf(end - start, maxChars - result.length))
    }
    append(trimmedPrefix(source).ifBlank { "Unexpected app error" })
    append(": ")
    append(error::class.java.name)
    if (result.length == maxChars) return result.toString()
    val message = error.message?.let(::trimmedPrefix).orEmpty()
    if (message.isNotEmpty()) { append(": "); append(message) }
    if (result.length == maxChars) return result.toString()
    if (error is DurableSaveLifetimeRejectedException) {
        error.suppressed.firstOrNull()?.let { failure ->
            append("; suppressed ")
            append(failure::class.java.name)
            val failureMessage = failure.message?.let(::trimmedPrefix).orEmpty()
            if (failureMessage.isNotEmpty()) { append(": "); append(failureMessage) }
        }
    }
    if (result.length == maxChars) return result.toString()
    val stackTrace = error.stackTrace
    val frame = stackTrace.firstOrNull { it.className.startsWith("app.smallthingz.reverb") }
        ?: stackTrace.firstOrNull()
    if (frame != null) {
        append(" @ ")
        append(frame.className, frame.className.lastIndexOf('.') + 1)
        append(".")
        append(frame.methodName)
        if (frame.lineNumber > 0) { append(":"); append(frame.lineNumber.toString()) }
    }
    if (result.length == maxChars) return result.toString()
    var root: Throwable? = null
    var cause = error.cause
    if (cause != null) {
        val seenCauses = IdentityHashMap<Throwable, Boolean>()
        seenCauses[error] = true
        // Keep the deepest finite cause and identity-based cycle behavior when it can be shown.
        while (cause != null && seenCauses.put(cause, true) == null) {
            root = cause
            cause = cause.cause
        }
    }
    root?.let { cause ->
        append("; cause ")
        append(cause::class.java.name)
        if (result.length < maxChars) {
            val causeMessage = cause.message?.let(::trimmedPrefix).orEmpty()
            if (causeMessage.isNotEmpty()) { append(": "); append(causeMessage) }
        }
    }
    return result.toString()
}

internal fun completeRecordingIncidentDowntimes(
    incidents: List<RecordingIncident>,
    resumedAtMillis: Long,
    targetIndices: Set<Int>? = null,
): List<RecordingIncident> {
    var updated: MutableList<RecordingIncident>? = null
    incidents.forEachIndexed { index, incident ->
        if (
            incident.recoveryPending && (targetIndices == null || index in targetIndices) &&
            resumedAtMillis >= incident.occurredAtMillis
        ) {
            val result = updated ?: incidents.toMutableList().also { updated = it }
            result[index] = incident.copy(resumedAtMillis = resumedAtMillis)
        }
    }
    return updated ?: incidents
}

internal object RecordingIncidentStore {
    private var captureSessionPublicationEpoch = Any()

    private data class CaptureResume(val targets: CaptureResumeTargets, val resumedAtMillis: Long)
    // Admission and detach take only this short lock; filesystem work uses the store monitor.
    private val admittedResumes = mutableMapOf<File, CaptureResume>()
    private var admittedCaptureEpoch: Any? = null

    private const val SESSION_MAGIC = 0x52495331 // RIS1
    private const val PROCESS_MAGIC = 0x52495032 // RIP2
    private const val HISTORY_MAGIC = 0x52494831 // RIH1
    private const val SESSION_FORMAT_VERSION = 3
    private const val LEGACY_HISTORY_FORMAT_VERSION = 1
    private const val PREVIOUS_HISTORY_FORMAT_VERSION = 2
    private const val HISTORY_FORMAT_VERSION = 4
    private const val MAX_INCIDENTS = MAX_VISIBLE_RECORDING_INCIDENTS
    private const val MAX_DESCRIPTION_CHARS = 384
    private const val SESSION_FILE_NAME = "recording-session.bin"
    private const val PROCESS_FILE_NAME = "app-process.bin"
    private const val PENDING_SESSION_FILE_NAME = "recording-incident-pending.bin"
    private const val HISTORY_FILE_NAME = "recording-incidents.bin"
    private const val PENDING_MAGIC = 0x52495031 // RIP1
    private const val PENDING_FORMAT_VERSION = 3

    private val mutableHistoryRevision = MutableStateFlow(0L)
    val historyRevision: StateFlow<Long> = mutableHistoryRevision.asStateFlow()
    private val historyMutationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Share history ownership while allowing only one observation writer to wait on the store monitor.
    private val observationMutationScope = CoroutineScope(
        historyMutationScope.coroutineContext + Dispatchers.IO.limitedParallelism(1))
    private val pendingServiceStopIncidentRetries = PendingProcessIncidentRetries()
    private val pendingCaptureInterruptionRetries = PendingProcessIncidentRetries()
    private val historyPublication = IncidentHistoryPublication()
    private var lastUnexpectedErrorAtMillis = 0L
    private val observationIds = java.util.concurrent.atomic.AtomicLong()
    private val observationAdmission = CaptureObservationAdmission()
    private val processStatePublication = AppProcessStatePublication()
    private val appExitCursor = AppProcessInspectionCursor()
    private val currentAppProcess by lazy {
        AppProcessMarker(Process.myPid(), currentProcessStartedAtWallClockMillis())
    }

    fun recordCaptureInputObservation(
        context: Context,
        observedAtMillis: Long,
        reason: CaptureInputObservationReason,
        duration: CaptureObservationDuration? = null,
    ): Boolean {
        val appContext = context.applicationContext
        val reportFailure: (Exception) -> Unit = { reportCaptureObservationWriteFailure(appContext, it) }
        return observationAdmission.submit(observationMutationScope, incidentRoot(appContext), create = {
            RecordingIncident(occurredAtMillis = observedAtMillis.coerceAtLeast(1L),
                resumedAtMillis = if (duration == null) -1L else 0L,
                kind = RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION, pid = Process.myPid(),
                processStartedAtMillis = currentAppProcess.processStartedAtMillis, description = reason.description,
                observationId = observationIds.updateAndGet { Math.incrementExact(it) })
        }, persist = { incident ->
            val first = if (duration == null || duration.isOngoing) incident else {
                incident.copy(resumedAtMillis = duration.historyEndAtMillis(incident.occurredAtMillis))
            }
            var publicationAttempted = false
            persistCaptureInputObservation(
                persist = {
                    synchronized(this@RecordingIncidentStore) {
                        appendIncident(appContext, first, existingOnly = publicationAttempted) {
                            publicationAttempted = true
                        }
                    }
                },
                waitBeforeRetry = { kotlinx.coroutines.delay(it) },
                onFailure = reportFailure,
            )
            if (duration != null && first === incident) {
                // This is a duration anchor in the v4 field, not the wall clock at restoration.
                val end = duration.historyEndAtMillis(incident.occurredAtMillis)
                persistCaptureInputObservation(
                    persist = { synchronized(this@RecordingIncidentStore) { finishCaptureInputObservation(appContext, incident, end) } },
                    waitBeforeRetry = { kotlinx.coroutines.delay(it) },
                    onFailure = reportFailure,
                )
            }
        }, onFailure = reportFailure, duration = duration) != null
    }

    private fun finishCaptureInputObservation(context: Context, incident: RecordingIncident, end: Long) {
        val file = historyFile(context)
        val existing = readHistory(file)
        val index = existing.indexOfFirst { !it.deleted && recordingIncidentReferenceMatches(it, incident) }
        if (index < 0) return
        val row = existing[index]
        if (row.resumedAtMillis == end) {
            writeHistory(file, existing) // Re-prove a potentially failed publication barrier.
            signalHistoryChanged()
        } else if (row.resumedAtMillis == 0L) {
            writeHistory(file, existing.toMutableList().apply { this[index] = row.copy(resumedAtMillis = end) })
            signalHistoryChanged()
        }
    }

    private fun reportCaptureObservationWriteFailure(context: Context, error: Exception) {
        Log.e("RecordingIncidentStore", "Unable to persist audio input observation", error)
        AppFeedbackCenter.post(actionableErrorMessage(context,
            context.getString(R.string.incident_update_failed), error), FeedbackTone.ERROR)
    }

    fun recordUnexpectedErrorInBackground(context: Context, source: String, error: Throwable) {
        val appContext = context.applicationContext
        historyMutationScope.launch {
            try {
                val description = unexpectedErrorIncidentDescription(source, error, MAX_DESCRIPTION_CHARS)
                recordUnexpectedErrorDescription(appContext, description)
            } catch (recordingFailure: Throwable) {
                // Never recurse through the incident system when incident persistence itself fails.
                Log.e("RecordingIncidentStore", "Unable to persist unexpected-error incident", recordingFailure)
            }
        }
    }

    fun recordUnexpectedError(context: Context, source: String, error: Throwable) {
        recordUnexpectedErrorDescription(
            context = context.applicationContext,
            description = unexpectedErrorIncidentDescription(source, error, MAX_DESCRIPTION_CHARS),
        )
    }

    @Synchronized
    private fun recordUnexpectedErrorDescription(context: Context, description: String) {
        val now = System.currentTimeMillis().coerceAtLeast(1L)
        val occurredAtMillis = if (lastUnexpectedErrorAtMillis >= now && lastUnexpectedErrorAtMillis < Long.MAX_VALUE) {
            lastUnexpectedErrorAtMillis + 1L
        } else {
            now
        }
        lastUnexpectedErrorAtMillis = occurredAtMillis
        appendIncident(
            context.applicationContext,
            RecordingIncident(
                occurredAtMillis = occurredAtMillis,
                kind = RecordingIncidentKind.UNEXPECTED_ERROR,
                pid = Process.myPid(),
                processStartedAtMillis = currentAppProcess.processStartedAtMillis,
                description = description,
            ),
        )
    }

    @Synchronized
    fun recoverUnexpectedProcessExitAndMarkCurrent(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val appContext = context.applicationContext
        val file = AtomicFile(File(appContext.noBackupFilesDir, PROCESS_FILE_NAME))
        var prior = readProcessState(file)
        val recovered = recoverAppProcessExits(
            previous = prior,
            current = currentAppProcess,
            cursor = appExitCursor,
            writeState = { state ->
                publishProcessState(file, prior, state)
                prior = state
            },
            findExit = { owner ->
                historicalAppExit(appContext, owner)?.let { exit ->
                    RecordingIncident(
                        occurredAtMillis = exit.timestamp,
                        kind = RecordingIncidentKind.UNEXPECTED_ERROR,
                        exitReason = exit.reason,
                        exitStatus = exit.status,
                        pid = exit.pid,
                        importance = exit.importance,
                        pssKb = exit.pss,
                        rssKb = exit.rss,
                        processStartedAtMillis = owner.marker.processStartedAtMillis,
                        description = exit.description?.trim()?.takeIf { it.isNotEmpty() }
                            ?.take(MAX_DESCRIPTION_CHARS) ?: "Previous app process ended unexpectedly",
                    )
                }
            },
            publishIncident = { incident ->
                val existing = readHistory(historyFile(appContext))
                if (!confirmAlreadyRecordedAppExit(
                        existing, incident.pid, incident.occurredAtMillis, incident.processStartedAtMillis,
                    ) {
                        writeHistory(historyFile(appContext), it)
                    }
                ) appendIncident(appContext, incident)
            },
        )
        return recovered.pending.isNotEmpty()
    }

    /** Existing startup backoff retries capture evidence even when stopped-app recovery is idle. */
    @Synchronized
    fun retryPendingCaptureExitEvidence(context: Context): Boolean =
        resolvePendingSessions(context.applicationContext)

    /** One step of the existing startup retry budget; a settled-empty capture lane does no I/O. */
    fun retryStartupCaptureRecovery(context: Context, previous: Result<Boolean>): Result<Boolean> {
        if (!previous.getOrDefault(true)) return previous
        return runCatching {
            // A failed initial proof may still own an armed marker, not just a pending queue.
            if (previous.isFailure) recoverPriorSessionIfNeeded(context)
            else retryPendingCaptureExitEvidence(context)
        }
    }

    @Synchronized
    fun recoverPriorSessionIfNeeded(context: Context): Boolean {
        val appContext = context.applicationContext
        val markerFile = sessionFile(appContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            confirmMissingCaptureFiles(pendingSessionFile(appContext).baseFile, markerFile.baseFile)
        ) return false
        val capturePending = resolvePendingSessions(appContext)

        val marker = readSession(markerFile) ?: run {
            deleteAtomicDurablyIfPresent(markerFile)
            return capturePending
        }
        if (!marker.armed) {
            deleteAtomicDurablyIfPresent(markerFile)
            return capturePending
        }
        val bootCount = currentBootCount(appContext)
        val currentElapsed = SystemClock.elapsedRealtime()
        if (recoverDeviceRestartedSession(
                marker = marker,
                currentBootCount = bootCount,
                currentWallClockMillis = System.currentTimeMillis(),
                currentElapsedRealtimeMillis = currentElapsed,
                publishIncident = { appendIncident(appContext, it) },
                retireMarker = { deleteAtomicDurablyIfPresent(markerFile) },
            )
        ) return capturePending

        if (markerBelongsToCurrentProcess(marker)) return capturePending
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            appendIncident(
                appContext,
                incidentWithoutExitEvidence(marker, System.currentTimeMillis()),
            )
            deleteAtomicDurablyIfPresent(markerFile)
            return capturePending
        }

        // Preserve the previous armed session before the restarted recorder can overwrite the
        // active marker. ExitInfo can lag process startup, so absence of evidence is not evidence
        // of a clean exit. The pending queue is retried on startup, capture start, and history read.
        // Do not allow the next capture start to overwrite the only durable evidence of the
        // previous armed session. Any read/write failure propagates so capture fails closed.
        enqueuePendingSession(appContext, marker)
        // This marker belongs to a process that is already gone, so the interruption itself is
        // certain even if Android has not published ApplicationExitInfo yet. Surface a
        // provisional incident immediately; the pending queue remains the durable authority for
        // later reason/timestamp enrichment, and appendIncident merges by capture-session ID.
        appendIncident(
            appContext,
            incidentWithoutExitEvidence(
                marker = marker,
                occurredAtMillis = System.currentTimeMillis(),
                description = "Recording process ended while capture was running; exit evidence pending",
            ),
        )
        deleteAtomicDurablyIfPresent(markerFile)
        return resolvePendingSessions(appContext)
    }

    @Synchronized
    fun recordCaptureStarted(
        context: Context,
        continuousRestart: Boolean = false,
    ): KnownCaptureStopToken {
        val appContext = context.applicationContext
        val root = incidentRoot(appContext)
        retryCaptureResume(appContext)
        // Process-local interruption publication/disarm failures have no process-exit evidence
        // to recover while this process remains alive. Resolve them before a fresh capture can
        // replace the armed marker they belong to; failure keeps capture start fail-closed.
        retryPendingCaptureInterruptions(appContext)
        // A prior same-process Service teardown may have failed to publish its provisional
        // incident. Resolve that process-local evidence before a fresh capture can replace the
        // armed marker it belongs to. Failure propagates so capture start remains fail-closed.
        retryPendingServiceStopIncidents(appContext)
        val markerFile = sessionFile(appContext)
        val existing = readSession(markerFile)
        val sameProcessArmed = existing?.armed == true && markerBelongsToCurrentProcess(existing)
        when (captureSessionStartDisposition(sameProcessArmed, continuousRestart)) {
            CaptureSessionStartDisposition.CONTINUE_SESSION -> {
                // A transparent AudioRecord/config restart is still the same logical capture
                // session. Do not reset its arm timestamp or split later incident identity.
                resolvePendingSessions(appContext)
                val token = KnownCaptureStopToken(root, existing, captureSessionPublicationEpoch)
                if (synchronized(admittedResumes) { admittedCaptureEpoch !== token.publicationEpoch }) {
                    token.resumeTargets = readCaptureResumeTargets(appContext, requireNotNull(existing))
                }
                return token
            }
            CaptureSessionStartDisposition.RESOLVE_INTERRUPTED_SESSION -> {
                val marker = requireNotNull(existing)
                appendIncident(
                    appContext,
                    incidentWithoutExitEvidence(
                        marker = marker,
                        occurredAtMillis = System.currentTimeMillis(),
                        description = "Capture restarted after an unresolved interruption",
                    ),
                )
            }
            CaptureSessionStartDisposition.NEW_SESSION -> recoverPriorSessionIfNeeded(appContext)
        }

        resolvePendingSessions(appContext)
        val targets = readCaptureResumeTargets(appContext)
        val marker = ActiveRecordingSessionMarker(
            armed = true,
            pid = Process.myPid(),
            processStartElapsedRealtimeMillis = Process.getStartElapsedRealtime(),
            armedAtMillis = System.currentTimeMillis(),
            armedElapsedRealtimeMillis = SystemClock.elapsedRealtime(),
            packageLastUpdateTimeMillis = packageLastUpdateTime(appContext),
            bootCount = currentBootCount(appContext),
        )
        // Invalidate old process-local tokens even if the new publication barrier fails.
        synchronized(admittedResumes) { captureSessionPublicationEpoch = Any() }
        // An old writer may have admitted its last packet during this arm's recovery reads.
        retryCaptureResume(appContext)
        writeSession(markerFile, marker)
        return KnownCaptureStopToken(root, marker, captureSessionPublicationEpoch).apply { resumeTargets = targets }
    }

    private fun readCaptureResumeTargets(
        context: Context,
        continuing: ActiveRecordingSessionMarker? = null,
    ): CaptureResumeTargets {
        val pending = readPendingSessions(pendingSessionFile(context))
            .filter { it.resumedAtMillis <= 0L }.mapTo(mutableSetOf()) { it.marker }
        val current = continuing?.let { incidentWithoutExitEvidence(it, it.armedAtMillis) }
        val history = readHistory(historyFile(context)).filter {
            it.recoveryPending && (current == null || !recordingIncidentsShareCaptureSession(it, current))
        }
        return CaptureResumeTargets(context, pending, history)
    }

    fun discardUnadmittedCapture(token: KnownCaptureStopToken) {
        synchronized(admittedResumes) { token.resumeTargets = null }
    }

    fun recordCaptureAdmitted(context: Context, token: KnownCaptureStopToken, resumedAtMillis: Long) {
        val appContext = context.applicationContext
        synchronized(admittedResumes) {
            val targets = token.resumeTargets ?: return
            if (targets.appContext !== appContext || token.publicationEpoch !== captureSessionPublicationEpoch ||
                admittedCaptureEpoch === token.publicationEpoch) return
            admittedCaptureEpoch = token.publicationEpoch
            token.resumeTargets = null
            if (targets.pendingMarkers.isEmpty() && targets.historyTargets.isEmpty()) return
            admittedResumes[token.root] = CaptureResume(targets, resumedAtMillis)
        }
        historyMutationScope.launch {
            synchronized(this@RecordingIncidentStore) {
                try {
                    retryCaptureResume(appContext)
                } catch (_: Exception) {
                    // The history reader retries the original time and targets with bounded backoff.
                    signalHistoryChanged()
                }
            }
        }
    }

    private fun retryCaptureResume(context: Context) {
        val root = incidentRoot(context)
        val resume = synchronized(admittedResumes) { admittedResumes[root] } ?: return
        val time = resume.resumedAtMillis
        if (resume.targets.pendingMarkers.isNotEmpty()) {
            val file = pendingSessionFile(context)
            val pending = readPendingSessions(file)
            // Re-publish a matching visible value as well: a prior attempt can fail its
            // directory barrier after exposing the new pending bytes.
            if (pending.any { it.marker in resume.targets.pendingMarkers }) {
                writePendingSessions(file, pending.map { owner ->
                    if (owner.marker in resume.targets.pendingMarkers && owner.resumedAtMillis <= 0L)
                        owner.copy(resumedAtMillis = time) else owner
                })
            }
        }
        val file = historyFile(context)
        // readHistory first republishes any visible history whose directory barrier failed.
        val existing = readHistory(file)
        val indices = resume.targets.historyTargets.mapNotNullTo(mutableSetOf()) {
            recordingIncidentMutationIndex(existing, it)
        }
        // Exit evidence may replace a provisional row (or restore an evicted one) after arm.
        for (marker in resume.targets.pendingMarkers) {
            val session = incidentWithoutExitEvidence(marker, marker.armedAtMillis)
            existing.indices.filterTo(indices) { recordingIncidentsShareCaptureSession(existing[it], session) }
        }
        val updated = completeRecordingIncidentDowntimes(existing, time, indices)
        if (updated !== existing) {
            writeHistory(file, updated)
            signalHistoryChanged()
        }
        synchronized(admittedResumes) { admittedResumes.remove(root) }
    }

    @Synchronized
    fun recordCaptureServiceStopped(context: Context, description: String) {
        val appContext = context.applicationContext
        // Earlier terminal evidence owns this arm until its publication and retirement settle.
        if (runCatching { retryPendingCaptureInterruptions(appContext) }.isFailure) return
        val stoppedAtMillis = System.currentTimeMillis()
        val stoppedAtElapsedRealtimeMillis = SystemClock.elapsedRealtime()
        val retry = PendingProcessIncidentRetry(
            root = incidentRoot(appContext),
            occurredAtMillis = stoppedAtMillis,
            description = description,
            expectedPid = Process.myPid(),
            expectedProcessStartElapsedRealtimeMillis = Process.getStartElapsedRealtime(),
            occurredAtElapsedRealtimeMillis = stoppedAtElapsedRealtimeMillis,
            publicationEpoch = captureSessionPublicationEpoch,
        )
        val markerFile = sessionFile(appContext)
        val marker = try {
            readSession(markerFile)
        } catch (_: IOException) {
            // The marker itself remains durable evidence. Remember that this live process did
            // cross a Service-stop boundary and retry once the marker becomes readable.
            enqueueServiceStopIncidentRetry(retry)
            return
        } ?: return
        if (!marker.matches(retry)) {
            // A prior-process armed marker belongs to startup recovery, not this Service lifetime.
            return
        }

        // Service-only teardown may not produce ApplicationExitInfo. Record the outage now but
        // keep the marker armed so a subsequent process death can enrich this same session.
        val incident = incidentWithoutExitEvidence(
            marker = marker,
            occurredAtMillis = stoppedAtMillis,
            description = description,
        )
        if (runCatching { appendIncident(appContext, incident) }.isFailure) {
            enqueueServiceStopIncidentRetry(retry.copy(incident = incident))
        }
    }

    @Synchronized
    fun recordCaptureInterrupted(context: Context, description: String) {
        val appContext = context.applicationContext
        // Earlier terminal evidence owns this arm until its publication and retirement settle.
        if (runCatching { retryPendingCaptureInterruptions(appContext) }.isFailure) return
        val interruptedAtMillis = System.currentTimeMillis()
        val interruptedAtElapsedRealtimeMillis = SystemClock.elapsedRealtime()
        val retry = PendingProcessIncidentRetry(
            root = incidentRoot(appContext),
            occurredAtMillis = interruptedAtMillis,
            description = description,
            expectedPid = Process.myPid(),
            expectedProcessStartElapsedRealtimeMillis = Process.getStartElapsedRealtime(),
            occurredAtElapsedRealtimeMillis = interruptedAtElapsedRealtimeMillis,
            publicationEpoch = captureSessionPublicationEpoch,
        )
        val file = sessionFile(appContext)
        val marker = try {
            readSession(file)
        } catch (_: IOException) {
            // The marker itself remains durable evidence, but a same-process outage has no
            // ApplicationExitInfo to make this incident visible later. Keep a process-local retry
            // bound to this process lifetime and wake the history reader so transient I/O can
            // recover without waiting for capture to restart or the process to die.
            enqueueCaptureInterruptionRetry(retry)
            return
        } ?: return
        if (!marker.matches(retry)) return

        val incident = incidentWithoutExitEvidence(
            marker = marker,
            occurredAtMillis = interruptedAtMillis,
            description = description,
        )
        // Persist the incident before disarming the session. If either history publication or
        // marker retirement is transiently unavailable, retain a process-local retry. Leaving an
        // armed marker forever after the incident is already durable can otherwise misattribute a
        // much later process exit to capture that had already stopped.
        if (runCatching { appendIncident(appContext, incident) }.isFailure) {
            enqueueCaptureInterruptionRetry(retry.copy(incident = incident))
            return
        }
        if (!disarmInterruptedSession(file, marker)) {
            enqueueCaptureInterruptionRetry(retry.copy(incident = incident))
        }
    }

    @Synchronized
    fun beginKnownCaptureStop(context: Context): KnownCaptureStopToken {
        val appContext = context.applicationContext
        val file = sessionFile(appContext)
        var marker = readSession(file)
        if (marker?.armed == true && !markerBelongsToCurrentProcess(marker)) {
            recoverPriorSessionIfNeeded(appContext)
            marker = readSession(file)
            if (marker?.armed == true && !markerBelongsToCurrentProcess(marker)) {
                throw IOException("Known Stop cannot reserve an unresolved previous capture session")
            }
        }
        return KnownCaptureStopToken(incidentRoot(appContext).absoluteFile, marker, captureSessionPublicationEpoch)
    }

    @Synchronized
    fun recordKnownCaptureStopDrainFailure(context: Context, token: KnownCaptureStopToken) {
        recordTokenInterruption(context, token, "Capture stopped before buffered audio could be durably sealed",
            requireLiveMarker = false)
    }

    @Synchronized
    fun recordAutomaticStopFailure(context: Context, token: KnownCaptureStopToken, description: String) {
        recordTokenInterruption(context, token, description, requireLiveMarker = true)
    }

    private fun recordTokenInterruption(
        context: Context,
        token: KnownCaptureStopToken,
        description: String,
        requireLiveMarker: Boolean,
    ) {
        val appContext = context.applicationContext
        val root = incidentRoot(appContext)
        val marker = token.marker ?: return
        if (!marker.armed || !token.owns(root, captureSessionPublicationEpoch, marker)) return
        val interruptedAtMillis = System.currentTimeMillis()
        val interruptedAtElapsedRealtimeMillis = SystemClock.elapsedRealtime()
        val retry = PendingProcessIncidentRetry(
            root = root,
            occurredAtMillis = interruptedAtMillis,
            description = description,
            expectedPid = marker.pid,
            expectedProcessStartElapsedRealtimeMillis = marker.processStartElapsedRealtimeMillis,
            occurredAtElapsedRealtimeMillis = interruptedAtElapsedRealtimeMillis,
            publicationEpoch = token.publicationEpoch,
            incident = if (requireLiveMarker) null else incidentWithoutExitEvidence(marker, interruptedAtMillis, description),
            stopToken = token,
        )
        if (runCatching { persistTokenInterruption(appContext, retry, token) }.isFailure) {
            enqueueCaptureInterruptionRetry(retry)
        }
    }

    @Synchronized
    fun completeKnownCaptureStop(context: Context, token: KnownCaptureStopToken): DeferredKnownCaptureStopResult {
        val appContext = context.applicationContext
        val root = incidentRoot(appContext).absoluteFile
        if (root != token.root || token.publicationEpoch !== captureSessionPublicationEpoch) {
            return DeferredKnownCaptureStopResult.SUPERSEDED
        }
        var superseded = false
        val result = recordKnownCaptureStopOwned(appContext, ownsMarker = { current ->
            token.owns(root, captureSessionPublicationEpoch, current).also { owned ->
                superseded = !owned
                if (owned) token.retirementAttempted = true
            }
        })
        if (superseded) return DeferredKnownCaptureStopResult.SUPERSEDED
        return when (result) {
            KnownCaptureStopResult.DURABLE -> DeferredKnownCaptureStopResult.DURABLE
            KnownCaptureStopResult.FAILED_REARMED -> DeferredKnownCaptureStopResult.FAILED_REARMED
            KnownCaptureStopResult.FAILED_UNCERTAIN -> DeferredKnownCaptureStopResult.FAILED_UNCERTAIN
        }
    }

    @Synchronized
    fun recordKnownCaptureStop(context: Context): KnownCaptureStopResult = recordKnownCaptureStopOwned(context)

    private fun recordKnownCaptureStopOwned(
        context: Context,
        ownsMarker: (ActiveRecordingSessionMarker?) -> Boolean = { true },
    ): KnownCaptureStopResult {
        val appContext = context.applicationContext
        val file = sessionFile(appContext)
        return completeKnownCaptureStop(
            retryPendingEvidence = {
                retryPendingCaptureInterruptions(appContext)
                retryPendingServiceStopIncidents(appContext)
            },
            readMarker = { readSession(file) },
            isArmed = { it.armed },
            belongsToCurrentProcess = ::markerBelongsToCurrentProcess,
            recoverPriorSession = { recoverPriorSessionIfNeeded(appContext) },
            confirmDisarmed = { marker ->
                if (readSession(file) != marker) {
                    throw IOException("Disarmed recording session changed before durable confirmation")
                }
                // Reuse the descriptor-bound payload/publication/directory proof; an earlier
                // readable false marker may have survived a failed publication barrier.
                writeSession(file, marker)
            },
            retainUncertainEvidence = { marker ->
                val interruptedAtMillis = System.currentTimeMillis()
                val interruptedAtElapsedRealtimeMillis = SystemClock.elapsedRealtime()
                val description = "Capture stopped because known-Stop incident state could not be persisted"
                enqueueCaptureInterruptionRetry(
                    PendingProcessIncidentRetry(
                        root = incidentRoot(appContext),
                        occurredAtMillis = interruptedAtMillis,
                        description = description,
                        expectedPid = marker.pid,
                        expectedProcessStartElapsedRealtimeMillis = marker.processStartElapsedRealtimeMillis,
                        occurredAtElapsedRealtimeMillis = interruptedAtElapsedRealtimeMillis,
                        publicationEpoch = captureSessionPublicationEpoch,
                        incident = incidentWithoutExitEvidence(marker, interruptedAtMillis, description),
                    ),
                )
            },
            disarm = { marker -> writeSession(file, marker.copy(armed = false)) },
            remove = { deleteAtomicDurablyIfPresent(file) },
            restore = { marker -> writeSession(file, marker) },
            ownsMarker = ownsMarker,
        )
    }

    @Synchronized
    fun readIncidents(context: Context): List<RecordingIncident> {
        val appContext = context.applicationContext
        retryCaptureResume(appContext)
        // Same-process capture interruptions can fail while reading/writing the session/history
        // files. Retry both publication and exact-session disarm on every bounded UI history read.
        retryPendingCaptureInterruptions(appContext)
        // Same-process Service-stop publication failures have no ApplicationExitInfo to recover
        // while this process remains alive. Retry that process-local evidence first; exceptions
        // intentionally feed the UI's bounded history-read backoff.
        retryPendingServiceStopIncidents(appContext)
        // Application startup recovery is best-effort. Every history read is retried by the UI,
        // so retry the complete prior-session recovery here too; otherwise one transient startup
        // failure can leave an armed previous-process marker invisible until capture starts again.
        recoverPriorSessionIfNeeded(appContext)
        recoverUnexpectedProcessExitAndMarkCurrent(appContext)
        val root = incidentRoot(appContext)
        val incidents = readHistory(historyFile(appContext)).filterNot { it.deleted }.map { incident ->
            if (incident.kind != RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION || incident.resumedAtMillis != 0L) {
                incident
            } else {
                val ongoing = observationAdmission.ongoingDuration(root, incident)
                if (ongoing == null) incident.copy(resumedAtMillis = -1L)
                else incident.copy(ongoingPolicyDuration = ongoing)
            }
        }
        // Only a complete authoritative history read ends the failure episode. A successful
        // internal read/write during still-failing recovery must not reset its wake-up budget.
        if (historyPublication.completeHistoryRead(historyFile(appContext).baseFile)) signalHistoryChanged()
        return incidents
    }

    fun deleteIncidentInBackground(context: Context, incident: RecordingIncident) =
        deleteIncidentsInBackground(context, listOf(incident))

    fun deleteIncidentsInBackground(context: Context, incidents: List<RecordingIncident>) {
        if (incidents.isEmpty()) return
        val appContext = context.applicationContext
        val targets = incidents.toList()
        historyMutationScope.launch {
            runIncidentHistoryMutation(
                mutation = { deleteIncidents(appContext, targets) },
                onFailure = {
                    AppFeedbackCenter.post(
                        actionableErrorMessage(appContext, appContext.getString(R.string.incident_update_failed), it),
                        FeedbackTone.ERROR,
                    )
                },
            )
        }
    }

    @Synchronized
    private fun deleteIncidents(context: Context, targets: List<RecordingIncident>) {
        val file = historyFile(context)
        val existing = readHistory(file)
        val updated = markRecordingIncidentsDeleted(existing, targets) ?: return
        // Rewriting existing tombstones also confirms a possibly failed prior directory barrier.
        writeHistory(file, updated)
        signalHistoryChanged()
    }

    fun toggleIncidentAcknowledgedInBackground(context: Context, incident: RecordingIncident) {
        val appContext = context.applicationContext
        // The card tap has already committed a durable-history mutation from the user's
        // perspective. Transfer it to process lifetime before returning to the UI; Activity or
        // Compose disposal may cancel presentation work but must not revoke this accepted toggle.
        historyMutationScope.launch {
            runIncidentHistoryMutation(
                mutation = { toggleIncidentAcknowledged(appContext, incident) },
                onFailure = {
                    AppFeedbackCenter.post(
                        actionableErrorMessage(appContext, appContext.getString(R.string.incident_update_failed), it),
                        FeedbackTone.ERROR,
                    )
                },
            )
        }
    }

    @Synchronized
    fun toggleIncidentAcknowledged(context: Context, incident: RecordingIncident): List<RecordingIncident> {
        val appContext = context.applicationContext
        val file = historyFile(appContext)
        val existing = readHistory(file)
        val updated = toggleRecordingIncidentAcknowledgementInHistory(
            existing, incident, System.currentTimeMillis(),
        ) ?: return existing
        writeHistory(file, updated)
        signalHistoryChanged()
        return updated
    }

    private fun markerBelongsToCurrentProcess(marker: ActiveRecordingSessionMarker): Boolean =
        marker.pid == Process.myPid() &&
            marker.processStartElapsedRealtimeMillis == Process.getStartElapsedRealtime()

    private fun ActiveRecordingSessionMarker.matches(retry: PendingProcessIncidentRetry): Boolean =
        retry.publicationEpoch === captureSessionPublicationEpoch && processLocalIncidentMarkerMatches(
            armed = armed,
            markerPid = pid,
            markerProcessStartElapsedRealtimeMillis = processStartElapsedRealtimeMillis,
            markerArmedElapsedRealtimeMillis = armedElapsedRealtimeMillis,
            expectedPid = retry.expectedPid,
            expectedProcessStartElapsedRealtimeMillis = retry.expectedProcessStartElapsedRealtimeMillis,
            stopOccurredAtElapsedRealtimeMillis = retry.occurredAtElapsedRealtimeMillis,
        )

    private fun enqueueServiceStopIncidentRetry(retry: PendingProcessIncidentRetry) {
        pendingServiceStopIncidentRetries.enqueue(retry)
        // StateFlow retains the latest revision even with no active UI. A live UI immediately
        // enters its existing read/backoff loop; a later UI load also sees the incremented value.
        signalHistoryChanged()
    }

    private fun enqueueCaptureInterruptionRetry(retry: PendingProcessIncidentRetry) {
        // A pending interruption blocks fresh capture before marker replacement, so another retry
        // from the same process lifetime still refers to that unresolved armed session. Keep the
        // first outage boundary instead of growing an unbounded in-memory queue while I/O is sick.
        pendingCaptureInterruptionRetries.enqueue(retry)
        // Reuse the history revision as a process-local retry trigger. The UI collector already
        // performs bounded backoff, and recordCaptureStarted retries again before marker replacement.
        signalHistoryChanged()
    }

    private fun disarmInterruptedSession(
        file: AtomicFile,
        marker: ActiveRecordingSessionMarker,
    ): Boolean {
        if (runCatching { writeSession(file, marker.copy(armed = false)) }.isSuccess) return true
        return runCatching { deleteAtomicDurablyIfPresent(file) }.isSuccess
    }

    private fun retryPendingCaptureInterruptions(context: Context) {
        pendingCaptureInterruptionRetries.retryOwned(incidentRoot(context)) { retry ->
            val stopToken = retry.stopToken
            if (stopToken != null) {
                persistTokenInterruption(context, retry, stopToken)
                return@retryOwned
            }
            val markerFile = sessionFile(context)
            val marker = readSession(markerFile)
            if (marker == null) {
                when (atomicFileRegularBackingState(markerFile.baseFile)) {
                    StoragePathState.MISSING -> {
                        // If history was already built before marker retirement failed, keep that
                        // incident. With no marker left there is no exact session identity from
                        // which an earlier read failure can safely synthesize one.
                        completeMissingIncidentMarkerRetry(
                            baseFile = markerFile.baseFile,
                            preserveIncident = { retry.incident?.let { appendIncident(context, it) } },
                            retireRetry = {}, // The queue retires only after this barrier succeeds.
                        )
                        return@retryOwned
                    }
                    StoragePathState.PRESENT,
                    StoragePathState.UNAVAILABLE,
                    -> throw IOException(
                        "Unable to resolve armed session for pending capture interruption",
                    )
                }
            }
            val resolvedMarker = requireNotNull(marker)
            val markerMatches = resolvedMarker.matches(retry)
            val incident = retry.incident ?: if (markerMatches) {
                incidentWithoutExitEvidence(
                    marker = resolvedMarker,
                    occurredAtMillis = retry.occurredAtMillis,
                    description = retry.description,
                )
            } else {
                // Never retarget a retry whose session identity could not be read originally at a
                // newer/prior marker from the same process lifetime.
                return@retryOwned
            }
            appendIncident(context, incident)
            if (markerMatches && !disarmInterruptedSession(markerFile, resolvedMarker)) {
                throw IOException("Unable to retire session after pending capture interruption")
            }
        }
    }

    private fun persistTokenInterruption(
        context: Context,
        retry: PendingProcessIncidentRetry,
        token: KnownCaptureStopToken,
    ) {
        val file = sessionFile(context)
        val incident = retry.incident ?: run {
            // A full-buffer check can also run before fresh input arms. An old clean Stop
            // from this Service has no interruption to publish.
            if (!token.owns(retry.root, captureSessionPublicationEpoch, readSession(file))) return
            incidentWithoutExitEvidence(requireNotNull(token.marker), retry.occurredAtMillis, retry.description).also {
                retry.incident = it
            }
        }
        appendIncident(context, incident)
        val current = readSession(file)
        if (!token.owns(retry.root, captureSessionPublicationEpoch, current)) return
        token.retirementAttempted = true
        if (current == null) {
            deleteAtomicDurablyIfPresent(file)
        } else if (!disarmInterruptedSession(file, current)) {
            throw IOException("Unable to retire session after failed Stop drain")
        }
    }

    private fun retryPendingServiceStopIncidents(context: Context) {
        pendingServiceStopIncidentRetries.retryOwned(incidentRoot(context)) { retry ->
            var incident = retry.incident
            if (incident == null) {
                val markerFile = sessionFile(context)
                val marker = readSession(markerFile)
                if (marker == null) {
                    when (atomicFileRegularBackingState(markerFile.baseFile)) {
                        StoragePathState.MISSING -> {
                            return@retryOwned
                        }
                        StoragePathState.PRESENT,
                        StoragePathState.UNAVAILABLE,
                        -> throw IOException(
                            "Unable to resolve armed session for pending Service-stop incident",
                        )
                    }
                }
                val resolvedMarker = requireNotNull(marker)
                if (!resolvedMarker.matches(retry)) {
                    // The only matching durable marker is gone or no longer armed. Never retarget
                    // this old stop at a newer/prior capture session.
                    return@retryOwned
                }
                incident = incidentWithoutExitEvidence(
                    marker = resolvedMarker,
                    occurredAtMillis = retry.occurredAtMillis,
                    description = retry.description,
                )
            }
            appendIncident(context, requireNotNull(incident))
        }
    }

    private fun enqueuePendingSession(
        context: Context,
        marker: ActiveRecordingSessionMarker,
    ) {
        val file = pendingSessionFile(context)
        val existing = readPendingSessions(file)
        publishPendingRecordingSession(existing, marker, currentAppProcess.processStartedAtMillis) {
            writePendingSessions(file, it)
        }
    }

    private fun resolvePendingSessions(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val file = pendingSessionFile(context)
        val pending = readPendingSessions(file)
        if (pending.isEmpty()) {
            deleteAtomicDurablyIfPresent(file)
            return false
        }

        return resolvePendingCaptureExitEvidence(
            pending = pending,
            findIncident = { owner ->
                historicalExit(context, owner)?.let { exit ->
                    incidentFromExit(owner.marker, exit, owner.resumedAtMillis)
                }
            },
            publishObservedIncident = { incident ->
                appendIncident(context, incident, incomingExitObserved = true)
            },
            writeRemaining = { writePendingSessions(file, it) },
        )
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun historicalAppExit(
        context: Context,
        owner: PendingAppProcessExit,
    ): ApplicationExitInfo? {
        val marker = owner.marker
        if (marker.pid <= 0 || marker.processStartedAtMillis <= 0L) return null
        return queryOptionalAppExitEvidence {
            context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(context.packageName, marker.pid, 32)
                ?.asSequence()
                ?.filter { info -> appExitTimestampMatches(owner, info.pid, info.timestamp) }
                ?.minByOrNull(ApplicationExitInfo::getTimestamp)
        }
    }

    private fun historicalExit(
        context: Context,
        owner: PendingRecordingSession,
    ): ApplicationExitInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || owner.endedByMillis <= 0L) return null
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        return runCatching {
            manager.getHistoricalProcessExitReasons(context.packageName, owner.marker.pid, 32)
                .asSequence()
                .filter { info ->
                    pendingCaptureExitTimestampMatches(owner, info.pid, info.timestamp)
                }
                .minByOrNull(ApplicationExitInfo::getTimestamp)
        }.getOrNull()
    }

    internal fun recoverDeviceRestartedSession(
        marker: ActiveRecordingSessionMarker,
        currentBootCount: Int,
        currentWallClockMillis: Long,
        currentElapsedRealtimeMillis: Long,
        publishIncident: (RecordingIncident) -> Unit,
        retireMarker: () -> Unit,
    ): Boolean {
        if (!marker.armed) return false
        val restarted = if (marker.bootCount >= 0 && currentBootCount >= 0) {
            marker.bootCount != currentBootCount
        } else {
            // Legacy/unavailable metadata retains the existing positive uptime-reset evidence.
            // A wall-clock change alone is never proof of a device restart.
            marker.armedElapsedRealtimeMillis > currentElapsedRealtimeMillis
        }
        if (!restarted) return false
        publishIncident(incidentFromDeviceRestart(
            marker, currentWallClockMillis, currentElapsedRealtimeMillis,
        ))
        // Keep the exact active owner retryable until history publication is durably acknowledged.
        retireMarker()
        return true
    }

    private fun incidentFromDeviceRestart(
        marker: ActiveRecordingSessionMarker,
        currentWallClockMillis: Long,
        currentElapsedRealtimeMillis: Long,
    ): RecordingIncident {
        val estimatedBootMillis =
            (currentWallClockMillis - currentElapsedRealtimeMillis).coerceAtLeast(marker.armedAtMillis)
        return incidentWithoutExitEvidence(
            marker = marker,
            occurredAtMillis = estimatedBootMillis,
            description = "Device restarted while capture was running",
        )
    }

    private fun incidentWithoutExitEvidence(
        marker: ActiveRecordingSessionMarker,
        occurredAtMillis: Long,
        description: String = "Recording process ended while capture was running",
    ): RecordingIncident = RecordingIncident(
        occurredAtMillis = occurredAtMillis.coerceAtLeast(marker.armedAtMillis),
        resumedAtMillis = 0L,
        kind = RecordingIncidentKind.UNEXPECTED_SHUTDOWN,
        exitReason = ApplicationExitInfo.REASON_UNKNOWN,
        pid = marker.pid,
        processStartedAtMillis = recordingSessionProcessStartedAtMillis(marker),
        captureArmedAtMillis = marker.armedAtMillis,
        description = description,
    )

    private fun currentProcessStartedAtWallClockMillis(): Long {
        val elapsedSinceStart = SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()
        if (elapsedSinceStart < 0L) return -1L
        return (System.currentTimeMillis() - elapsedSinceStart).coerceAtLeast(1L)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun incidentFromExit(
        marker: ActiveRecordingSessionMarker,
        exit: ApplicationExitInfo,
        resumedAtMillis: Long,
    ): RecordingIncident {
        val processStartedAtMillis = recordingSessionProcessStartedAtMillis(marker)
        val description = exit.description
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(MAX_DESCRIPTION_CHARS)
        return RecordingIncident(
            occurredAtMillis = exit.timestamp,
            resumedAtMillis = resumedAtMillis,
            kind = RecordingIncidentKind.UNEXPECTED_SHUTDOWN,
            exitReason = exit.reason,
            exitStatus = exit.status,
            pid = exit.pid,
            importance = exit.importance,
            pssKb = exit.pss,
            rssKb = exit.rss,
            processStartedAtMillis = processStartedAtMillis,
            captureArmedAtMillis = marker.armedAtMillis,
            description = description,
        )
    }

    private fun historyRetainingReplayableDeletions(
        context: Context,
        existing: List<RecordingIncident>,
        incoming: RecordingIncident,
    ): List<RecordingIncident> = compactRecordingIncidentDeletions(existing, incoming) {
            // Durable owners are serialized by this store's monitor; observation admission supplies
            // a bounded exact snapshot without acquiring the store monitor in the reverse direction.
            // A failed durable read is not proof that an owner is absent.
            val active = readSession(sessionFile(context))?.takeIf { it.armed }
            val pending = readPendingSessions(pendingSessionFile(context))
            val process = readProcessState(
                AtomicFile(File(context.noBackupFilesDir, PROCESS_FILE_NAME)), requireCompactedOwners = true,
            )
            RecordingIncidentReplayOwners(
                captureSessions = (pending.map { it.marker } + listOfNotNull(active)).map { marker ->
                    incidentWithoutExitEvidence(marker, marker.armedAtMillis)
                },
                exactIncidents = pendingCaptureInterruptionRetries.incidents(incidentRoot(context)) +
                    pendingServiceStopIncidentRetries.incidents(incidentRoot(context)) +
                    observationAdmission.incidents(incidentRoot(context)),
                appProcessPid = process?.current?.pid ?: 0,
                appProcessStartedAtMillis = process?.current?.processStartedAtMillis ?: -1L,
                pendingAppProcesses = process?.pending.orEmpty().map { it.marker },
            )
    }

    private fun appendIncident(
        context: Context,
        incident: RecordingIncident,
        incomingExitObserved: Boolean = false,
        existingOnly: Boolean = false,
        onPublicationStarted: () -> Unit = {},
    ) {
        val file = historyFile(context)
        val previous = readHistory(file)
        val existing = historyRetainingReplayableDeletions(context, previous, incident)
        val sessionIndex = existing.indexOfFirst { candidate ->
            candidate.kind == incident.kind &&
                recordingIncidentsShareCaptureSession(candidate, incident)
        }
        val index = if (sessionIndex >= 0) sessionIndex else existing.indexOfFirst { candidate ->
            recordingIncidentReferenceMatches(candidate, incident)
        }
        // An uncertain publication is resolved by readHistory before retry. A record evicted
        // since that publication is no longer a candidate for reinsertion.
        if (existingOnly && index < 0) return
        val updated = if (index >= 0) {
            existing.toMutableList().apply {
                this[index] = mergeRecordingIncidentEvidence(this[index], incident, incomingExitObserved)
            }.sortedBy { it.occurredAtMillis }
        } else {
            appendRecordingIncidentPreservingDeletions(existing, incident, MAX_INCIDENTS)
        }
        if (updated == previous) {
            // A retried append may find bytes published before a failed directory barrier,
            // including after process replacement. Re-establish write-ahead proof before its
            // caller is allowed to retire the armed/pending capture owner.
            writeHistory(file, previous)
            return
        }
        writeHistory(file, updated, onPublicationStarted)
        signalHistoryChanged()
    }

    private fun signalHistoryChanged() {
        mutableHistoryRevision.value = mutableHistoryRevision.value + 1L
    }

    private fun packageLastUpdateTime(context: Context): Long = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
    }.getOrDefault(0L)

    private fun currentBootCount(context: Context): Int = readOptionalRecordingBootCount {
        Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
    }

    // Lexical ownership only: do not resolve symlinks or replace the existing backing-file checks.
    private fun incidentRoot(context: Context): File = context.noBackupFilesDir.absoluteFile
    private fun sessionFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, SESSION_FILE_NAME))
    private fun pendingSessionFile(context: Context) =
        AtomicFile(File(context.noBackupFilesDir, PENDING_SESSION_FILE_NAME))
    private fun historyFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, HISTORY_FILE_NAME))

    private fun deleteAtomicDurablyIfPresent(file: AtomicFile) {
        deleteIncidentAtomicStateDurably(file.baseFile, removePresent = file::delete)
    }

    private fun readProcessState(file: AtomicFile, requireCompactedOwners: Boolean = false): AppProcessRecoveryState? {
        val observed = readAtomic(file, "app process state", ::readProcessStatePayload)
        val confirmed = processStatePublication.confirmRead(file.baseFile, observed) { writeProcessState(file, it) }
        // Tombstone pruning needs durable eviction even if it runs before stopped-app recovery.
        if (requireCompactedOwners && confirmed?.needsCompaction == true) {
            return AppProcessRecoveryState(confirmed.current, confirmed.pending).also {
                publishProcessState(file, confirmed, it)
            }
        }
        return confirmed
    }

    private fun publishProcessState(file: AtomicFile, prior: AppProcessRecoveryState?, target: AppProcessRecoveryState) {
        processStatePublication.write(file.baseFile, prior, target) { started ->
            writeProcessState(file, target, started)
        }
    }

    internal fun readProcessStatePayload(input: DataInputStream): AppProcessRecoveryState {
        if (input.readInt() != PROCESS_MAGIC) throw IOException("Invalid app process state magic")
        val version = input.readUnsignedByte()
        if (version != 1 && version != PROCESS_FORMAT_VERSION) {
            throw IOException("Unsupported app process state version $version")
        }
        fun readMarker(source: DataInputStream): AppProcessMarker {
            val marker = AppProcessMarker(source.readInt(), source.readLong())
            if (marker.pid <= 0 || marker.processStartedAtMillis <= 0L) {
                throw IOException("Invalid app process marker")
            }
            return marker
        }
        val current = readMarker(input)
        if (version == 1) return AppProcessRecoveryState(current, sourceVersion = version)
        val count = input.readInt()
        if (count < 0) {
            throw IOException("Invalid pending app process count")
        }
        fun readOwner(source: DataInputStream): PendingAppProcessExit {
            val marker = readMarker(source)
            val endedByMillis = source.readLong()
            if (endedByMillis <= 0L) throw IOException("Invalid app process exit boundary")
            return PendingAppProcessExit(marker, endedByMillis)
        }
        if (count <= MAX_PENDING_APP_PROCESSES) {
            return AppProcessRecoveryState(current, List(count) { readOwner(input) })
        }
        // V2 had no product limit and could persist a rotated order. Validate even the owners
        // we evict. The enclosing exact-EOF and descriptor checks precede any compaction write.
        // A failed rename may leave the prior file. Bind every owner byte, including evictions,
        // so an unrelated replacement with the same retained shortlist cannot authorize replay.
        val digest = MessageDigest.getInstance("SHA-256")
        val owners = DataInputStream(DigestInputStream(input, digest))
        val block = ByteArray(RecordingMarkerWire.PROCESS_OWNERS_PER_BLOCK * RecordingMarkerWire.PROCESS_OWNER_BYTES)
        val newest = LongArray(MAX_PENDING_APP_PROCESSES * 3)
        var remaining = count
        var retained = 0
        while (remaining > 0) {
            val rows = minOf(remaining, RecordingMarkerWire.PROCESS_OWNERS_PER_BLOCK)
            owners.readFully(block, 0, rows * RecordingMarkerWire.PROCESS_OWNER_BYTES)
            retained = RecordingMarkerWire.selectProcessOwners(block, rows, newest, retained)
            if (retained < 0) throw IOException("Invalid legacy pending app process state")
            remaining -= rows
        }
        val bounded = List(retained) {
            val offset = it * 3
            PendingAppProcessExit(AppProcessMarker(newest[offset].toInt(), newest[offset + 1]), newest[offset + 2])
        }
        return AppProcessRecoveryState(current, bounded, oversizedOwnerDigest = digest.digest().asList())
    }

    private fun writeProcessState(
        file: AtomicFile,
        state: AppProcessRecoveryState,
        onPublicationStarted: () -> Unit = {},
    ) {
        writeAtomic(file, onPublicationStarted) { output -> writeProcessStatePayload(output, state) }
    }

    internal fun writeProcessStatePayload(output: DataOutputStream, state: AppProcessRecoveryState) {
        if (state.pending.size > MAX_PENDING_APP_PROCESSES) throw IOException("Too many pending app processes")
        output.writeInt(PROCESS_MAGIC)
        output.writeByte(PROCESS_FORMAT_VERSION)
        output.writeInt(state.current.pid)
        output.writeLong(state.current.processStartedAtMillis)
        output.writeInt(state.pending.size)
        state.pending.forEach { owner ->
            output.writeInt(owner.marker.pid)
            output.writeLong(owner.marker.processStartedAtMillis)
            output.writeLong(owner.endedByMillis)
        }
    }

    private fun readSession(file: AtomicFile): ActiveRecordingSessionMarker? =
        readAtomic(file, "recording session", ::readSessionPayload)

    internal fun readSessionPayload(input: DataInputStream): ActiveRecordingSessionMarker {
        if (input.readInt() != SESSION_MAGIC) throw IOException("Invalid recording session magic")
        val version = input.readUnsignedByte()
        if (version != 2 && version != SESSION_FORMAT_VERSION) {
            throw IOException("Unsupported recording session version $version")
        }
        return readSessionMarker(input, hasBootCount = version >= 3)
    }

    private fun writeSession(file: AtomicFile, marker: ActiveRecordingSessionMarker) {
        writeAtomic(file) { output -> writeSessionPayload(output, marker) }
    }

    internal fun writeSessionPayload(output: DataOutputStream, marker: ActiveRecordingSessionMarker) {
        output.writeInt(SESSION_MAGIC)
        output.writeByte(SESSION_FORMAT_VERSION)
        writeSessionMarker(output, marker)
    }

    // Captured only after exact EOF and a barrier for the pinned queue in this directory.
    private data class CaptureQueueRevision(val base: File, val directoryIdentity: String, val descriptorIdentity: String)
    private var confirmedLegacyQueue: CaptureQueueRevision? = null

    private fun confirmLegacyQueueRevision(base: File, descriptorIdentity: String): CaptureQueueRevision {
        val directory = requireNotNull(base.parentFile)
        val identity = resolveDirectoryIdentity(directory)
        val revision = CaptureQueueRevision(base, identity, descriptorIdentity)
        fun requireCurrent() {
            if (!atomicFileReadDescriptorRemainsCurrent(base, descriptorIdentity) ||
                resolveDirectoryIdentity(directory) != identity
            ) throw IOException("Pending capture queue changed during publication confirmation")
        }
        requireCurrent()
        if (revision != confirmedLegacyQueue) {
            // Pin the actual directory that we sync. A path-only barrier can follow a swap.
            try {
                val opened = Os.open(directory.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
                withOwnedResource(opened, release = { Os.close(it) }) { fd ->
                    val stat = Os.fstat(fd)
                    if (!OsConstants.S_ISDIR(stat.st_mode) || identity != "dirstat:${stat.st_dev}:${stat.st_ino}") {
                        throw IOException("Unable to bind pending capture directory")
                    }
                    Os.fsync(fd)
                    requireCurrent()
                }
            } catch (error: ErrnoException) {
                throw IOException("Unable to confirm pending capture queue publication", error)
            }
        }
        return revision
    }

    private fun readPendingSessions(file: AtomicFile): List<PendingRecordingSession> {
        var version = 0
        var confirmed: CaptureQueueRevision? = null
        val owners = readAtomic(file, "pending recording incidents", block = { input ->
            version = readPendingVersion(input)
            readPendingRecords(input, version)
        }, afterDecode = { decoded, identity ->
            // v3 may be a visible rename from a migration whose parent sync failed. Its
            // missing boot count survives v1 conversion, including across process restart.
            if (version >= 3 && decoded.any { it.marker.bootCount == -1 && it.endedByMillis > 0L }) {
                confirmed = confirmLegacyQueueRevision(file.baseFile, identity)
            }
        }) ?: return emptyList()
        confirmedLegacyQueue = confirmed
        if (version != 1 || owners.isEmpty()) return owners

        // Only the original v1 queue predates the current enqueue-before-detector write.
        // A zero carried forward by a newer writer cannot date a subsequently created card.
        val history = readHistory(AtomicFile(File(file.baseFile.parentFile, HISTORY_FILE_NAME)))
        val bounded = owners.map { owner ->
            val marker = owner.marker
            if (!marker.armed || owners.count {
                    it.marker.pid == marker.pid && it.marker.armedAtMillis == marker.armedAtMillis
                } != 1
            ) return@map owner
            val started = recordingSessionProcessStartedAtMillis(marker)
            val card = history.singleOrNull {
                it.kind == RecordingIncidentKind.UNEXPECTED_SHUTDOWN && it.pid == marker.pid &&
                    it.captureArmedAtMillis == marker.armedAtMillis
            } ?: return@map owner
            // This persisted English literal identifies the released prior-process detector.
            // It clamped backward clock samples to armedAt; equality cannot prove a deadline.
            if (started <= 0L || card.processStartedAtMillis != started ||
                card.occurredAtMillis <= marker.armedAtMillis ||
                card.description != "Recording process ended while capture was running; exit evidence pending" ||
                recordingIncidentHasObservedExitEvidence(card) || card.importance != Int.MIN_VALUE ||
                card.pssKb != -1L || card.rssKb != -1L
            ) owner else owner.copy(endedByMillis = card.occurredAtMillis)
        }
        // Evidence enrichment overwrites the detector description. Make the bound replayable
        // first, even if history publishes and retiring the pending owner subsequently fails.
        if (bounded != owners) writePendingSessions(file, bounded)
        return bounded
    }

    internal fun readPendingSessionsPayload(input: DataInputStream): List<PendingRecordingSession> =
        readPendingRecords(input, readPendingVersion(input))

    private fun readPendingVersion(input: DataInputStream): Int {
        if (input.readInt() != PENDING_MAGIC) throw IOException("Invalid pending recording incidents magic")
        val version = input.readUnsignedByte()
        if (version !in 1..PENDING_FORMAT_VERSION) {
            throw IOException("Unsupported pending recording incidents version $version")
        }
        return version
    }

    private fun readPendingRecords(input: DataInputStream, version: Int): List<PendingRecordingSession> {
        val wire = MarkerScratch()
        return readBoundedRecords(input, MAX_PENDING_INCIDENT_SESSIONS, "Pending recording incident") { records ->
            val marker = readSessionMarker(records, hasBootCount = version >= 3, wire = wire)
            val resumedAtMillis = records.readLong()
            val endedByMillis = if (version == 1) 0L else records.readLong()
            if (endedByMillis < 0L) throw IOException("Invalid pending capture process-exit boundary")
            PendingRecordingSession(marker, resumedAtMillis, endedByMillis)
        }
    }

    private fun writePendingSessions(
        file: AtomicFile,
        sessions: List<PendingRecordingSession>,
    ) {
        if (sessions.isEmpty()) {
            deleteAtomicDurablyIfPresent(file)
            return
        }
        validatePendingSessions(sessions)
        writeAtomic(file) { output -> writePendingSessionsPayload(output, sessions) }
    }

    internal fun writePendingSessionsPayload(
        output: DataOutputStream,
        sessions: List<PendingRecordingSession>,
    ) {
        validatePendingSessions(sessions)
        output.writeInt(PENDING_MAGIC)
        output.writeByte(PENDING_FORMAT_VERSION)
        output.writeShort(sessions.size)
        val bytes = ByteArray(RecordingMarkerWire.CURRENT)
        sessions.forEach { session ->
            writeSessionMarker(output, session.marker, bytes)
            output.writeLong(session.resumedAtMillis)
            output.writeLong(session.endedByMillis)
        }
    }

    private fun validatePendingSessions(sessions: List<PendingRecordingSession>) {
        if (sessions.size > MAX_PENDING_INCIDENT_SESSIONS) {
            throw IOException(
                "Pending recording incident count ${sessions.size} exceeds $MAX_PENDING_INCIDENT_SESSIONS",
            )
        }
        if (sessions.any { it.endedByMillis < 0L }) throw IOException("Invalid pending capture process-exit boundary")
    }

    private class MarkerScratch {
        val bytes = ByteArray(RecordingMarkerWire.CURRENT)
        val fields = LongArray(RecordingMarkerWire.FIELDS)
    }

    private fun readSessionMarker(input: DataInputStream, hasBootCount: Boolean, wire: MarkerScratch = MarkerScratch()): ActiveRecordingSessionMarker {
        input.readFully(wire.bytes, 0, if (hasBootCount) RecordingMarkerWire.CURRENT else RecordingMarkerWire.LEGACY)
        val fields = wire.fields
        if (!RecordingMarkerWire.decode(wire.bytes, hasBootCount, fields)) {
            throw IOException("Invalid recording session marker")
        }
        return ActiveRecordingSessionMarker(
            armed = fields[0] != 0L, pid = fields[1].toInt(), processStartElapsedRealtimeMillis = fields[2],
            armedAtMillis = fields[3], armedElapsedRealtimeMillis = fields[4], packageLastUpdateTimeMillis = fields[5],
            bootCount = fields[6].toInt(),
        )
    }

    private fun writeSessionMarker(
        output: DataOutputStream,
        marker: ActiveRecordingSessionMarker,
        bytes: ByteArray = ByteArray(RecordingMarkerWire.CURRENT),
    ) {
        if (!RecordingMarkerWire.encode(bytes, marker.armed, marker.pid, marker.processStartElapsedRealtimeMillis,
                marker.armedAtMillis, marker.armedElapsedRealtimeMillis, marker.packageLastUpdateTimeMillis, marker.bootCount)
        ) throw IOException("Unable to encode recording session marker")
        output.write(bytes)
    }

    private fun readHistory(file: AtomicFile): List<RecordingIncident> {
        historyPublication.confirmPending(file.baseFile, ::publishHistory)
        return readAtomic(file, "recording incident history", ::readHistoryPayload) ?: emptyList()
    }

    internal fun readHistoryPayload(input: DataInputStream): List<RecordingIncident> {
        if (input.readInt() != HISTORY_MAGIC) throw IOException("Invalid recording incident history magic")
        val incidents = when (val version = input.readUnsignedByte()) {
            LEGACY_HISTORY_FORMAT_VERSION -> readLegacyHistory(input)
            PREVIOUS_HISTORY_FORMAT_VERSION -> readCurrentHistory(input, MAX_INCIDENTS)
            3 -> readCurrentHistory(input, MAX_RECORDING_INCIDENT_HISTORY_RECORDS)
            HISTORY_FORMAT_VERSION -> readCurrentHistory(input, MAX_RECORDING_INCIDENT_HISTORY_RECORDS, hasObservationIds = true)
            else -> throw IOException("Unsupported recording incident history version $version")
        }
        validateRecordingIncidentHistorySize(incidents)
        return incidents
    }

    private inline fun <T> readBoundedRecords(
        input: DataInputStream,
        maximum: Int,
        label: String,
        readRecord: (DataInputStream) -> T,
    ): List<T> {
        val count = input.readUnsignedShort()
        if (count > maximum) throw IOException("$label count $count exceeds $maximum")
        return buildList(count) {
            repeat(count) {
                add(readRecord(input))
            }
        }
    }

    private fun readLegacyHistory(input: DataInputStream): List<RecordingIncident> {
        return readBoundedRecords(input, MAX_INCIDENTS, "Incident") { records ->
            val kindCode = records.readByte()
            val timestamp = records.readLong()
            val kind = RecordingIncidentKind.fromStorageCode(kindCode)
                ?: throw IOException("Unknown recording incident kind $kindCode")
            if (kind == RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION) {
                throw IOException("Capture observations require history version 4")
            }
            if (timestamp <= 0L) throw IOException("Invalid recording incident timestamp $timestamp")
            RecordingIncident(occurredAtMillis = timestamp, kind = kind)
        }
    }

    private fun readCurrentHistory(input: DataInputStream, maximumRecords: Int, hasObservationIds: Boolean = false): List<RecordingIncident> {
        return readBoundedRecords(input, maximumRecords, "Incident") { records ->
            val kindCode = records.readByte()
            val occurredAtMillis = records.readLong()
            val resumedAtMillis = records.readLong()
            val acknowledgedAtMillis = records.readLong()
            val exitReason = records.readInt()
            val exitStatus = records.readInt()
            val pid = records.readInt()
            val importance = records.readInt()
            val pssKb = records.readLong()
            val rssKb = records.readLong()
            val processStartedAtMillis = records.readLong()
            val captureArmedAtMillis = records.readLong()
            val description = records.readUTF().takeIf { it.isNotBlank() }?.take(MAX_DESCRIPTION_CHARS)
            val observationId = if (hasObservationIds) records.readLong() else 0L
            val kind = RecordingIncidentKind.fromStorageCode(kindCode)
                ?: throw IOException("Unknown recording incident kind $kindCode")
            if (observationId < 0L || (kind == RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION &&
                (!hasObservationIds || observationId == 0L || pid <= 0 || processStartedAtMillis <= 0L))) {
                throw IOException("Invalid capture observation identity $observationId")
            }
            if (occurredAtMillis <= 0L) {
                throw IOException("Invalid recording incident timestamp $occurredAtMillis")
            }
            RecordingIncident(
                occurredAtMillis = occurredAtMillis,
                resumedAtMillis = resumedAtMillis,
                acknowledgedAtMillis = acknowledgedAtMillis,
                kind = kind,
                exitReason = exitReason,
                exitStatus = exitStatus,
                pid = pid,
                importance = importance,
                pssKb = pssKb,
                rssKb = rssKb,
                processStartedAtMillis = processStartedAtMillis,
                captureArmedAtMillis = captureArmedAtMillis,
                description = description,
                observationId = observationId,
            )
        }
    }

    private fun writeHistory(file: AtomicFile, incidents: List<RecordingIncident>, onPublicationStarted: () -> Unit = {}) {
        validateRecordingIncidentHistorySize(incidents)
        historyPublication.write(file.baseFile, incidents, { target, rows, started ->
            publishHistory(target, rows) {
                started()
                onPublicationStarted()
            }
        }, ::signalHistoryChanged)
    }

    private fun publishHistory(
        file: File,
        incidents: List<RecordingIncident>,
        onPublicationStarted: () -> Unit,
    ) {
        validateRecordingIncidentHistorySize(incidents)
        writeAtomic(AtomicFile(file), onPublicationStarted) { output -> writeHistoryPayload(output, incidents) }
    }

    internal fun writeHistoryPayload(output: DataOutputStream, incidents: List<RecordingIncident>) {
        validateRecordingIncidentHistorySize(incidents)
        output.writeInt(HISTORY_MAGIC)
        output.writeByte(HISTORY_FORMAT_VERSION)
        output.writeShort(incidents.size)
        incidents.forEach { incident ->
            if (incident.observationId < 0L || (incident.kind == RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION &&
                (incident.observationId == 0L || incident.pid <= 0 || incident.processStartedAtMillis <= 0L))) throw IOException("Invalid capture observation identity")
            output.writeByte(incident.kind.storageCode.toInt())
            output.writeLong(incident.occurredAtMillis)
            output.writeLong(incident.resumedAtMillis)
            output.writeLong(incident.acknowledgedAtMillis)
            output.writeInt(incident.exitReason)
            output.writeInt(incident.exitStatus)
            output.writeInt(incident.pid)
            output.writeInt(incident.importance)
            output.writeLong(incident.pssKb)
            output.writeLong(incident.rssKb)
            output.writeLong(incident.processStartedAtMillis)
            output.writeLong(incident.captureArmedAtMillis)
            output.writeUTF(incident.description.orEmpty().take(MAX_DESCRIPTION_CHARS))
            output.writeLong(incident.observationId)
        }
    }

    private inline fun <T> readAtomic(
        file: AtomicFile,
        label: String,
        block: (DataInputStream) -> T,
        afterDecode: (T, String) -> Unit = { _, _ -> },
    ): T? {
        when (val backingState = atomicFileRegularBackingState(file.baseFile)) {
            StoragePathState.MISSING -> return null
            StoragePathState.UNAVAILABLE -> throw IOException(
                "Unable to read $label while AtomicFile backing state is $backingState",
            )
            StoragePathState.PRESENT -> Unit
        }
        val stream = try {
            file.openRead()
        } catch (error: FileNotFoundException) {
            val backingState = atomicFileRegularBackingState(file.baseFile)
            if (atomicReadMissIsAuthoritativeAbsence(backingState)) return null
            throw IOException("Unable to read $label while AtomicFile backing state is $backingState", error)
        }
        return try {
            // Descriptor binding can fail before the buffered input takes ownership.
            stream.use {
                val descriptorIdentity = bindAtomicFileReadDescriptor(file.baseFile, stream.fd)
                    ?: throw IOException("Unable to bind $label to its AtomicFile backing object")
                val result = DataInputStream(BufferedInputStream(stream)).use { input ->
                    readIncidentPayloadExact(input, label, block).also { decoded ->
                        afterDecode(decoded, descriptorIdentity)
                    }
                }
                if (!atomicFileReadDescriptorRemainsCurrent(file.baseFile, descriptorIdentity)) {
                    throw IOException("AtomicFile backing object changed while reading $label")
                }
                result
            }
        } catch (error: IOException) {
            throw IOException("Unable to read $label", error)
        } catch (error: RuntimeException) {
            throw IOException("Unable to decode $label", error)
        }
    }

    private inline fun writeAtomic(
        file: AtomicFile,
        crossinline onPublicationStarted: () -> Unit = {},
        block: (DataOutputStream) -> Unit,
    ) {
        if (atomicFileRegularBackingState(file.baseFile) == StoragePathState.UNAVAILABLE) {
            throw IOException("AtomicFile backing state is unsafe for write: ${file.baseFile.absolutePath}")
        }
        val stream = file.startWrite()
        var publicationAttempted = false
        try {
            val output = DataOutputStream(BufferedOutputStream(stream))
            block(output)
            output.flush()
            finishDurableAtomicWrite(
                baseFile = file.baseFile,
                output = stream,
                finishWrite = file::finishWrite,
                syncDirectory = { confirmFileDirectoryStateDurable(file.baseFile) },
                onPublicationStarted = {
                    publicationAttempted = true
                    onPublicationStarted()
                },
            )
        } catch (error: Throwable) {
            throwIncidentAtomicWriteFailure(
                primaryFailure = error,
                committed = publicationAttempted,
                rollback = { file.failWrite(stream) },
            )
        }
    }
}
