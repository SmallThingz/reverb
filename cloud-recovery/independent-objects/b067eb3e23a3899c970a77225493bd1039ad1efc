package app.smallthingz.reverb

import android.graphics.Rect
import android.widget.EditText
import android.widget.ScrollView
import androidx.core.view.OneShotPreDrawListener

internal enum class LibraryDetailMode { PLAYBACK, INFO, RENAME }
internal data class LibraryDetailTarget(val key: String, val mode: LibraryDetailMode)

/** Uses the mounted window's physical child bounds. All coordinates are in scroll-content pixels. */
internal class NativeLibraryReveal {
    private var target: LibraryDetailTarget? = null
    private var cancelled = false
    private var renameState: Pair<String, String?>? = null
    private var previous: Measurement? = null
    private var scheduled: OneShotPreDrawListener? = null

    private data class Measurement(
        val width: Int, val height: Int, val viewport: Int,
        val field: Rect?, val editor: Rect?, val validation: Boolean,
    )

    fun update(next: LibraryDetailTarget?) {
        if (target == next) return
        cancel()
        target = next
        cancelled = false
        previous = null
        renameState = null
    }

    fun cancel() {
        cancelled = true
        scheduled?.removeListener()
        scheduled = null
    }

    fun bind(view: ScrollView, items: List<NativeItem>, geometry: IntArray, edit: EditText?,
             canPlace: () -> Boolean) {
        val detail = target ?: return
        if (detail.mode == LibraryDetailMode.RENAME) {
            val field = items.firstOrNull { it.id == detail.key + ".name-edit" } ?: return
            val state = field.value to field.validationError
            if (state != renameState) {
                renameState = state
                previous = null
                cancelled = false
            }
        }
        if (cancelled) return
        val header = Rect()
        var field: Rect? = null
        var validation = false
        val prefix = detail.key + "."
        var offset = 1
        while (offset < geometry.size && geometry[offset] >= 0) {
            val item = items[geometry[offset]]
            if (item.id.startsWith(prefix)) {
                val left = geometry[offset + 1]
                val top = geometry[offset + 2]
                val right = geometry[offset + 3]
                val bottom = geometry[offset + 4]
                header.union(left, top, right, bottom)
                if (item.id == prefix + "name-edit") {
                    field = Rect(left, top, right, bottom)
                    validation = item.validationError != null
                }
            }
            offset += 5
        }
        scheduled?.removeListener()
        scheduled = null
        if (header.isEmpty || (detail.mode == LibraryDetailMode.RENAME && field == null)) return
        val outline = field
        val editor = outline?.let { bounds ->
            Rect(bounds).apply {
                top = (top + (edit?.compoundPaddingTop ?: 0)).coerceAtMost(bottom)
                bottom = (bottom - (edit?.compoundPaddingBottom ?: 0)).coerceAtLeast(top)
            }
        }
        scheduled = OneShotPreDrawListener.add(view) {
            scheduled = null
            val inset = (view as? NativeCatalogScrollView)?.pinnedHeaderHeight ?: 0
            val available = view.height - maxOf(view.paddingTop, inset) - view.paddingBottom
            if (available <= 0) return@add
            fun relative(rect: Rect?) = rect?.let { Rect(it).apply { this.offset(-header.left, -header.top) } }
            val size = Measurement(header.width(), header.height(), available, relative(outline), relative(editor), validation)
            if (size == previous) return@add
            previous = size
            if (!canPlace()) return@add
            val rect = if (outline == null) {
                Rect(header).apply { bottom = top + height().coerceAtMost(available) }
            } else {
                val top = (header.bottom - available).coerceAtLeast(header.top)
                when {
                    validation || top <= outline.top -> Rect(header).also { it.top = top }
                    outline.height() <= available -> outline
                    else -> checkNotNull(editor)
                }
            }
            // Match RecyclerView's minimal vertical delta, including preference for the leading edge.
            val visibleTop = view.scrollY + inset
            val delta = if (rect.top < visibleTop) rect.top - visibleTop
                else minOf(rect.top - visibleTop, (rect.bottom - visibleTop - available).coerceAtLeast(0))
            if (delta != 0) view.scrollBy(0, delta)
        }
    }
}
