package app.smallthingz.reverb

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import java.lang.ref.WeakReference
import java.util.UUID

internal class DebugUiActivities : Application.ActivityLifecycleCallbacks {
    private val session = UUID.randomUUID().toString()
    private var revision = 0L
    private var activity = WeakReference<MainActivity>(null)
    private var presented = WeakReference<NativePage>(null)
    private var viewport = WeakReference<View>(null)
    private var observation: DebugUiSnapshot? = null
    var resumed = false
        private set
    val current get() = activity.get()

    fun observe(snapshot: DebugUiSnapshot, page: NativePage? = null, scrollView: View? = null): DebugUiSnapshot {
        if (snapshot != observation || presented.get() !== page || viewport.get() !== scrollView) {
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
    fun snapshot(): DebugUiSnapshot {
        check(Looper.myLooper() == Looper.getMainLooper())
        val activity = activities.current
        val page = activity?.nativeScreenPage()
        val route = activity?.nativeScreenRoute()
        fun unavailable(status: DebugUiStatus) = activities.observe(DebugUiSnapshot(null, status, page?.title,
            DebugUiControl.entries.map { DebugUiControlState(it.id, status) }, route), page)

        if (activity == null) return unavailable(DebugUiStatus.NO_ACTIVITY)
        if (!activities.resumed || activity.isFinishing || activity.isDestroyed)
            return unavailable(DebugUiStatus.NOT_RESUMED)
        val decor = activity.window.peekDecorView() ?: return unavailable(DebugUiStatus.DETACHED)
        if (!decor.isAttachedToWindow) return unavailable(DebugUiStatus.DETACHED)
        if (!decor.isShown) return unavailable(DebugUiStatus.HIDDEN)
        if (!decor.hasWindowFocus()) return unavailable(DebugUiStatus.WINDOW_UNFOCUSED)
        if (!decor.isLaidOut || decor.isLayoutRequested) return unavailable(DebugUiStatus.NOT_LAID_OUT)
        if (page == null || route == null) return unavailable(DebugUiStatus.NO_MAIN_ROOT)
        val viewport = activity.nativeLibraryViewport()
        val scroll = viewport?.let(::observeScroll)
        val snapshot = inspectNativePage(page, route, activity.getString(R.string.incidents_select_all), scroll)
        return activities.observe(snapshot, page, viewport)
    }

    fun activate(control: DebugUiControl, generation: String): DebugUiResult {
        return activateObservedControl(control, generation, ::snapshot) { id, value ->
            val activity = checkNotNull(activities.current)
            val action = when (control) {
                DebugUiControl.LIBRARY_FORWARD -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                DebugUiControl.LIBRARY_BACKWARD -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> null
            }
            if (action == null) activity.dispatchNativeAction(id, value)
            else activity.nativeLibraryViewport()?.performAccessibilityAction(action, null) == true
        }
    }

    private fun observeScroll(view: View): DebugUiScroll? {
        if (!view.isAttachedToWindow || !view.isShown || !view.isEnabled || !view.isLaidOut || view.isLayoutRequested) return null
        val node = view.createAccessibilityNodeInfo() ?: return null
        return try {
            if (!node.isVisibleToUser || !node.isEnabled) null else DebugUiScroll(
                view.scrollY,
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD },
                node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD },
            )
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }
}
