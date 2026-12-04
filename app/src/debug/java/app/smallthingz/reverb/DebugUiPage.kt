package app.smallthingz.reverb

internal enum class DebugUiControl(val id: String, val nativeId: String = id, val route: String? = null) {
    SETTINGS("navigation.settings", "nav:settings"),
    INCIDENTS("navigation.incidents", "nav:incidents"),
    LIBRARY("navigation.library", "nav:library"),
    BACK("navigation.back", "nav:back"),
    LIBRARY_FORWARD("library.scroll.forward", route = "library"),
    LIBRARY_BACKWARD("library.scroll.backward", route = "library"),
    INCIDENTS_SELECT("incidents.selection.enter", "selection.start", "incidents"),
    INCIDENTS_SELECT_ALL("incidents.selection.all", "selection.all", "incidents");

    fun itemId(route: String?) = if (this == BACK && route == "incidents") "back" else nativeId

    companion object { fun fromId(id: String) = entries.firstOrNull { it.id == id } }
}

internal enum class DebugUiStatus {
    READY, DISPATCHED, REJECTED, INVALID_REQUEST, NO_ACTIVITY, STALE_OBSERVATION, NOT_RESUMED,
    DETACHED, HIDDEN, WINDOW_UNFOCUSED, NO_MAIN_ROOT, NOT_LAID_OUT, MOVING, NOT_PRESENT, AMBIGUOUS,
    DISABLED, NO_ACCESSIBLE_ACTION, SURFACE_BLOCKED, TREE_LIMIT
}

internal data class DebugUiControlState(val id: String, val status: DebugUiStatus)
internal data class DebugUiSnapshot(
    val generation: String?, val status: DebugUiStatus,
    val pageTitle: String?, val controls: List<DebugUiControlState>,
    val route: String? = null, val incidentsSelecting: Boolean? = null, val libraryScrollOffset: Int? = null,
)
internal data class DebugUiResult(val status: DebugUiStatus, val snapshot: DebugUiSnapshot)

internal const val DEBUG_UI_ITEM_LIMIT = 4096

internal data class DebugUiScroll(val offset: Int, val forward: Boolean, val backward: Boolean)

internal fun inspectNativePage(
    page: NativePage, route: String, selectAllLabel: String, scroll: DebugUiScroll? = null,
): DebugUiSnapshot {
    if (page.sheet != null || page.anchoredMenu != null) return DebugUiSnapshot(null, DebugUiStatus.SURFACE_BLOCKED, page.title,
        DebugUiControl.entries.map { DebugUiControlState(it.id, DebugUiStatus.SURFACE_BLOCKED) }, route)
    if (page.items.size > DEBUG_UI_ITEM_LIMIT) return DebugUiSnapshot(null, DebugUiStatus.TREE_LIMIT, null,
        DebugUiControl.entries.map { DebugUiControlState(it.id, DebugUiStatus.TREE_LIMIT) })
    val controls = DebugUiControl.entries.map { control ->
        val matches = page.items.filter { it.id == control.itemId(route) }
        val status = when {
            control.route != null && control.route != route -> DebugUiStatus.NOT_PRESENT
            control == DebugUiControl.LIBRARY_FORWARD -> scrollStatus(scroll?.forward)
            control == DebugUiControl.LIBRARY_BACKWARD -> scrollStatus(scroll?.backward)
            matches.isEmpty() -> DebugUiStatus.NOT_PRESENT
            matches.size > 1 -> DebugUiStatus.AMBIGUOUS
            !matches.single().enabled -> DebugUiStatus.DISABLED
            matches.single().kind != "button" -> DebugUiStatus.NO_ACCESSIBLE_ACTION
            control == DebugUiControl.INCIDENTS_SELECT_ALL && matches.single().label != selectAllLabel -> DebugUiStatus.NOT_PRESENT
            else -> DebugUiStatus.READY
        }
        DebugUiControlState(control.id, status)
    }

    val selecting = when {
        route != "incidents" -> null
        page.items.any { it.id == "selection.exit" } -> true
        page.items.any { it.id == "selection.start" } -> false
        else -> null
    }
    return DebugUiSnapshot(null, DebugUiStatus.READY, page.title, controls, route, selecting, scroll?.offset)
}

private fun scrollStatus(advertised: Boolean?) = when (advertised) {
    true -> DebugUiStatus.READY
    false -> DebugUiStatus.NO_ACCESSIBLE_ACTION
    null -> DebugUiStatus.NOT_PRESENT
}

internal fun activateObservedControl(
    control: DebugUiControl,
    generation: String,
    snapshot: () -> DebugUiSnapshot,
    before: DebugUiSnapshot = snapshot(),
    dispatch: (String, String) -> Boolean,
): DebugUiResult {
    if (before.generation != generation) return DebugUiResult(DebugUiStatus.STALE_OBSERVATION, before)
    val status = before.controls.single { it.id == control.id }.status
    if (status != DebugUiStatus.READY) return DebugUiResult(status, before)
    val accepted = dispatch(control.itemId(before.route), "")
    return DebugUiResult(if (accepted) DebugUiStatus.DISPATCHED else DebugUiStatus.REJECTED, snapshot())
}
