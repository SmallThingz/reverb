package app.smallthingz.reverb

import android.os.Bundle

internal class NativeIncidentSelection {
    // A null reference is only possible when reading an older, key-only Activity state.
    private val selected = linkedMapOf<String, RecordingIncident?>()
    val size: Int get() = selected.size
    operator fun contains(key: String): Boolean = key in selected

    fun clear() = selected.clear()

    fun add(rows: List<IncidentPresentation>) {
        for (row in rows) selected[row.key] = row.incident
    }

    fun toggle(row: IncidentPresentation) {
        if (row.key in selected) selected.remove(row.key) else selected[row.key] = row.incident
    }

    /** Only a successful history read can retire or enrich a selected occurrence. */
    fun reconcile(rows: List<IncidentPresentation>, day: Long? = null) {
        if (selected.isEmpty()) return
        val next = linkedMapOf<String, RecordingIncident?>()
        val ambiguous = mutableSetOf<String>()
        for ((key, reference) in selected) {
            val row = if (reference == null) rows.singleOrNull { it.key == key }
                else rows.singleOrNull { matchesSelection(it.incident, reference) }
            if (row == null || (day != null && row.epochDay != day)) continue
            val incident = row.incident
            // A less complete read can remount the row. Keep known process/session evidence
            // so a later process reusing its PID cannot inherit the selection.
            val target = if (reference == null) incident else {
                val pid = if (incident.pid <= 0 && reference.pid > 0) reference.pid else incident.pid
                val started = if (incident.processStartedAtMillis <= 0 && reference.processStartedAtMillis > 0)
                    reference.processStartedAtMillis else incident.processStartedAtMillis
                val armed = if (incident.captureArmedAtMillis <= 0 && reference.captureArmedAtMillis > 0)
                    reference.captureArmedAtMillis else incident.captureArmedAtMillis
                if (pid == incident.pid && started == incident.processStartedAtMillis && armed == incident.captureArmedAtMillis)
                    incident
                else incident.copy(pid = pid, processStartedAtMillis = started, captureArmedAtMillis = armed)
            }
            if (next.put(row.key, target) != null) ambiguous.add(row.key)
        }
        for (key in ambiguous) next.remove(key)
        selected.clear()
        selected.putAll(next)
    }

    fun targets(): List<RecordingIncident> = selected.values.filterNotNull()

    private fun matchesSelection(candidate: RecordingIncident, reference: RecordingIncident): Boolean {
        if (candidate.pid > 0 && reference.pid > 0 && candidate.pid != reference.pid) return false
        if (candidate.processStartedAtMillis > 0 && reference.processStartedAtMillis > 0 &&
            candidate.processStartedAtMillis != reference.processStartedAtMillis) return false
        return recordingIncidentReferenceMatches(candidate, reference)
    }

    fun save(state: Bundle) {
        state.putStringArrayList("selection", ArrayList(selected.keys))
        val refs = Bundle()
        for ((key, ref) in selected) if (ref != null) {
            refs.putLongArray(key, longArrayOf(ref.kind.storageCode.toLong(), ref.occurredAtMillis,
                ref.pid.toLong(), ref.processStartedAtMillis, ref.captureArmedAtMillis, ref.observationId))
        }
        state.putBundle("incident_selection_refs", refs)
    }

    fun restore(state: Bundle) {
        clear()
        val refs = state.getBundle("incident_selection_refs")
        if (refs == null && state.containsKey("incident_selection_refs")) return
        val keys: List<*> = state.getStringArrayList("selection") ?: return
        if (keys.any { it !is String }) return
        for (entry in keys) {
            val key = entry as String
            val fields = refs?.getLongArray(key)
            if (fields == null) {
                // A missing reference is legacy state; a present malformed one is not.
                if (refs?.containsKey(key) != true) selected[key] = null
                continue
            }
            if (fields.size != 6) continue
            val code = fields[0]
            val pid = fields[2]
            if (code !in Byte.MIN_VALUE.toLong()..Byte.MAX_VALUE.toLong() ||
                pid !in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) continue
            val kind = RecordingIncidentKind.fromStorageCode(code.toByte()) ?: continue
            val ref = RecordingIncident(kind = kind, occurredAtMillis = fields[1], pid = pid.toInt(),
                processStartedAtMillis = fields[3], captureArmedAtMillis = fields[4], observationId = fields[5])
            selected[key] = ref
        }
    }
}
