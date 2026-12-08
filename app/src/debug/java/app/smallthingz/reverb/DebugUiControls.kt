package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeScreenMotion
import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.ref.WeakReference
import java.util.UUID

internal class DebugUiActivities : Application.ActivityLifecycleCallbacks {
    private val session = UUID.randomUUID().toString()
    private var revision = 0L
    private var activity = WeakReference<MainActivity>(null)
    private var presented = WeakReference<NativePage>(null)
    private var viewport = WeakReference<View>(null)
    private var targets = emptyMap<DebugUiControl, WeakReference<View>>()
    private var observation: DebugUiSnapshot? = null
    var resumed = false
        private set
    val current get() = activity.get()

    fun observe(
        snapshot: DebugUiSnapshot, page: NativePage? = null, scrollView: View? = null,
        mounted: Map<DebugUiControl, View> = emptyMap(),
    ): DebugUiSnapshot {
        if (snapshot != observation || presented.get() !== page || viewport.get() !== scrollView ||
            targets.size != mounted.size || mounted.any { (key, view) -> targets[key]?.get() !== view }) {
            targets = mounted.mapValues { WeakReference(it.value) }
            viewport = WeakReference(scrollView)
            presented = WeakReference(page)
            observation = snapshot
            revision++
        }
        return snapshot.copy(generation = if (current == null) null else "$session:$revision")
    }

    override fun onActivityResumed(value: Activity) {
        if (value !is MainActivity) return
        activity = WeakReference(value)
        resumed = true
        revision++
    }

    override fun onActivityPaused(value: Activity) {
        if (current === value) {
            resumed = false
            revision++
        }
    }

    override fun onActivityDestroyed(value: Activity) {
        if (current === value) {
            resumed = false
            activity.clear()
            revision++
        }
    }

    override fun onActivityCreated(value: Activity, state: Bundle?) = Unit
    override fun onActivityStarted(value: Activity) = Unit
    override fun onActivityStopped(value: Activity) = Unit
    override fun onActivitySaveInstanceState(value: Activity, state: Bundle) = Unit
}

internal class DebugUiControls(private val activities: DebugUiActivities) {
    private data class Capture(val snapshot: DebugUiSnapshot, val targets: Map<DebugUiControl, View>)

    fun snapshot(): DebugUiSnapshot = capture().snapshot

    fun activate(control: DebugUiControl, generation: String): DebugUiResult {
        val before = capture()
        return activateObservedControl(control, generation, ::snapshot, before.snapshot) { _, _ ->
            before.targets.getValue(control).performAccessibilityAction(control.action, null)
        }
    }

