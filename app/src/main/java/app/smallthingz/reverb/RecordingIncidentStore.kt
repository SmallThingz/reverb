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
    return checkNotNull(existing.admit(incident, History.APPEND, limit = limit))
}

internal data class RecordingIncidentReplayOwners(
    val captureSessions: List<RecordingIncident> = emptyList(),
    val exactIncidents: List<RecordingIncident> = emptyList(),
    val appProcessPid: Int = 0,
    val appProcessStartedAtMillis: Long = -1L,
    val pendingAppProcesses: List<AppProcessMarker> = emptyList(),
)

/** One bounded request per history operation. Keep actual rows, descriptions,
 * ongoing handles and replay capabilities here, never in the Rust reducer. */
private object History {
    const val APPEND = 0
    const val UPSERT = 1
    const val EXISTING_ONLY = 2
    const val MERGE = 3
    const val RETAIN = 4
    const val MUTATE = 5
    const val RESUME = 6
    const val OPEN = 7
    const val DUPLICATE = 8
    const val OBSERVATION = 9
    const val ALL_RECOVERIES = 10
    const val COMBINE = 1 shl 16
    const val NEW_BASE = 2 shl 16
    const val KEEP_TIME = 4 shl 16
    const val KEEP_RESUME = 8 shl 16
    const val KEEP_ACK = 16 shl 16
    const val NEW_TEXT = 32 shl 16
}

private fun List<RecordingIncident>.select(
    action: Int, arg: Long = 0, target: RecordingIncident? = null,
    exact: List<RecordingIncident> = emptyList(), sessions: List<RecordingIncident> = emptyList(),
    owners: RecordingIncidentReplayOwners? = null, observed: Boolean = false,
): IntArray {
    val count = size + exact.size + sessions.size + (if (target == null) 0 else 1) +
        (owners?.let { it.pendingAppProcesses.size + 1 } ?: 0)
    val data = LongArray(Math.multiplyExact(count, 9))
    var i = 0
    fun row(value: RecordingIncident, role: Int = 0, exitObserved: Boolean = false) {
        data[i++] = value.kind.storageCode.toLong() + role
        data[i++] = value.pid.toLong()
        data[i++] = value.processStartedAtMillis
        data[i++] = value.captureArmedAtMillis
        data[i++] = value.occurredAtMillis
        data[i++] = value.observationId
        data[i++] = value.acknowledgedAtMillis
        data[i++] = value.resumedAtMillis
        if (action > History.RETAIN && action != History.DUPLICATE) {
            i++
            return
        }
        data[i++] = (if (value.exitReason != ApplicationExitInfo.REASON_UNKNOWN) 1L else 0L) or
            (if (exitObserved || recordingIncidentHasObservedExitEvidence(value)) 2L else 0L) or
            (if (value.description?.startsWith("Uncaught exception on ") == true) 4L else 0L) or
            (if (value.description != null) 8L else 0L)
    }
    fun process(role: Long, pid: Int, started: Long) {
        data[i] = role
        data[i + 1] = pid.toLong()
        data[i + 2] = started
        i += 9
    }
    for (current in this) row(current)
    if (target != null) row(target, exitObserved = observed)
    for (current in exact) row(current)
    for (current in sessions) row(current, 8)
    if (owners != null) {
        for (marker in owners.pendingAppProcesses) process(16, marker.pid, marker.processStartedAtMillis)
        process(17, owners.appProcessPid, owners.appProcessStartedAtMillis)
    }
    check(i == data.size)
    return RecordingMarkerWire.history(data, size, action, arg)
        ?: throw IOException("Invalid recording incident ownership plan")
}

