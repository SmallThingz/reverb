package app.smallthingz.reverb

import android.content.Context
import android.content.res.Resources
import smallthingz.ui.reverb.ReverbIncidentDay
import smallthingz.ui.reverb.ReverbIncidentGroup
import smallthingz.ui.reverb.ReverbIncidentHistory
import smallthingz.ui.reverb.ReverbIncidentLiveEnd
import smallthingz.ui.reverb.ReverbIncidentLoadStatus
import smallthingz.ui.reverb.ReverbIncidentOccurrence
import smallthingz.ui.reverb.ReverbIncidentTarget
import smallthingz.ui.reverb.formatReverbIncidentTime
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

private fun incidentDateFormatter(locale: Locale = Locale.getDefault()): DateTimeFormatter =
    DateTimeFormatter.ofPattern("EEE, d MMM yyyy", locale)

private fun incidentClockFormatter(locale: Locale = Locale.getDefault()): DateTimeFormatter =
    DateTimeFormatter.ofPattern("h:mm:ss a", locale)

internal fun recordingIncidentDowntimeMillis(incident: RecordingIncident): Long? =
    incident.resumedAtMillis.takeIf { it > 0L }?.let { resumed ->
        (resumed - incident.occurredAtMillis).coerceAtLeast(0L)
    }

internal fun recordingExitReasonLabel(reason: Int): String = LibraryRouter.incidentLabel(0, reason, 0)

/** The host supplies only elapsed time and presentation facts, never identifiers or messages. */
@JvmInline private value class OccurrencePlan(private val bits: Long) {
    val seconds get() = bits and ((1L shl 54) - 1)
    val summary get() = (bits ushr 54).toInt() and 7
    val duration get() = (bits ushr 57).toInt() and 3
    val identity get() = (bits ushr 59).toInt() and 3
    val admission get() = (bits ushr 61).toInt()
}

private fun RecordingIncident.plan(full: Boolean = false, stop: Boolean = false): OccurrencePlan {
    val facts = (if (stop) 1 else kind.storageCode.toInt()) or
        (if (recoveryPending) 4 else 0) or
        (if (description == CaptureInputObservationReason.POLICY_SILENCED.description) 8 else 0) or
        (if (ongoingPolicyDuration != null) 16 else 0) or (if (recordingIncidentHasSessionIdentity(this)) 32 else 0) or
        (if (deleted) 64 else 0) or (if (full) 128 else 0)
    return OccurrencePlan(LibraryRouter.incident(0, facts, recordingIncidentDowntimeMillis(this) ?: -1L))
}

private fun OccurrencePlan.summaryAt(time: String, formattedDuration: String? = null): String = when (summary) {
    0 -> "Stopped at $time for " + (if (seconds == 0L) formatDurationInput(1)
        else formattedDuration ?: formatDurationInput(seconds))
    1 -> "Stopped at $time for …"
    2 -> "Stopped at $time for ?"
    3 -> "Unexpected error at $time"
    4 -> "Microphone input issue at $time"
    5 -> "Microphone input issue at $time · duration unknown"
    else -> "Microphone input issue at $time for ${formattedDuration ?: formatDurationInput(seconds)}"
}

internal fun formatIncidentStopSummary(
    incident: RecordingIncident,
    clockFormatter: DateTimeFormatter = incidentClockFormatter(),
    zone: ZoneId = ZoneId.systemDefault(),
): String = incident.plan(stop = true).summaryAt(
    clockFormatter.format(Instant.ofEpochMilli(incident.occurredAtMillis).atZone(zone)))

internal fun formatIncidentSummary(
    incident: RecordingIncident,
    clockFormatter: DateTimeFormatter = incidentClockFormatter(),
    zone: ZoneId = ZoneId.systemDefault(),
): String = incident.plan().summaryAt(
    clockFormatter.format(Instant.ofEpochMilli(incident.occurredAtMillis).atZone(zone)))

private fun formatIncidentMemory(kb: Long): String {
    if (kb < 0L) return ""
    if (kb < 1024L) return "$kb KiB"
    val mib = kb / 1024.0
    return if (mib >= 100.0) "${mib.roundToLong()} MiB" else String.format(Locale.getDefault(), "%.1f MiB", mib)
}

