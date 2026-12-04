package app.smallthingz.reverb

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class NativeIncidentsScreen(private val host: NativeScreenHost) : NativeScreen {
    private val context = host.activity.applicationContext
    private var rowOrder = emptyList<String>()
    private var position: IntArray? = null
    private var anchor: String? = null
    private var restorePending = false
    private val controller = IncidentHistoryController(host.activity)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false
    private var timer: Job? = null
    private var active = false
    private var form: NativeFormEntries? = null
    private var selecting = false
    private val selection = linkedSetOf<String>()
    private var dayFilter: Long? = null
    private var choosingDay = false
    private var openedRow: String? = null
    private var deleting: List<RecordingIncident>? = null

    override fun start() {
        active = true
        controller.refreshDisplayTimeZone()
        if (!observing) {
            observing = true
            scope.launch {
                controller.observeHistory { state ->
                    if (state.canMutate) {
                        val keys = state.history.rows.mapTo(hashSetOf()) { it.key }
                        selection.retainAll(keys)
                        if (openedRow !in keys) openedRow = null
                    }
                    if (active) { updateTimer(); host.invalidate() }
                }
            }
        }
        updateTimer()
    }

    private fun updateTimer() {
        val live = active && controller.state.history.rows.any { it.liveEnd?.ongoing == true }
        if (live && timer == null) timer = scope.launch {
            while (true) { delay(1_000); host.invalidate() }
        } else if (!live) { timer?.cancel(); timer = null }
    }

    override fun saveState() = Bundle().apply {
        capturePosition()
        position?.let { putIntArray("incidents_position", it) }
        putString("incident_anchor", anchor)
        dayFilter?.let { putLong("day", it) }
        putString("row", openedRow)
        putBoolean("selecting", selecting)
        putStringArrayList("selection", ArrayList(selection))
        // Destructive confirmations must capture fresh visible references after recreation.
    }

    override fun restoreState(state: Bundle) {
        position = state.getIntArray("incidents_position")?.takeIf { it.size == 2 && it.all { value -> value >= 0 } }
        anchor = state.getString("incident_anchor")
        restorePending = position != null
        dayFilter = state.getLong("day").takeIf { state.containsKey("day") }
        openedRow = state.getString("row")
        selecting = state.getBoolean("selecting")
        selection.clear()
        state.getStringArrayList("selection")?.let(selection::addAll)
    }

    override fun page(): NativePage {
        val state = controller.state
        val history = state.history
        val result = NativeFormEntries(context.getString(R.string.incidents_title))
        form = result
        with(result) {
            button("back", context.getString(R.string.back)) { host.activity.onBackPressedDispatcher.onBackPressed() }
            val ready = state.canMutate
            when (state.status) {
                IncidentHistoryLoadStatus.LOADING -> text("status", context.getString(R.string.incidents_loading))
                IncidentHistoryLoadStatus.UNAVAILABLE -> text("status", context.getString(
                    if (history.rows.isEmpty()) R.string.incidents_unavailable else R.string.incidents_stale))
                IncidentHistoryLoadStatus.READY -> if (history.rows.isEmpty())
                    text("empty", context.getString(R.string.incidents_empty), context.getString(R.string.incidents_empty_detail))
            }
            val days = history.days
            val filteredDay = dayFilter
            if (days.size > 1 || filteredDay != null) {
                val selectedDate = days.find { it.epochDay == filteredDay }?.label
                button("filter.day", "Date", selectedDate ?: if (filteredDay == null) "All dates" else
                    java.time.LocalDate.ofEpochDay(filteredDay).toString()) { choosingDay = !choosingDay }
                if (choosingDay) {
                    button("filter.all", "All dates") { dayFilter = null; choosingDay = false }
                    for (day in days) button("filter.day.${day.epochDay}", day.label) {
                        dayFilter = day.epochDay
                        choosingDay = false
                    }
                    return result.page()
                }
            }
            if (history.rows.isNotEmpty()) {
                if (selecting) {
                    text("selected.count", context.resources.getQuantityString(R.plurals.incidents_selected, selection.size, selection.size))
                    val allSelected = selection.size == history.rows.size
                    button("selection.all", context.getString(if (allSelected) R.string.incidents_deselect_all
                        else R.string.incidents_select_all), enabled = ready) {
                        if (allSelected) selection.clear()
                        else history.rows.mapTo(selection) { it.key }
                    }
                    button("selection.delete", context.getString(R.string.incidents_delete_selected),
                        enabled = ready && selection.isNotEmpty()) {
                        if (controller.state.canMutate) {
                            controller.deleteOccurrences(history.rows.filter { it.key in selection }.map { it.incident })
                            selection.clear()
                            selecting = false
                        }
                    }
                    button("selection.exit", context.getString(R.string.common_cancel)) { selection.clear(); selecting = false }
                } else {
                    button("selection.start", context.getString(R.string.multi_select), enabled = ready) { selecting = true }
                    button("clear.all", context.getString(R.string.incidents_clear_all), enabled = ready) {
                        if (controller.state.canMutate) deleting = history.rows.map { it.incident }
                    }
                }
            }
            val elapsed = SystemClock.elapsedRealtime()
            for (day in days) {
                if (filteredDay != null && day.epochDay != filteredDay) continue
                text("day.${day.epochDay}", day.label, heading = true)
                for (group in day.groups) {
                    val groupId = "group.${day.epochDay}.${group.key}"
                    interactive(NativeItem(groupId, group.message, kind = "heading", enabled = ready)) { command ->
                        if (command == "context.select" && controller.state.canMutate) {
                            selecting = true
                            group.occurrences.mapTo(selection) { it.key }
                        }
                    }
                    for (row in group.occurrences) {
                        val key = row.key
                        val label = row.liveEnd?.takeIf { it.ongoing }?.labelAt(elapsed) ?: row.timeLabel
                        interactive(NativeItem("row.$key", label, row.processLabel, "toggle",
                            checked = if (selecting) key in selection else row.incident.acknowledged)) { command ->
                            when (command) {
                                "context.copy" -> copy(row)
                                "context.delete" -> controller.delete(row.incident)
                                "context.details" -> openedRow = key
                                else -> if (controller.state.canMutate) {
                                    if (selecting) { if (!selection.remove(key)) selection.add(key) }
                                    else controller.toggleAcknowledged(row.incident)
                                } else openedRow = key
                            }
                        }
                        if (openedRow != key) continue
                        for ((index, line) in details(row, elapsed).lineSequence().withIndex()) {
                            text("detail.$key.$index", line)
                        }
                        button("copy.$key", context.getString(R.string.incident_copy)) { copy(row) }
                        button("delete.$key", context.getString(R.string.delete_recording), enabled = ready) {
                            controller.delete(row.incident)
                        }
                        button("detail.close.$key", context.getString(R.string.done)) { openedRow = null }
                    }
                }
            }
            if (filteredDay != null && days.none { it.epochDay == filteredDay } && ready)
                text("filter.empty", "No incidents on this date.")
        }
        deleting?.let { targets ->
            result.incidentDeleteConfirmation(context, targets.size, true, state.canMutate, onCancel = { deleting = null }) {
                if (controller.state.canMutate && deleting === targets) {
                    controller.deleteOccurrences(targets)
                    selection.clear()
                    selecting = false
                    deleting = null
                }
            }
        }
        val page = result.page()
        if (state.canMutate) {
            rowOrder = page.items.map { it.id }.filter { it.startsWith("day.") || it.startsWith("group.") || it.startsWith("row.") }
            val previous = position
            if (restorePending && previous != null && rowOrder.isNotEmpty()) {
                val exact = rowOrder.indexOf(anchor)
                host.restoreViewport(rowOrder, if (exact >= 0) exact else previous[0].coerceIn(rowOrder.indices), previous[1])
                restorePending = false
            }
        }
        return page
    }

    private fun capturePosition() {
        if (!active || restorePending || choosingDay || deleting != null) return
        val latest = host.viewportPosition(rowOrder) ?: return
        position = latest
        anchor = rowOrder.getOrNull(latest[0])
    }

    private fun details(row: IncidentPresentation, elapsed: Long): String = buildList {
        add(row.date)
        add(row.summaryAt(context, elapsed))
        row.ended?.let { add(context.getString(R.string.incident_occurrence_end, it)) }
        listOfNotNull(row.cause, row.runtime, row.age, row.description).filterTo(this) { it.isNotEmpty() }
    }.joinToString("\n")

    private fun copy(row: IncidentPresentation) {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText(context.getString(R.string.incident_copy_label),
            details(row, SystemClock.elapsedRealtime())))
        AppFeedbackCenter.post(context.getString(R.string.incident_copied), FeedbackTone.SUCCESS)
    }

    override fun action(id: String, value: String) {
        if (active) { form?.action(id, value); host.invalidate() }
    }

    override val previewsRouteBack: Boolean
        get() = deleting == null && !selecting && openedRow == null && !choosingDay && dayFilter == null

    override fun back(): Boolean {
        when {
            deleting != null -> deleting = null
            selecting -> { selecting = false; selection.clear() }
            openedRow != null -> openedRow = null
            choosingDay -> choosingDay = false
            dayFilter != null -> dayFilter = null
            else -> return false
        }
        host.invalidate()
        return true
    }

    override fun stop() {
        capturePosition()
        restorePending = position != null
        active = false
        form = null
        updateTimer()
    }
    override fun close() { stop(); scope.cancel() }
}

internal fun NativeFormEntries.incidentDeleteConfirmation(
    context: Context,
    count: Int,
    clearAll: Boolean,
    ready: Boolean,
    onCancel: () -> Unit,
    onDelete: () -> Unit,
) {
    val title = context.getString(if (clearAll) R.string.incidents_clear_all else R.string.incidents_delete_selected)
    val message = if (clearAll) context.getString(R.string.incidents_clear_all_detail)
        else context.resources.getQuantityString(R.plurals.incidents_selected, count, count)
    val delete = NativeItem("confirm.delete", context.getString(
        if (clearAll) R.string.incidents_clear_all else R.string.delete_recording), enabled = ready)
    confirmation(title, message, listOf(
        NativeItem("cancel", context.getString(R.string.common_cancel)) to onCancel,
        delete to onDelete,
    ), dismissId = "cancel", destructiveId = delete.id)
}