private fun List<RecordingIncident>.admit(
    incoming: RecordingIncident, mode: Int, observed: Boolean = false, limit: Int = MAX_VISIBLE_RECORDING_INCIDENTS,
): List<RecordingIncident>? {
    val order = select(mode, limit.toLong(), incoming, observed = observed)
    if (mode == History.EXISTING_ONLY && order.isEmpty()) return null
    return order.map { code ->
        val index = code and 0xffff
        if (index == size) return@map incoming
        val old = this[index]
        if (code and History.COMBINE == 0) return@map old
        val base = if (code and History.NEW_BASE != 0) incoming else old
        base.copy(
            occurredAtMillis = if (code and History.KEEP_TIME != 0) old.occurredAtMillis else incoming.occurredAtMillis,
            resumedAtMillis = if (code and History.KEEP_RESUME != 0) old.resumedAtMillis else incoming.resumedAtMillis,
            acknowledgedAtMillis = if (code and History.KEEP_ACK != 0) old.acknowledgedAtMillis else incoming.acknowledgedAtMillis,
            description = if (code and History.NEW_TEXT != 0) incoming.description else old.description,
        )
    }
}

/** Missing owner proof never authorizes pruning; the caller supplies only a complete snapshot. */
internal fun retainRecordingIncidentDeletions(
    incidents: List<RecordingIncident>, owners: RecordingIncidentReplayOwners, incoming: RecordingIncident,
): List<RecordingIncident> = incidents.select(History.RETAIN, target = incoming, exact = owners.exactIncidents,
    sessions = owners.captureSessions, owners = owners).map { incidents[it] }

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
    private class Episode(var state: Int = 0, var target: Pending? = null)
    private val episodes = mutableMapOf<File, Episode>()

    fun confirmPending(
        file: File,
        publish: (File, List<RecordingIncident>, () -> Unit) -> Unit,
    ) {
        val owner = file.absoluteFile
        val episode = episodes[owner] ?: return
        val target = episode.target ?: return
        // Retain the same target and wake-up obligation through repeated failures. The history
        // reader already owns bounded backoff; another signal here would reset that backoff.
        publish(target.file, target.incidents) {}
        episode.state = RecordingMarkerWire.barrier(RecordingMarkerWire.PUBLISHED, episode.state)
        episode.target = null
        if (episode.state == 0) episodes.remove(owner)
    }

    fun completeHistoryRead(file: File): Boolean {
        val owner = file.absoluteFile
        val episode = episodes[owner] ?: return false
        val effect = RecordingMarkerWire.barrier(RecordingMarkerWire.READ, episode.state)
        episode.state = effect and RecordingMarkerWire.WAKE.inv()
        if (episode.state == 0) episodes.remove(owner)
        return effect and RecordingMarkerWire.WAKE != 0
    }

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
            val episode = episodes.getOrPut(owner) { Episode() }
            val effect = RecordingMarkerWire.barrier(RecordingMarkerWire.WRITE_FAILED, episode.state,
                if (publicationStarted) 1 else 0)
            episode.state = effect and RecordingMarkerWire.WAKE.inv()
            if (effect and RecordingMarkerWire.REPLAY_TARGET != 0) episode.target = Pending(file, target)
            if (effect and RecordingMarkerWire.WAKE != 0) onHistoryChanged()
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

private fun incidentIdentityMatch(left: RecordingIncident, right: RecordingIncident): Int =
    RecordingMarkerWire.matchIncident(
        left.kind.storageCode.toInt(), left.pid, left.processStartedAtMillis, left.captureArmedAtMillis,
        left.occurredAtMillis, left.observationId, right.kind.storageCode.toInt(), right.pid,
        right.processStartedAtMillis, right.captureArmedAtMillis, right.occurredAtMillis, right.observationId,
    )

internal fun recordingIncidentsShareCaptureSession(left: RecordingIncident, right: RecordingIncident): Boolean =
    incidentIdentityMatch(left, right) and RecordingMarkerWire.SESSION != 0

internal fun recordingIncidentHasSessionIdentity(incident: RecordingIncident): Boolean =
    incident.pid > 0 && incident.captureArmedAtMillis > 0L

internal fun recordingIncidentReferenceMatches(candidate: RecordingIncident, reference: RecordingIncident): Boolean =
    incidentIdentityMatch(candidate, reference) and RecordingMarkerWire.REFERENCE != 0

