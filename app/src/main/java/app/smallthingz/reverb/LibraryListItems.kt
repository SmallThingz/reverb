package app.smallthingz.reverb

import android.content.Context
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

/** Mechanical extraction of FilesScreen's released section model; input order remains authoritative. */
internal sealed class LibraryListItem {
    data class Header(val dateLabel: String) : LibraryListItem()
    data class Recording(val recording: RecordingEntity) : LibraryListItem()
    data class Pending(val save: PendingSave) : LibraryListItem()
    data class SaveRecoveryStatus(val message: String, val catalog: Boolean = false) : LibraryListItem()
    object RetryFailedSaves : LibraryListItem()
}

internal fun buildLibraryListItems(context: Context, recordings: List<RecordingEntity>): List<LibraryListItem> =
    if (recordings.isEmpty()) emptyList()
    else buildLibraryListItems(recordings, android.text.format.DateFormat.getLongDateFormat(context))

internal fun buildLibraryListItems(recordings: List<RecordingEntity>, dateFormat: DateFormat): List<LibraryListItem> {
    if (recordings.isEmpty()) return emptyList()
    val items = mutableListOf<LibraryListItem>()
    val calendar = dateFormat.calendar.clone() as Calendar
    val date = Date()
    var previousEra = -1
    var previousYear = -1
    var previousDay = -1
    var dateHeader = ""
    var currentDateHeader = ""
    recordings.forEach { recording ->
        calendar.timeInMillis = recording.startedAtMillis
        val era = calendar.get(Calendar.ERA)
        val year = calendar.get(Calendar.YEAR)
        val day = calendar.get(Calendar.DAY_OF_YEAR)
        if (era != previousEra || year != previousYear || day != previousDay) {
            previousEra = era
            previousYear = year
            previousDay = day
            date.time = recording.startedAtMillis
            dateHeader = dateFormat.format(date)
        }
        if (dateHeader != currentDateHeader) {
            currentDateHeader = dateHeader
            items.add(LibraryListItem.Header(dateHeader))
        }
        items.add(LibraryListItem.Recording(recording))
    }
    return items
}

internal fun buildPendingSaveItems(pending: List<PendingSave>, finishedRecordings: Map<String, String>): List<LibraryListItem.Pending> =
    if (pending.isEmpty()) emptyList() else pending.mapNotNull {
        if (it.matchesPublishedRecording(finishedRecordings)) null else LibraryListItem.Pending(it)
    }

/** A published catalog row remains owned by its pending job until source/journal retirement. */
internal fun pendingSaveOutputIdentities(pending: List<PendingSave>): Map<String, Set<String>> {
    var outputs: MutableMap<String, MutableSet<String>>? = null
    for (job in pending) {
        val id = job.publishedRecordingId
        val identity = job.publishedRecordingIdentity
        if (job.terminallyRetired || id.isNullOrBlank() || identity.isNullOrBlank()) continue
        if (outputs == null) outputs = mutableMapOf()
        outputs.getOrPut(id) { HashSet() }.add(identity)
    }
    return outputs ?: emptyMap()
}

internal fun recordingOwnedByPendingSave(recording: RecordingEntity, outputs: Map<String, Set<String>>): Boolean =
    recording.fileIdentity.isNotBlank() && outputs[recording.id]?.any {
        fileIdentityMatches(it, recording.fileIdentity)
    } == true

internal fun buildPendingSaveSection(
    pending: List<PendingSave>,
    finishedRecordings: Map<String, String>,
    readiness: DurableSaveJobs.Readiness = DurableSaveJobs.Readiness(loaded = true),
    catalogFailureMessage: String? = null,
): List<LibraryListItem> = libraryPrefix(pending, finishedRecordings, readiness, catalogFailureMessage, null)

private fun prefixPlan(readiness: DurableSaveJobs.Readiness, catalogFailed: Boolean, failedJob: Boolean,
    rows: Boolean = false, finished: Boolean = false, interactive: Boolean = false): Int =
    LibraryRouter.route(0x4c530000, (if (rows) 1 else 0) or (if (finished) 2 else 0) or
        (if (readiness.loaded) 4 else 0) or (if (readiness.recoveryFailure != null) 8 else 0) or
        (if (catalogFailed) 16 else 0) or (if (failedJob) 32 else 0) or (if (interactive) 64 else 0))

/** The full screen supplies resources for its leading recovery notice. */
internal fun libraryPrefix(
    pending: List<PendingSave>,
    finished: Map<String, String>,
    readiness: DurableSaveJobs.Readiness,
    catalogMessage: String?,
    resources: android.content.res.Resources?,
): List<LibraryListItem> {
    val rows = buildPendingSaveItems(pending, finished)
    val plan = prefixPlan(readiness, catalogMessage != null, rows.any { it.save.phase == SavePhase.FAILED },
        rows.isNotEmpty(), finished.isNotEmpty())
    val banner = when (plan and 12) {
        4 -> resources?.getString(R.string.save_jobs_recovering)
        8 -> resources?.getString(R.string.save_jobs_recovery_failed)
        else -> null
    }
    if (banner == null && plan and 3 == 0) return rows
    return buildList(rows.size + 3) {
        if (banner != null) add(LibraryListItem.SaveRecoveryStatus(banner))
        if (plan and 2 != 0) add(LibraryListItem.SaveRecoveryStatus(checkNotNull(catalogMessage), catalog = true))
        if (plan and 1 != 0) add(LibraryListItem.RetryFailedSaves)
        addAll(rows)
    }
}

internal fun performLibraryFailedSaveRetry(
    canInteract: Boolean,
    pending: List<PendingSave>,
    readiness: DurableSaveJobs.Readiness = DurableSaveJobs.Readiness(loaded = true),
    catalogFailed: Boolean = false,
    retry: () -> Unit,
): Boolean {
    if (!canInteract || prefixPlan(readiness, catalogFailed,
            pending.any { it.phase == SavePhase.FAILED }, interactive = true) and 16 == 0) return false
    retry()
    return true
}

internal fun libraryListItemKey(item: LibraryListItem): String = when (item) {
    is LibraryListItem.Header -> "header:" + item.dateLabel
    is LibraryListItem.Recording -> "recording:" + item.recording.id
    is LibraryListItem.Pending -> "save-job:" + item.save.id
    is LibraryListItem.SaveRecoveryStatus -> if (item.catalog) "library-catalog-recovery" else "save-job-recovery"
    LibraryListItem.RetryFailedSaves -> "save-jobs-retry"
}