private fun incidentCauseLine(incident: RecordingIncident): String {
    val cause = LibraryRouter.incidentLabel(if (incident.kind == RecordingIncidentKind.UNEXPECTED_ERROR) 3 else 2,
        incident.exitReason, incident.exitStatus)
    return when {
        incident.pid <= 0 -> cause
        cause.isEmpty() -> "PID ${incident.pid}"
        else -> "$cause · PID ${incident.pid}"
    }
}

private fun StringBuilder.detail(label: String, text: String) {
    if (isNotEmpty()) append(" · ")
    append(label).append(text)
}

private fun incidentRuntimeLine(incident: RecordingIncident): String = buildString {
    if (incident.importance != Int.MIN_VALUE) append(LibraryRouter.incidentLabel(1, incident.importance, 0))
    if (incident.rssKb >= 0L) detail("RSS ", formatIncidentMemory(incident.rssKb))
    if (incident.pssKb > 0L) detail("PSS ", formatIncidentMemory(incident.pssKb))
}

private fun incidentAgeLine(incident: RecordingIncident, processAge: String?): String = buildString {
    if (processAge != null) detail("process ", processAge)
    if (incident.captureArmedAtMillis > 0L && incident.occurredAtMillis >= incident.captureArmedAtMillis) {
        detail("capture ", formatDurationInput((incident.occurredAtMillis - incident.captureArmedAtMillis) / 1000L))
    }
}

// Prepared off the UI thread once per durable revision, not when a lazy row enters composition.
internal data class IncidentPresentation(
    val incident: RecordingIncident,
    override val key: String,
    val date: String,
    val stopSummary: String,
    val cause: String,
    val runtime: String,
    val age: String,
    val description: String?,
    val started: String = date,
    val ended: String? = null,
    val epochDay: Long = 0L,
    val startLabel: String = started,
    val durationLabel: String = ended.orEmpty(),
    override val timeLabel: String = formatReverbIncidentTime(null, startLabel, durationLabel),
    override val processLabel: String = cause,
    override val liveEnd: ReverbIncidentLiveEnd? = null,
) : ReverbIncidentOccurrence, ReverbIncidentTarget {
    override val target: ReverbIncidentTarget get() = this
    override val acknowledged: Boolean get() = incident.acknowledged

    override fun matches(reference: ReverbIncidentTarget): Boolean = reference is IncidentPresentation &&
        recordingIncidentReferenceMatches(incident, reference.incident)

    val hasDetails: Boolean
        get() = cause.isNotEmpty() || runtime.isNotEmpty() || age.isNotEmpty() || description != null
}

internal fun IncidentPresentation.summaryAt(context: Context, elapsedMillis: Long): String {
    val duration = incident.ongoingPolicyDuration?.takeIf { it.isOngoing } ?: return stopSummary
    val seconds = (elapsedMillis - duration.startedAtElapsedMillis).coerceAtLeast(0L) / 1000L
    return context.getString(R.string.incident_policy_ongoing, stopSummary, formatDurationInput(seconds))
}

private data class IncidentMessage(
    val description: String?,
    val fallbackKind: RecordingIncidentKind?,
    val exitReason: Int,
) {
    val key get() = description?.let { "message:$it" } ?: "kind:${fallbackKind?.storageCode}:$exitReason"
    fun displayText(resources: Resources?): String {
        description?.let { return it }
        if (exitReason != 0) return recordingExitReasonLabel(exitReason)
        return when (fallbackKind) {
            RecordingIncidentKind.CAPTURE_INPUT_OBSERVATION ->
                resources?.getString(R.string.incident_input_heading) ?: "Microphone input issue"
            RecordingIncidentKind.UNEXPECTED_ERROR ->
                resources?.getString(R.string.incident_error_heading) ?: "Unexpected error"
            else -> resources?.getString(R.string.incident_shutdown_heading) ?: "Unexpected shutdown"
        }
    }
}