/** Shared mutation authority: retain legacy compatibility, but never choose an arbitrary match. */
internal fun recordingIncidentMutationIndex(
    existing: List<RecordingIncident>,
    target: RecordingIncident,
): Int? {
    return existing.select(History.MUTATE, target = target).singleOrNull()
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
    val indices = existing.select(History.MUTATE, exact = targets)
    if (indices.isEmpty()) return null
    return existing.toMutableList().apply {
        for (i in indices) this[i] = this[i].copy(acknowledgedAtMillis = Long.MIN_VALUE)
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
): RecordingIncident = checkNotNull(listOf(existing).admit(incoming, History.MERGE, incomingExitObserved)).single()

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
        val proof = if (observed == attempt.prior) 1 else if (observed == attempt.target) 2 else 0
        if (RecordingMarkerWire.barrier(RecordingMarkerWire.PROCESS_READ, proof = proof) == 0) {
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
        val data = LongArray(pending.size * 3)
        for ((i, item) in pending.withIndex()) {
            data[i * 3] = item.marker.pid.toLong()
            data[i * 3 + 1] = item.marker.processStartedAtMillis
            data[i * 3 + 2] = item.endedByMillis
        }
        val plan = RecordingMarkerWire.offer(0, data, owner.marker.pid, owner.marker.processStartedAtMillis, owner.endedByMillis)
        if (plan < 0) throw IOException("Invalid app process queue")
        if (plan > 0) pending = pending.toMutableList().apply {
            if (plan > 1) removeAt(plan - 2)
            add(owner)
        }
    }
    val state = if (previous != null && previous.current == current && !previous.needsCompaction) previous else {
        AppProcessRecoveryState(current, pending).also(writeState)
    }
    if (pending.isEmpty()) {
        cursor.nextIndex = 0
        return state
    }
    val sweep = RecordingMarkerWire.processSweep(pending.size, cursor.nextIndex)
    val next = sweep.toInt() and 63
    var visits = sweep ushr 6
    var retired = 0
    while (visits != 0L) {
        val index = (visits.toInt() and 63) - 1
        visits = visits ushr 6
        val exit = findExit(pending[index]) ?: continue
        if (RecordingMarkerWire.unexpectedAppExit(exit.exitReason, exit.exitStatus)) publishIncident(exit)
        retired = retired or (1 shl index)
    }
    val updated = if (retired == 0) state else {
        val kept = ArrayList<PendingAppProcessExit>(pending.size - retired.countOneBits())
        for (i in pending.indices) if (retired and (1 shl i) == 0) kept.add(pending[i])
        state.copy(pending = kept).also(writeState)
    }
    cursor.nextIndex = next - (retired and ((1 shl next) - 1)).countOneBits()
    return updated
}

