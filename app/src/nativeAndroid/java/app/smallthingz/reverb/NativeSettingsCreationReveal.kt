package app.smallthingz.reverb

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
        var top = -1
        var bottom = -1
        var at = 1
        while (at < geometry.size && geometry[at] >= 0) {
            when (items[geometry[at]].id) {
                "save" -> toolbar = geometry[at + 4]
                "tile.buffer.ONE_SHOT" -> top = geometry[at + 2] - (8 * density).roundToInt()
                "tile.cancel" -> bottom = geometry[at + 4] + (6 * density).roundToInt()
            }
            at += 5
        }
        if (toolbar <= 0 || top < 0 || bottom <= top) return
        scheduled = OneShotPreDrawListener.add(viewport) {
            scheduled = null
            if (!pending || !live() || !isCurrent()) return@add
            val height = viewport.height - viewport.paddingTop - viewport.paddingBottom
            if (height <= toolbar) return@add
            val leading = top - toolbar
            // Fit the editor with the least movement. A short viewport starts at its selector.
            val destination = viewport.scrollY.coerceIn(minOf(bottom - height, leading), leading)
            cancel()
            viewport.scrollTo(0, destination)
        }
    }
}