internal class IncidentHistoryPresentation(
    val rows: List<IncidentPresentation>,
    resources: Resources? = null,
    locale: Locale = Locale.getDefault(),
) {
    val hasAlert: Boolean = rows.any { !it.incident.acknowledged }
    // Keep day boundaries in the incident's local time zone. Within each day, a
    // message's newest occurrence positions its card and the rows stay newest first.
    val days: List<ReverbIncidentDay> = if (rows.isEmpty()) emptyList() else {
        val dayFormatter = DateTimeFormatter.ofPattern("EEEE, d MMM yy", locale)
        rows.groupBy { it.epochDay }.map { (epochDay, dayRows) ->
            val groups = dayRows.groupBy { row ->
                IncidentMessage(row.description, row.incident.kind.takeIf { row.description == null },
                    if (row.description == null) row.incident.exitReason else 0)
            }.map { (message, occurrences) ->
                ReverbIncidentGroup(message.key, message.displayText(resources), occurrences)
            }
            ReverbIncidentDay(epochDay, dayFormatter.format(LocalDate.ofEpochDay(epochDay)), groups)
        }
    }
}

internal enum class IncidentHistoryLoadStatus(val code: Int, val native: ReverbIncidentLoadStatus) {
    LOADING(0, ReverbIncidentLoadStatus.LOADING),
    READY(1, ReverbIncidentLoadStatus.READY),
    UNAVAILABLE(2, ReverbIncidentLoadStatus.UNAVAILABLE),
}

internal data class IncidentHistoryUiState(
    val history: IncidentHistoryPresentation = IncidentHistoryPresentation(emptyList()),
    val status: IncidentHistoryLoadStatus = IncidentHistoryLoadStatus.LOADING,
) {
    private val admission = LibraryRouter.incident(1, status.code or (if (history.rows.isEmpty()) 4 else 0), 0L).toInt()
    val canMutate: Boolean get() = admission and 4 != 0
    val showEmptyHistory: Boolean get() = admission and 8 != 0
    val nativeHistory = ReverbIncidentHistory(history.days, status.native, history.rows)

    private fun transition(event: Int, loaded: IncidentHistoryPresentation = history): IncidentHistoryUiState {
        val plan = LibraryRouter.incident(1, status.code or (event shl 3), 0L).toInt()
        val next = IncidentHistoryLoadStatus.entries[plan and 3]
        val rows = if (plan and 16 != 0) loaded else history
        return if (next == status && rows === history) this else IncidentHistoryUiState(rows, next)
    }
    fun loadStarted() = transition(1)
    fun loadFailed() = transition(2)
    fun loadSucceeded(loaded: IncidentHistoryPresentation) = transition(3, loaded)
}

internal fun recordingIncidentPresentationKey(incident: RecordingIncident): String =
    incident.plan().key(incident)

private fun OccurrencePlan.key(incident: RecordingIncident): String {
    val kind = incident.kind.storageCode
    // Learning a missing process identity may remount a legacy row; a known identity must still
    // distinguish separate process lifetimes that reused a PID and capture-arm timestamp.
    val processStart = incident.processStartedAtMillis.takeIf { it > 0L } ?: 0L
    if (identity == 2) {
        return "$kind:observation:${incident.pid}:$processStart:${incident.observationId}"
    }
    return if (identity == 1) {
        // Occurrence can move when Android enriches a provisional capture interruption. The
        // session identity survives that update and distinguishes equal-time capture incidents.
        "$kind:session:${incident.pid}:${incident.captureArmedAtMillis}:$processStart"
    } else {
        val pid = incident.pid.takeIf { it > 0 } ?: 0
        "$kind:occurrence:${incident.occurredAtMillis}:$pid:$processStart"
    }
}