internal fun unexpectedProcessExitAlreadyRecorded(
    incidents: List<RecordingIncident>,
    pid: Int,
    exitTimestampMillis: Long,
    toleranceMillis: Long = 10_000L,
    processStartedAtMillis: Long = -1L,
): Boolean {
    return incidents.select(History.DUPLICATE, toleranceMillis,
        RecordingIncident(exitTimestampMillis, pid = pid, processStartedAtMillis = processStartedAtMillis)).isNotEmpty()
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
    val data = LongArray(Math.multiplyExact(existing.size, 3))
    for ((i, session) in existing.withIndex()) {
        data[i * 3] = session.marker.pid.toLong()
        data[i * 3 + 1] = session.marker.processStartElapsedRealtimeMillis
        data[i * 3 + 2] = session.marker.armedAtMillis
    }
    return when (RecordingMarkerWire.offer(1, data, marker.pid, marker.processStartElapsedRealtimeMillis,
        marker.armedAtMillis, endedByMillis)) {
        0 -> existing
        1 -> existing + PendingRecordingSession(marker = marker, endedByMillis = endedByMillis)
        -2 -> throw IOException("Missing pending capture process-exit boundary")
        else -> throw IOException("Pending recording incident queue is full; refusing to discard interruption evidence")
    }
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
        if (pending.isNotEmpty()) {
            val data = LongArray(Math.multiplyExact(pending.size, 3))
            for ((i, owner) in pending.withIndex()) {
                data[i * 3] = owner.expectedPid.toLong()
                data[i * 3 + 1] = owner.expectedProcessStartElapsedRealtimeMillis
                if (owner.root == retry.root && owner.publicationEpoch === retry.publicationEpoch &&
                    owner.stopToken?.marker == retry.stopToken?.marker) data[i * 3 + 2] = 1L
            }
            val plan = RecordingMarkerWire.offer(2, data, retry.expectedPid, retry.expectedProcessStartElapsedRealtimeMillis, 1)
            check(plan >= 0)
            if (plan == 0) return
        }
        pending += retry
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

/** Every observed exit, including UNKNOWN, must be durable before its pending owner retires. */
internal fun resolvePendingCaptureExitEvidence(
    pending: List<PendingRecordingSession>,
    findIncident: (PendingRecordingSession) -> RecordingIncident?,
    publishObservedIncident: (RecordingIncident) -> Unit,
    writeRemaining: (List<PendingRecordingSession>) -> Unit,
): Boolean {
    var remaining: ArrayList<PendingRecordingSession>? = null
    for (index in pending.indices) {
        val owner = pending[index]
        val incident = findIncident(owner)
        if (incident == null) {
            remaining?.add(owner)
        } else {
            publishObservedIncident(incident)
            // Missing ExitInfo is common during startup. Copy only on first retirement.
            if (remaining == null) {
                remaining = ArrayList(pending.size - 1)
                for (prior in 0 until index) remaining.add(pending[prior])
            }
        }
    }
    if (remaining == null) return pending.isNotEmpty()
    writeRemaining(remaining)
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
    val proof = when {
        existing == null -> 0
        !isArmed(existing) -> 1
        belongsToCurrentProcess(existing) -> 3
        else -> 2
    }
    var steps = RecordingMarkerWire.barrier(RecordingMarkerWire.KNOWN_STOP, proof = proof)
    while (steps != 0) {
        when (steps and 15) {
            1 -> if (runCatching(remove).isSuccess) return KnownCaptureStopResult.DURABLE
            2 -> if (runCatching { confirmDisarmed(checkNotNull(existing)) }.isSuccess) return KnownCaptureStopResult.DURABLE
            3 -> if (runCatching { disarm(checkNotNull(existing)) }.isSuccess) return KnownCaptureStopResult.DURABLE
            4 -> {
                val original = checkNotNull(existing)
                if (runCatching { restore(original) }.isSuccess) return KnownCaptureStopResult.FAILED_REARMED
                retainUncertainEvidence(original)
            }
        }
        steps = steps ushr 4
    }
    return KnownCaptureStopResult.FAILED_UNCERTAIN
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
): Boolean = RecordingMarkerWire.outage(if (armed) 8 or 16 or 32 else 8 or 32, markerPid,
    markerProcessStartElapsedRealtimeMillis, markerArmedElapsedRealtimeMillis,
    expectedPid, expectedProcessStartElapsedRealtimeMillis, stopOccurredAtElapsedRealtimeMillis) != 0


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
    val selected = incidents.select(History.ALL_RECOVERIES, resumedAtMillis)
    if (selected.none { targetIndices == null || it in targetIndices }) return incidents
    return incidents.toMutableList().apply {
        for (i in selected) if (targetIndices == null || i in targetIndices) this[i] = this[i].copy(resumedAtMillis = resumedAtMillis)
    }
}

/** Never retain a Throwable across startup sleeps. A skipped lane does no I/O. */
internal fun startupCapture(context: Context, plan: Int): Int {
    try {
        val pending = when (plan and 3) {
            RecordingMarkerWire.PROVE -> RecordingIncidentStore.recoverPriorSessionIfNeeded(context)
            RecordingMarkerWire.PENDING -> RecordingIncidentStore.retryPendingCaptureExitEvidence(context)
            else -> return 0
        }
        return if (pending) 1 else 0
    } catch (failure: Throwable) {
        if (plan == RecordingMarkerWire.PROVE) {
            Log.e("ReverbApplication", "Unable to recover prior recording incident", failure)
        } else if (plan and RecordingMarkerWire.FINAL != 0) {
            Log.e("ReverbApplication", "Unable to recover pending capture exit evidence", failure)
        }
        return -1
    }
}

internal object RecordingIncidentStore {
    private var captureSessionPublicationEpoch = Any()