    private fun capture(): Capture {
        check(Looper.myLooper() == Looper.getMainLooper())
        val activity = activities.current
        val navigation = activity?.nativeNavigationObservation()
        val route = navigation?.first
        val page = activity?.nativeScreenPage()
        fun unavailable(status: DebugUiStatus): Capture {
            val state = DebugUiSnapshot(null, status, page?.title,
                DebugUiControl.entries.map { DebugUiControlState(it.id, status) }, route)
            return Capture(activities.observe(state, page), emptyMap())
        }

        if (activity == null) return unavailable(DebugUiStatus.NO_ACTIVITY)
        if (!activities.resumed || activity.isFinishing || activity.isDestroyed)
            return unavailable(DebugUiStatus.NOT_RESUMED)
        if (route == null) return unavailable(DebugUiStatus.NO_MAIN_ROOT)
        val surface = navigation?.second ?: return unavailable(DebugUiStatus.DETACHED)
        val decor = surface.rootView
        if (!decor.isAttachedToWindow) return unavailable(DebugUiStatus.DETACHED)
        if (!decor.isShown || decor.windowVisibility != View.VISIBLE) return unavailable(DebugUiStatus.HIDDEN)
        if (!decor.hasWindowFocus()) return unavailable(DebugUiStatus.WINDOW_UNFOCUSED)
        if (surface is NativeScreenMotion && surface.moving) return unavailable(DebugUiStatus.MOVING)
        if (!decor.isLaidOut || decor.isLayoutRequested) return unavailable(DebugUiStatus.NOT_LAID_OUT)
        if (page == null) return unavailable(DebugUiStatus.NOT_LAID_OUT)

        val viewport = activity.nativeLibraryViewport()
        val model = inspectNativePage(page, route, activity.getString(R.string.incidents_select_all))
        if (model.status != DebugUiStatus.READY) {
            return Capture(activities.observe(model, page, viewport), emptyMap())
        }
        val buttons = if (surface is NativeScreenMotion) {
            mountedButtons(surface.content, route) ?: return unavailable(DebugUiStatus.TREE_LIMIT)
        } else {
            // About owns a separate dialog window. Only its live close handle is a debug command.
            mapOf(DebugUiControl.BACK.itemId(route) to listOf(surface))
        }
        val targets = mutableMapOf<DebugUiControl, View>()
        var scrollOffset: Int? = null
        val controls = model.controls.map { state ->
            val control = checkNotNull(DebugUiControl.fromId(state.id))
            val candidates = when {
                control.action != AccessibilityNodeInfo.ACTION_CLICK && viewport != null -> listOf(viewport)
                state.status != DebugUiStatus.READY -> return@map state
                else -> buttons[control.itemId(route)].orEmpty()
            }
            val observations = candidates.map { view -> view to admission(view, decor, control.action) }
            val ready = observations.filter { it.second == DebugUiStatus.READY }
            val status = when (ready.size) {
                0 -> observations.firstOrNull()?.second ?: DebugUiStatus.NOT_PRESENT
                1 -> {
                    targets[control] = ready.single().first
                    DebugUiStatus.READY
                }
                else -> DebugUiStatus.AMBIGUOUS
            }
            if (control.action != AccessibilityNodeInfo.ACTION_CLICK &&
                (status == DebugUiStatus.READY || status == DebugUiStatus.NO_ACCESSIBLE_ACTION)) {
                scrollOffset = viewport?.scrollY
            }
            state.copy(status = status)
        }
        val snapshot = model.copy(controls = controls, libraryScrollOffset = scrollOffset)
        return Capture(activities.observe(snapshot, page, viewport, targets), targets)
    }

    private val DebugUiControl.action: Int get() = when (this) {
        DebugUiControl.LIBRARY_FORWARD -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        DebugUiControl.LIBRARY_BACKWARD -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        else -> AccessibilityNodeInfo.ACTION_CLICK
    }

    /** Button tags belong to renderer actions. A translated caption is never an action identity. */
    private fun mountedButtons(root: View, route: String): Map<String, List<Button>>? {
        val ids = DebugUiControl.entries.mapTo(mutableSetOf()) { it.itemId(route) }
        val found = mutableMapOf<String, MutableList<Button>>()
        val pending = ArrayDeque<View>()
        pending.add(root)
        var visited = 0
        while (pending.isNotEmpty()) {
            val view = pending.removeLast()
            visited++
            if (view is Button) {
                val id = view.tag as? String
                if (id != null && id in ids) found.getOrPut(id) { mutableListOf() }.add(view)
            }
            if (view is ViewGroup) {
                if (view.childCount > DEBUG_UI_ITEM_LIMIT - visited - pending.size) return null
                for (i in view.childCount - 1 downTo 0) pending.add(view.getChildAt(i))
            }
        }
        return found
    }

    private fun admission(view: View, decor: View, action: Int): DebugUiStatus {
        if (!view.isAttachedToWindow || view.rootView !== decor) return DebugUiStatus.DETACHED
        if (!view.isShown) return DebugUiStatus.HIDDEN
        if (!view.hasWindowFocus()) return DebugUiStatus.WINDOW_UNFOCUSED
        if (view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO ||
            generateSequence(view) { it.parent as? View }.any {
                it.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }) return DebugUiStatus.SURFACE_BLOCKED
        if (!view.isEnabled) return DebugUiStatus.DISABLED
        if (!view.isLaidOut || view.isLayoutRequested || view.width == 0 || view.height == 0)
            return DebugUiStatus.NOT_LAID_OUT
        val node = view.createAccessibilityNodeInfo() ?: return DebugUiStatus.NOT_PRESENT
        return try {
            when {
                !node.isVisibleToUser -> DebugUiStatus.HIDDEN
                !node.isEnabled -> DebugUiStatus.DISABLED
                node.actionList.none { it.id == action } -> DebugUiStatus.NO_ACCESSIBLE_ACTION
                else -> DebugUiStatus.READY
            }
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }
}
