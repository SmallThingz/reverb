package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.AppFeedbackCenter
import app.smallthingz.nativecomponents.reverb.FeedbackTone
import app.smallthingz.nativecomponents.reverb.NativeScreen
import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import app.smallthingz.nativecomponents.reverb.NativeIncidentViewportState
import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenuModel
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
) : NativeScreen<NativePage> {
    private val context = host.activity.applicationContext
    private val viewport = NativeIncidentViewportState()
    private val controller = incidents.controller
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observing = false
    private var timer: Job? = null
    private var active = false
    private var form: NativeFormEntries<NativeItem, NativePage>? = null
    private var selecting = false
        set(value) {
            field = value
            if (value) closeMenu()
        }
    private val selection = NativeIncidentSelection()
    private var dayFilter: Long? = null
    private var choosingDay = false
    private var openedRow: String? = null
    private var deleting: List<RecordingIncident>? = null
    private var menuTarget: IncidentPresentation? = null
    private var publishedMenu: NativeAnchoredMenuModel<NativeItem>? = null

    internal val admitsOccurrenceMenu: Boolean
        get() = active && host.isCurrentRoute && !selecting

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
                        menuTarget?.let { if (visibleOccurrence(it) == null) closeMenu() }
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
        val pageSelecting = selecting
        val result = NativeFormEntries(context.getString(R.string.incidents_title), NativePage)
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
                val allDates = context.getString(R.string.incidents_filter_all_dates)
                val filterLabel = selectedDate ?: filteredDay?.let {
                    incidentDayFormatter(context.resources.configuration.locales[0]).format(java.time.LocalDate.ofEpochDay(it))
                } ?: allDates
                button("filter.day", context.getString(R.string.incidents_filter_date), filterLabel) {
                    if (!choosingDay) viewport.stop(host, host.isCurrentRoute)
                    choosingDay = !choosingDay
                }
                if (choosingDay) {
                    button("filter.all", allDates) { filterByDay(null) }
                    for (day in days) button("filter.day.${day.epochDay}", day.label) {
                        filterByDay(day.epochDay)
                    }
                    val page = result.page()
                    return if (pageSelecting) page.copy(incidentSelecting = true) else page
                }
            }
            if (history.rows.isNotEmpty()) {
                if (pageSelecting) {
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
                            enabled = ready || !pageSelecting,
                            checked = if (pageSelecting) key in selection else row.incident.acknowledged)) { command ->
                            val current = visibleOccurrence(row) ?: return@interactive
                            when (command) {
                                "context.open" -> if (!selecting) menuTarget = current
                                "", "true", "false" -> if (controller.state.canMutate) {
                                    if (selecting) {
                                        selection.toggle(current)
                                        selection.reconcile(controller.state.history.rows, dayFilter)
                                    }
                                    else controller.toggleAcknowledged(current.incident)
                                } else if (!selecting) openedRow = key
                                else -> Unit
                            }
                        }
                        if (openedRow != key) continue
                        for ((index, line) in details(row, elapsed).lineSequence().withIndex()) {
                            text("detail.$key.$index", line)
                        }
                        button("copy.$key", context.getString(R.string.incident_copy)) {
                            if (openedRow == key) visibleOccurrence(row)?.let(::copy)
                        }
                        button("delete.$key", context.getString(R.string.delete_recording), enabled = ready) {
                            if (openedRow == key) visibleOccurrence(row)?.let { controller.delete(it.incident) }
                        }
                        button("detail.close.$key", context.getString(R.string.done)) {
                            if (openedRow == key) openedRow = null
                        }
                    }
                }
            }
            if (filteredDay != null && days.none { it.epochDay == filteredDay } && ready)
                text("filter.empty", context.getString(R.string.incidents_filter_empty))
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
        val menuRow = menuTarget?.let(::visibleOccurrence)
        if (menuRow == null) closeMenu()
        publishedMenu = menuRow?.let {
            NativeAnchoredMenuModel("row.${it.key}", listOf(
                NativeItem("context.copy", context.getString(R.string.incident_copy)),
                NativeItem("context.details", context.getString(R.string.incident_menu_details)),
                NativeItem("context.delete", context.getString(R.string.delete_recording), enabled = state.canMutate),
            ), dismissId = "context.dismiss")
        }
        return page.copy(anchoredMenu = publishedMenu, incidentSelecting = pageSelecting)
    }

    private fun visibleOccurrence(target: IncidentPresentation): IncidentPresentation? {
        if (!active || !host.isCurrentRoute || choosingDay || deleting != null) return null
        return controller.state.history.rows.singleOrNull {
            it.key == target.key && it.epochDay == target.epochDay && (dayFilter == null || it.epochDay == dayFilter) &&
                recordingIncidentReferenceMatches(it.incident, target.incident)
        }
    }

    private fun closeMenu() {
        menuTarget = null
        publishedMenu = null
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
        if (!active || !host.isCurrentRoute) return
        val target = menuTarget
        if (target == null) {
            form?.action(id, value)
        } else {
            val menu = publishedMenu ?: return
            if (id == menu.dismissId) {
                closeMenu()
            } else {
                if (menu.actions.none { it.id == id && it.enabled }) return
                val current = visibleOccurrence(target)
                closeMenu()
                if (current != null) when (id) {
                    "context.copy" -> copy(current)
                    "context.details" -> openedRow = current.key
                    "context.delete" -> if (controller.state.canMutate) controller.delete(current.incident)
                }
            }
        }
        host.invalidate()
    }

    override val previewsRouteBack: Boolean
        get() = menuTarget == null && deleting == null && !selecting && openedRow == null && !choosingDay && dayFilter == null

    override fun back(): Boolean {
        when {
            menuTarget != null -> closeMenu()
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
        viewport.stop(host, host.isCurrentRoute)
        closeMenu()
        active = false
        form = null
        updateTimer()
    }
    override fun close() { stop(); scope.cancel() }
}

internal fun NativeFormEntries<NativeItem, NativePage>.incidentDeleteConfirmation(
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