    private data class CaptureResume(val targets: CaptureResumeTargets, val resumedAtMillis: Long)
    // Admission and detach take only this short lock; filesystem work uses the store monitor.
    private val admittedResumes = mutableMapOf<File, CaptureResume>()
    private var admittedCaptureEpoch: Any? = null

    private const val SESSION_MAGIC = 0x52495331 // RIS1
    private const val SESSION_FORMAT_VERSION = 3
    private const val MAX_DESCRIPTION_CHARS = 384
    private const val SESSION_FILE_NAME = "recording-session.bin"
    private const val PROCESS_FILE_NAME = "app-process.bin"
    private const val PENDING_SESSION_FILE_NAME = "recording-incident-pending.bin"
    private const val HISTORY_FILE_NAME = "recording-incidents.bin"
    private const val PENDING_BLOCK = 16
    private const val PENDING_FIELDS = 9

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
        val index = existing.select(History.OBSERVATION, end, incident).singleOrNull() ?: return
        val row = existing[index]
        // Re-prove the publication barrier even when the target is already visible.
        writeHistory(file, if (row.resumedAtMillis == end) existing else existing.toMutableList().apply {
            this[index] = row.copy(resumedAtMillis = end)
        })
        signalHistoryChanged()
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
        val history = readHistory(historyFile(context))
        val targets = history.select(History.OPEN, target = current).map { history[it] }
        return CaptureResumeTargets(context, pending, targets)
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
        // A pending capture may now have enriched or replaced the provisional row.
        val sessions = resume.targets.pendingMarkers.map { incidentWithoutExitEvidence(it, it.armedAtMillis) }
        val indices = existing.select(History.RESUME, time, exact = resume.targets.historyTargets, sessions = sessions)
        if (indices.isNotEmpty()) {
            writeHistory(file, existing.toMutableList().apply {
                for (i in indices) this[i] = this[i].copy(resumedAtMillis = time)
            })
            signalHistoryChanged()
        }
        synchronized(admittedResumes) { admittedResumes.remove(root) }
    }

    @Synchronized
    fun recordCaptureServiceStopped(context: Context, description: String) =
        recordOutage(context.applicationContext, description, interrupt = false)

    @Synchronized
    fun recordCaptureInterrupted(context: Context, description: String) =
        recordOutage(context.applicationContext, description, interrupt = true)

    private fun recordOutage(context: Context, description: String, interrupt: Boolean) {
        // Earlier terminal evidence owns this arm until publication and retirement settle.
        if (runCatching { retryPendingCaptureInterruptions(context) }.isFailure) return
        val time = System.currentTimeMillis()
        val elapsed = SystemClock.elapsedRealtime()
        val retry = PendingProcessIncidentRetry(incidentRoot(context), time, description,
            Process.myPid(), Process.getStartElapsedRealtime(), elapsed, captureSessionPublicationEpoch)
        val file = sessionFile(context)
        val marker = try {
            readSession(file)
        } catch (_: IOException) {
            enqueueOutage(retry, interrupt)
            return
        }
        if (runCatching { persistOutage(context, retry, interrupt, file, marker, replay = false) }.isFailure) {
            enqueueOutage(retry, interrupt)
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
        enqueueHistoryMutation(appContext) { deleteIncidents(appContext, targets) }
    }

    private fun enqueueHistoryMutation(context: Context, mutation: () -> Unit) {
        historyMutationScope.launch {
            runIncidentHistoryMutation(mutation) { failure ->
                AppFeedbackCenter.post(
                    actionableErrorMessage(context, context.getString(R.string.incident_update_failed), failure),
                    FeedbackTone.ERROR,
                )
            }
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
        enqueueHistoryMutation(appContext) { toggleIncidentAcknowledged(appContext, incident) }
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

    private fun enqueueOutage(retry: PendingProcessIncidentRetry, interrupt: Boolean) {
        if (interrupt) enqueueCaptureInterruptionRetry(retry) else enqueueServiceStopIncidentRetry(retry)
    }

    private fun enqueueServiceStopIncidentRetry(retry: PendingProcessIncidentRetry) {
        pendingServiceStopIncidentRetries.enqueue(retry)
        signalHistoryChanged()
    }

    private fun enqueueCaptureInterruptionRetry(retry: PendingProcessIncidentRetry) {
        pendingCaptureInterruptionRetries.enqueue(retry)
        signalHistoryChanged()
    }

    private fun disarmInterruptedSession(
        file: AtomicFile,
        marker: ActiveRecordingSessionMarker,
    ): Boolean {
        if (runCatching { writeSession(file, marker.copy(armed = false)) }.isSuccess) return true
        return runCatching { deleteAtomicDurablyIfPresent(file) }.isSuccess
    }

    private fun retryPendingCaptureInterruptions(context: Context) =
        retryOutages(context, pendingCaptureInterruptionRetries, interrupt = true)

    private fun retryPendingServiceStopIncidents(context: Context) =
        retryOutages(context, pendingServiceStopIncidentRetries, interrupt = false)

    private fun retryOutages(context: Context, queue: PendingProcessIncidentRetries, interrupt: Boolean) {
        queue.retryOwned(incidentRoot(context)) { retry ->
            val token = retry.stopToken
            if (token != null) return@retryOwned persistTokenInterruption(context, retry, token)
            val file = sessionFile(context)
            // A saved service-only card owns no marker effects, including reads.
            val marker = if (!interrupt && retry.incident != null) null else readSession(file)
            persistOutage(context, retry, interrupt, file, marker, replay = true)
        }
    }

    private fun persistOutage(
        context: Context, retry: PendingProcessIncidentRetry, interrupt: Boolean,
        file: AtomicFile, marker: ActiveRecordingSessionMarker?, replay: Boolean,
    ) {
        var facts = if (interrupt) 1 else 0
        if (replay) facts = facts or 2
        if (retry.incident != null) facts = facts or 4
        if (marker != null) facts = facts or 8
        if (marker?.armed == true) facts = facts or 16
        if (retry.publicationEpoch === captureSessionPublicationEpoch) facts = facts or 32
        if (replay && marker == null && (interrupt || retry.incident == null) &&
            atomicFileRegularBackingState(file.baseFile) == StoragePathState.MISSING) facts = facts or 64
        val action = RecordingMarkerWire.outage(facts, marker?.pid ?: 0,
            marker?.processStartElapsedRealtimeMillis ?: 0L, marker?.armedElapsedRealtimeMillis ?: 0L,
            retry.expectedPid, retry.expectedProcessStartElapsedRealtimeMillis, retry.occurredAtElapsedRealtimeMillis)
        when (action) {
            0 -> return
            8 -> return completeMissingIncidentMarkerRetry(file.baseFile,
                preserveIncident = { retry.incident?.let { appendIncident(context, it) } }, retireRetry = {})
            16 -> throw IOException(if (interrupt) "Unable to resolve armed session for pending capture interruption"
                else "Unable to resolve armed session for pending Service-stop incident")
        }
        // Bind the exact incident before publication. Even a failed barrier
        // after an initial marker-read failure must not retarget the next retry.
        if (action and 1 != 0) retry.incident =
            incidentWithoutExitEvidence(checkNotNull(marker), retry.occurredAtMillis, retry.description)
        if (action and 2 != 0) appendIncident(context, checkNotNull(retry.incident))
        if (action and 4 != 0 && !disarmInterruptedSession(file, checkNotNull(marker))) {
            throw IOException("Unable to retire session after pending capture interruption")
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
        val mode = if (existingOnly) History.EXISTING_ONLY else History.UPSERT
        val updated = existing.admit(incident, mode, incomingExitObserved) ?: return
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
        val fields = RecordingMarkerWire.readProcessState(input) ?: throw IOException("Invalid app process state")
        val pending = List(fields[3].toInt()) { row ->
            val i = 4 + row * 3
            PendingAppProcessExit(AppProcessMarker(fields[i].toInt(), fields[i + 1]), fields[i + 2])
        }
        val ownerTail = 4 + pending.size * 3
        val digest = if (fields.size == ownerTail) emptyList() else List(32) { i ->
            (fields[ownerTail + i / 8] ushr ((7 - i % 8) * 8)).toByte()
        }
        return AppProcessRecoveryState(AppProcessMarker(fields[1].toInt(), fields[2]), pending,
            sourceVersion = fields[0].toInt(), oversizedOwnerDigest = digest)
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
        val fields = LongArray(state.pending.size * 3)
        state.pending.forEachIndexed { row, owner ->
            val i = row * 3
            fields[i] = owner.marker.pid.toLong()
            fields[i + 1] = owner.marker.processStartedAtMillis
            fields[i + 2] = owner.endedByMillis
        }
        if (!RecordingMarkerWire.writeProcessState(output, state.current.pid, state.current.processStartedAtMillis, fields)) {
            throw IOException("Unable to encode app process state")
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
        val bytes = ByteArray(RecordingMarkerWire.CURRENT)
        val fields = LongArray(RecordingMarkerWire.FIELDS)
        input.readFully(bytes, 0, if (version >= 3) RecordingMarkerWire.CURRENT else RecordingMarkerWire.LEGACY)
        if (!RecordingMarkerWire.decode(bytes, version >= 3, fields)) throw IOException("Invalid recording session marker")
        return markerFrom(fields, 0)
    }

    private fun writeSession(file: AtomicFile, marker: ActiveRecordingSessionMarker) {
        writeAtomic(file) { output -> writeSessionPayload(output, marker) }
    }

    internal fun writeSessionPayload(output: DataOutputStream, marker: ActiveRecordingSessionMarker) {
        output.writeInt(SESSION_MAGIC)
        output.writeByte(SESSION_FORMAT_VERSION)
        val bytes = ByteArray(RecordingMarkerWire.CURRENT)
        if (!RecordingMarkerWire.encode(bytes, marker.armed, marker.pid, marker.processStartElapsedRealtimeMillis,
                marker.armedAtMillis, marker.armedElapsedRealtimeMillis, marker.packageLastUpdateTimeMillis, marker.bootCount)
        ) throw IOException("Unable to encode recording session marker")
        output.write(bytes)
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
            val layout = readPendingLayout(input)
            version = layout ushr 24
            readPendingRecords(input, layout)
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
        readPendingRecords(input, readPendingLayout(input))

    private fun readPendingLayout(input: DataInputStream) = pendingLayout(ByteArray(7).also { input.readFully(it) })

    private fun pendingLayout(header: ByteArray, writeCount: Int = -1): Int {
        val layout = RecordingMarkerWire.pendingHeader(header, writeCount, MAX_PENDING_INCIDENT_SESSIONS)
        if (layout < 0) throw IOException(when (layout) {
            -2 -> "Unsupported pending recording incidents version ${header[4].toInt() and 255}"
            -3 -> {
                val count = ((header[5].toInt() and 255) shl 8) or (header[6].toInt() and 255)
                "Pending recording incident count $count exceeds $MAX_PENDING_INCIDENT_SESSIONS"
            }
            else -> "Invalid pending recording incidents magic"
        })
        return layout
    }

    private fun readPendingRecords(input: DataInputStream, layout: Int): List<PendingRecordingSession> {
        val count = layout and 0xffff
        val width = layout ushr 16 and 255
        val bytes = ByteArray(minOf(count, PENDING_BLOCK) * width)
        val fields = LongArray(minOf(count, PENDING_BLOCK) * PENDING_FIELDS)
        return buildList(count) {
            while (size < count) {
                val rows = minOf(count - size, PENDING_BLOCK)
                input.readFully(bytes, 0, rows * width)
                if (!RecordingMarkerWire.pendingBlock(bytes, fields, layout ushr 24, rows, false)) {
                    throw IOException("Invalid pending recording session")
                }
                repeat(rows) { row ->
                    val i = row * PENDING_FIELDS
                    add(PendingRecordingSession(markerFrom(fields, i), fields[i + 7], fields[i + 8]))
                }
            }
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
        val header = ByteArray(7)
        val layout = pendingLayout(header, sessions.size)
        output.write(header)
        val width = layout ushr 16 and 255
        val bytes = ByteArray(minOf(sessions.size, PENDING_BLOCK) * width)
        val fields = LongArray(minOf(sessions.size, PENDING_BLOCK) * PENDING_FIELDS)
        val owners = sessions.iterator()
        var remaining = sessions.size
        while (remaining > 0) {
            val rows = minOf(remaining, PENDING_BLOCK)
            repeat(rows) { row ->
                val session = owners.next()
                val i = row * PENDING_FIELDS
                val marker = session.marker
                fields[i] = if (marker.armed) 1 else 0
                fields[i + 1] = marker.pid.toLong()
                fields[i + 2] = marker.processStartElapsedRealtimeMillis
                fields[i + 3] = marker.armedAtMillis
                fields[i + 4] = marker.armedElapsedRealtimeMillis
                fields[i + 5] = marker.packageLastUpdateTimeMillis
                fields[i + 6] = marker.bootCount.toLong()
                fields[i + 7] = session.resumedAtMillis
                fields[i + 8] = session.endedByMillis
            }
            if (!RecordingMarkerWire.pendingBlock(bytes, fields, layout ushr 24, rows, true)) {
                throw IOException("Unable to encode pending recording session")
            }
            output.write(bytes, 0, rows * width)
            remaining -= rows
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

    private fun markerFrom(fields: LongArray, i: Int) = ActiveRecordingSessionMarker(
        armed = fields[i] != 0L, pid = fields[i + 1].toInt(), processStartElapsedRealtimeMillis = fields[i + 2],
        armedAtMillis = fields[i + 3], armedElapsedRealtimeMillis = fields[i + 4], packageLastUpdateTimeMillis = fields[i + 5],
        bootCount = fields[i + 6].toInt(),
    )

    private fun readHistory(file: AtomicFile): List<RecordingIncident> {
        historyPublication.confirmPending(file.baseFile, ::publishHistory)
        return readAtomic(file, "recording incident history", ::readHistoryPayload) ?: emptyList()
    }

    internal fun readHistoryPayload(input: DataInputStream): List<RecordingIncident> {
        val fields = LongArray(IncidentHistoryWire.FIELDS)
        val incidents = buildList(0) {
            val status = IncidentHistoryWire.read(input, MAX_VISIBLE_RECORDING_INCIDENTS,
                MAX_RECORDING_INCIDENT_HISTORY_RECORDS, fields) { text ->
                add(RecordingIncident(
                    occurredAtMillis = fields[1], resumedAtMillis = fields[2], acknowledgedAtMillis = fields[3],
                    kind = checkNotNull(RecordingIncidentKind.fromStorageCode(fields[0].toByte())),
                    exitReason = fields[4].toInt(), exitStatus = fields[5].toInt(),
                    pid = fields[6].toInt(), importance = fields[7].toInt(), pssKb = fields[8], rssKb = fields[9],
                    processStartedAtMillis = fields[10], captureArmedAtMillis = fields[11],
                    description = text?.takeIf { it.isNotBlank() }?.take(MAX_DESCRIPTION_CHARS),
                    observationId = fields[12],
                ))
            }
            if (status != 0) throw IOException(when {
                status <= -256 -> "Unsupported recording incident history version ${-status - 256}"
                status == -3 -> "Incident count exceeds its versioned recording history capacity"
                status == -1 -> "Invalid recording incident history magic"
                else -> "Invalid recording incident row"
            })
        }
        validateRecordingIncidentHistorySize(incidents)
        return incidents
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
        val fields = LongArray(IncidentHistoryWire.FIELDS)
        val rows = incidents.iterator()
        val written = IncidentHistoryWire.write(output, incidents.size, MAX_RECORDING_INCIDENT_HISTORY_RECORDS, fields) {
            val row = rows.next()
            fields[0] = row.kind.storageCode.toLong()
            fields[1] = row.occurredAtMillis
            fields[2] = row.resumedAtMillis
            fields[3] = row.acknowledgedAtMillis
            fields[4] = row.exitReason.toLong()
            fields[5] = row.exitStatus.toLong()
            fields[6] = row.pid.toLong()
            fields[7] = row.importance.toLong()
            fields[8] = row.pssKb
            fields[9] = row.rssKb
            fields[10] = row.processStartedAtMillis
            fields[11] = row.captureArmedAtMillis
            fields[12] = row.observationId
            row.description.orEmpty().take(MAX_DESCRIPTION_CHARS)
        }
        if (!written) throw IOException("Invalid capture observation identity")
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
