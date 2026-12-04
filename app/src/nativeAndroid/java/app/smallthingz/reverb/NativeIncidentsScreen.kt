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

internal class NativeIncidentsScreen(
    private val host: NativeScreenHost,
    private val incidents: NativeIncidentHistory = NativeIncidentHistory(host.activity),
) : NativeScreen {
    private val context = host.activity.applicationContext
    private val viewport = NativeIncidentViewportState()
    private val controller = incidents.controller
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false
    private var timer: Job? = null
    private var active = false
    private var form: NativeFormEntries? = null
    private var selecting = false
    private val selection = NativeIncidentSelection()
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
                incidents.states.collect { state ->
                    if (state.canMutate) {
                        selection.reconcile(state.history.rows, dayFilter)
                        if (state.history.rows.none { it.key == openedRow }) openedRow = null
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
        if (active && !choosingDay && deleting == null) viewport.capture(host)
        viewport.save(this)
        dayFilter?.let { putLong("day", it) }
        putString("row", openedRow)
        putBoolean("selecting", selecting)
        selection.save(this)
        // Destructive confirmations must capture fresh visible references after recreation.
    }

    override fun restoreState(state: Bundle) {
        viewport.restore(state)
        dayFilter = state.getLong("day").takeIf { state.containsKey("day") }
        openedRow = state.getString("row")
        selecting = state.getBoolean("selecting")
        selection.restore(state)
    }

    private fun filterByDay(day: Long?) {
        dayFilter = day
        choosingDay = false
        val state = controller.state
        if (state.canMutate) selection.reconcile(state.history.rows, day)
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
            if (days.size > 1 || filteredDay != null || choosingDay) {
                val selectedDate = days.find { it.epochDay == filteredDay }?.label
                button("filter.day", "Date", selectedDate ?: if (filteredDay == null) "All dates" else
                    java.time.LocalDate.ofEpochDay(filteredDay).toString()) {
                    if (!choosingDay) viewport.stop(host)
                    choosingDay = !choosingDay
                }
                if (choosingDay) {
                    button("filter.all", "All dates") { filterByDay(null) }
                    for (day in days) button("filter.day.${day.epochDay}", day.label) {
                        filterByDay(day.epochDay)
                    }
                    return result.page()
                }
            }
            if (history.rows.isNotEmpty()) {
                if (selecting) {
                    val visible = if (filteredDay == null) history.rows else history.rows.filter { it.epochDay == filteredDay }
                    val count = visible.count { it.key in selection }
                    text("selected.count", context.resources.getQuantityString(R.plurals.incidents_selected, count, count))
                    val allSelected = count > 0 && count == visible.size
                    button("selection.all", context.getString(if (allSelected) R.string.incidents_deselect_all
                        else R.string.incidents_select_all), enabled = ready && visible.isNotEmpty()) {
                        if (!controller.state.canMutate || dayFilter != filteredDay) return@button
                        if (allSelected) selection.clear()
                        else {
                            selection.add(visible)
                            selection.reconcile(controller.state.history.rows, filteredDay)
                        }
                    }
                    button("selection.delete", context.getString(R.string.incidents_delete_selected),
                        enabled = ready && count > 0) {
                        if (controller.state.canMutate && dayFilter == filteredDay) {
                            selection.reconcile(controller.state.history.rows, filteredDay)
                            controller.deleteOccurrences(selection.targets())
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
                            selection.add(group.occurrences)
                            selection.reconcile(controller.state.history.rows, dayFilter)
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
                                    if (selecting) {
                                        selection.toggle(row)
                                        selection.reconcile(controller.state.history.rows, dayFilter)
                                    }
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
        if (active && state.canMutate) {
            val rows = page.items.map { it.id }.filter { it.startsWith("day.") || it.startsWith("group.") || it.startsWith("row.") }
            viewport.bind(rows, host)
        }
        return page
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
        if (!active) return
        viewport.stop(host)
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