internal fun prepareIncidentHistory(
    incidents: List<RecordingIncident>,
    locale: Locale = Locale.getDefault(),
    zone: ZoneId = ZoneId.systemDefault(),
    resources: Resources? = null,
): IncidentHistoryPresentation {
    // Reject ambiguous visible rows on the history-read path, before a keyed adapter can
    // redirect their actions. Tombstones remain store-owned and never enter presentation.
    class Visible(val incident: RecordingIncident, val key: String, val plan: OccurrencePlan)
    val visible = ArrayList<Visible>(minOf(incidents.size, MAX_VISIBLE_RECORDING_INCIDENTS))
    val keys = HashSet<String>()
    for (incident in incidents) {
        val plan = incident.plan(visible.size >= MAX_VISIBLE_RECORDING_INCIDENTS)
        when (plan.admission) {
            1 -> continue
            2 -> throw IOException("Recording incident presentation exceeds its visible capacity")
        }
        val key = plan.key(incident)
        if (!keys.add(key)) throw IOException("Duplicate recording incident presentation identity")
        visible.add(Visible(incident, key, plan))
    }
    // Reuse each validated key for tie ordering and rendering. Never reformat
    // an identity inside the sort comparator or construct a second sorted list.
    visible.sortWith(compareByDescending<Visible> { it.incident.occurredAtMillis }.thenBy { it.key })
    val dateFormatter = incidentDateFormatter(locale)
    val clockFormatter = incidentClockFormatter(locale)
    fun formatDateTime(millis: Long): String {
        val instant = Instant.ofEpochMilli(millis).atZone(zone)
        return "${dateFormatter.format(instant)} · ${clockFormatter.format(instant)}"
    }
    val ongoingPattern = resources?.getString(R.string.incident_occurrence_ongoing) ?: "Ongoing · %s"
    return IncidentHistoryPresentation(visible.map { row ->
        val incident = row.incident
        val localStart = Instant.ofEpochMilli(incident.occurredAtMillis).atZone(zone)
        val date = dateFormatter.format(localStart)
        val startTime = clockFormatter.format(localStart)
        val processAge = incident.processStartedAtMillis
            .takeIf { it > 0L && it <= incident.occurredAtMillis }
            ?.let { formatDurationInput((incident.occurredAtMillis - it) / 1_000L) }
        val ended = incident.resumedAtMillis.takeIf { it > 0L }?.let(::formatDateTime)
        val duration = when (row.plan.duration) {
            0 -> formatDurationInput(row.plan.seconds)
            1 -> resources?.getString(R.string.incident_occurrence_pending_recovery) ?: "Awaiting capture resume"
            2 -> resources?.getString(R.string.incident_duration_unknown) ?: "Unknown"
            else -> formatDurationInput(0)
        }
        val cause = incidentCauseLine(incident)
        IncidentPresentation(
            incident = incident,
            key = row.key,
            date = date,
            stopSummary = row.plan.summaryAt(startTime, duration),
            cause = cause,
            runtime = incidentRuntimeLine(incident),
            age = incidentAgeLine(incident, processAge),
            description = incident.description?.takeIf { it.isNotBlank() },
            started = "$date · $startTime",
            ended = ended,
            epochDay = localStart.toLocalDate().toEpochDay(),
            startLabel = startTime,
            durationLabel = duration,
            timeLabel = formatReverbIncidentTime(resources, startTime, duration),
            processLabel = buildString {
                if (incident.pid > 0) append("PID ").append(incident.pid)
                else append(resources?.getString(R.string.incident_pid_unknown) ?: "PID unknown")
                processAge?.let { detail("", resources?.getString(R.string.incident_process_age, it) ?: "Process $it") }
            },
            liveEnd = incident.ongoingPolicyDuration?.let {
                LiveIncidentEnd(it, ongoingPattern, locale, startTime, resources)
            },
        )
    }, resources, locale)
}

private data class LiveIncidentEnd(
    val duration: CaptureObservationDuration,
    val pattern: String,
    val locale: Locale,
    val start: String,
    val resources: Resources?,
) : ReverbIncidentLiveEnd {
    override val ongoing get() = duration.isOngoing
    override fun labelAt(elapsedMillis: Long): String {
        val seconds = (elapsedMillis - duration.startedAtElapsedMillis).coerceAtLeast(0L) / 1000L
        return formatReverbIncidentTime(resources, start, String.format(locale, pattern, formatDurationInput(seconds)))
    }
}

