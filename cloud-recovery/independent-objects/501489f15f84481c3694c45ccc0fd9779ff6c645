package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.DetailRevealGeometry
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import androidx.core.view.OneShotPreDrawListener
import kotlin.math.roundToInt

/** One explicit Create action may move the live list once, after its row has been measured. */
internal class NativeSettingsCreationReveal(
    val target: QuickSettingsTileEditorTarget,
    private val ready: () -> Boolean,
    private val isCurrent: () -> Boolean,
) {
    private var pending = true
    private var scheduled: OneShotPreDrawListener? = null

    fun cancel() {
        pending = false
        scheduled?.removeListener()
        scheduled = null
    }

    fun place(viewport: ScrollView, items: List<NativeItem>, geometry: IntArray, live: () -> Boolean) {
        if (!pending) return
        scheduled?.removeListener()
        scheduled = null
        if (!ready() || !isCurrent()) return
        val density = viewport.resources.displayMetrics.density
        var toolbar = 0
        val capsule = viewport.findViewWithTag<View>("tile.buffer.capsule") ?: return
        var bottom = -1
        var at = 1
        while (at < geometry.size && geometry[at] >= 0) {
            when (items[geometry[at]].id) {
                "save" -> toolbar = geometry[at + 4]
                "tile.cancel" -> bottom = geometry[at + 4] + (6 * density).roundToInt()
            }
            at += 5
        }
        if (toolbar <= 0 || bottom <= 0) return
        scheduled = OneShotPreDrawListener.add(viewport) {
            scheduled = null
            if (!pending || !live() || !isCurrent()) return@add
            val height = viewport.height - viewport.paddingTop - viewport.paddingBottom
            if (height <= toolbar) return@add
            if (!capsule.isAttachedToWindow || capsule.height <= 0) return@add
            val content = viewport.getChildAt(0) as ViewGroup
            val rect = Rect(0, 0, capsule.width, capsule.height)
            content.offsetDescendantRectToMyCoords(capsule, rect)
            val leading = rect.top - (8 * density).roundToInt() - toolbar
            // Fit the editor with the least movement. A short viewport starts at its selector.
            val destination = DetailRevealGeometry.creation(viewport.scrollY, height, leading, bottom)
            cancel()
            viewport.scrollTo(0, destination)
        }
    }
}
