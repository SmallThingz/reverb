package app.smallthingz.reverb

import android.graphics.PointF
import android.graphics.Rect
import android.view.View
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/** Binds one menu publication to the physical row that requested it. */
internal class NativeWindowAnchoredMenu(
    private val activity: ComponentActivity,
    private val live: (String) -> Boolean,
    private val ownsRow: (View, String) -> Boolean,
    private val dispatch: (String, String) -> Boolean,
) {
    private data class Anchor(val route: String, val view: View, val id: String, val origin: PointF?)
    private class Publication(val route: String, val model: NativeAnchoredMenuModel, var anchor: Anchor?) {
        var dark: Boolean? = null
        var finished = false
        var dismissRequested = false
        var dismissPosted = false
    }
    private var menu: NativeAnchoredMenu? = null
    private var trigger: Anchor? = null
    private var current: Publication? = null
    private var permit: String? = null
    val active get() = current != null
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        val publication = current
        if (event == Lifecycle.Event.ON_RESUME && publication?.dark != null) {
            // MainActivity can keep an equal page across pause/resume without another present().
            activity.window.decorView.post {
                if (current === publication) publication.dark?.let(::bind)
            }
        }
    }

    fun remember(route: String, view: View, id: String, origin: PointF?) {
        if (!active && live(route) && view.isAttachedToWindow && view.isEnabled && ownsRow(view, id))
            trigger = Anchor(route, view, id, origin?.let { PointF(it.x, it.y) })
    }

    fun publish(route: String, model: NativeAnchoredMenuModel?): Boolean {
        val previous = current
        if (previous?.route == route && previous.model == model) return false
        if (trigger?.route != route) trigger = null
        if (previous == null && model == null) return false
        val anchor = (previous?.anchor ?: trigger)?.takeIf { it.route == route && it.id == model?.anchorId }
        close()
        if (model != null) {
            current = Publication(route, model, anchor)
            activity.lifecycle.addObserver(lifecycleObserver)
        }
        return true
    }

    fun close() {
        if (current != null) activity.lifecycle.removeObserver(lifecycleObserver)
        current = null
        trigger = null
        permit = null
        menu?.close()
    }

    fun retireAnchor() {
        trigger = null
        val publication = current ?: return
        publication.anchor = null
        menu?.close()
        dismissAfterLayout(publication)
    }

    private fun admitted(p: Publication) = current === p && !p.finished && live(p.route) &&
        activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun hasAnchor(p: Publication): Boolean {
        val a = p.anchor ?: return false
        return a.view.isAttachedToWindow && a.view.isShown &&
            a.view.getGlobalVisibleRect(Rect()) && ownsRow(a.view, a.id)
    }

    fun bind(dark: Boolean) {
        val p = current ?: return
        p.dark = dark
        if (!admitted(p)) return
        if (p.dismissRequested || !hasAnchor(p)) {
            menu?.close()
            dismissAfterLayout(p)
            return
        }
        if (menu?.panel != null) {
            menu?.bindPalette(dark)
            return
        }
        val a = checkNotNull(p.anchor)
        val popup = menu ?: NativeAnchoredMenu(activity).also { menu = it }
        val shown = popup.show(a.view, a.origin, p.model, dark, { admitted(p) }) { id ->
            if (id == p.model.dismissId || (a.view.isEnabled && hasAnchor(p))) deliver(p, id)
            else dismissAfterLayout(p)
        }
        if (!shown) dismissAfterLayout(p)
    }

    private fun dismissAfterLayout(p: Publication) {
        val id = p.model.dismissId ?: return
        p.dismissRequested = true
        if (p.dismissPosted || p.finished) return
        p.dismissPosted = true
        activity.window.decorView.post {
            p.dismissPosted = false
            if (admitted(p)) deliver(p, id)
        }
    }

    private fun deliver(p: Publication, id: String) {
        if (!admitted(p) || permit != null) return
        val action = p.model.actions.firstOrNull { it.id == id && it.enabled }
        if (id != p.model.dismissId && (action == null || p.anchor?.view?.isEnabled != true || !hasAnchor(p))) return
        // The popup may already have retired, and dispatch may synchronously publish a successor.
        permit = id
        try {
            if (dispatch(id, action?.value.orEmpty()) && permit == null) p.finished = true
        } finally {
            permit = null
        }
    }

    fun consume(id: String): Boolean {
        if (permit != id) return false
        permit = null
        return true
    }
}
