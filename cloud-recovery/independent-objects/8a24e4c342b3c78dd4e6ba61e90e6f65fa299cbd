package app.smallthingz.reverb

import android.graphics.drawable.Drawable
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import kotlin.math.roundToInt
import org.smallthingz.ui.NativeSurfaceMaterial

internal data class NativeLibraryTrimAppearance(
    val sideInsetDp: Float = 14f,
    val waveformHeightDp: Float = 128f,
    val controlGapDp: Float = 2f,
    val headingGlyphDp: Float = 17f,
    val headingGlyphGapDp: Float = 7f,
    val headingBottomGapDp: Float = 5f,
) {
    init {
        require(listOf(sideInsetDp, waveformHeightDp, controlGapDp, headingGlyphDp, headingGlyphGapDp, headingBottomGapDp)
            .all { it.isFinite() && it >= 0f })
        require(waveformHeightDp > 0f && headingGlyphDp > 0f)
    }

    fun metrics(density: Float, headingHeightPx: Int) = intArrayOf((sideInsetDp * density).roundToInt(),
        (waveformHeightDp * density).roundToInt().coerceAtLeast(1), (controlGapDp * density).roundToInt(),
        headingHeightPx, (headingBottomGapDp * density).roundToInt())
}

/** A native text slot can become an ordinary heading again without being detached. */
internal class NativeLibraryTrimHeading {
    private var view: TextView? = null
    private var glyph: Drawable? = null
    private var priorGap = 0
    var measuredHeight = -1
        private set

    fun place(content: FrameLayout, items: List<NativeItem>, geometry: IntArray,
              appearance: NativeLibraryTrimAppearance, dark: Boolean, rtl: Boolean,
              catalog: NativeLibraryWindow? = null, presentAgain: (() -> IntArray)? = null): IntArray {
        val index = items.indexOfFirst { it.kind == "heading" && it.id.endsWith(".trim-heading") }
        val id = items.getOrNull(index)?.id
        val title = id?.let { content.findViewWithTag<TextView>(it) }
        if (title == null) {
            bind(null, appearance, dark)
            return geometry
        }
        var at = 1
        while (at + 4 < geometry.size && geometry[at] >= 0 && geometry[at] != index) at += 5
        if (at + 4 >= geometry.size || geometry[at] != index) return geometry
        val left = geometry[at + 1]
        val top = geometry[at + 2]
        val right = geometry[at + 3]
        val height = geometry[at + 4] - top
        val width = (right - left).coerceAtLeast(0)
        bind(title, appearance, dark, width)
        val interval = content.findViewWithTag<TextView>("$id.interval") ?: return geometry
        val stamp = items.getOrNull(index + 1)
        val wave = items.getOrNull(index + 2)
        val refit = catalog?.itemRows?.let { rows ->
            val slot = rows[items[index].id] ?: return@let null
            presentAgain.takeIf { stamp != null && stamp.kind == "text" && stamp.id == "$id.interval" &&
                wave != null && wave.kind == "library-range" && rows[stamp.id] == slot && rows[wave.id] == slot }
        }
        val heightSpec = if (refit != null) View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            else View.MeasureSpec.makeMeasureSpec(height.coerceAtLeast(0), View.MeasureSpec.AT_MOST)
        fun measure(child: TextView, available: Int) {
            child.measure(View.MeasureSpec.makeMeasureSpec(available, View.MeasureSpec.AT_MOST), heightSpec)
        }
        // The compound start mark and its gap consume title width before the timestamp.
        measure(title, width)
        measure(interval, (width - title.measuredWidth).coerceAtLeast(0))
        measuredHeight = maxOf(glyph?.bounds?.height() ?: 0, title.measuredHeight, interval.measuredHeight)
        if (refit != null && measuredHeight != height) {
            // The second packet lays out the entire row and its successors. Bind the final mounted children.
            return place(content, items, refit(), appearance, dark, rtl)
        }
        fun position(child: TextView, atRight: Boolean) {
            val w = child.measuredWidth
            val h = child.measuredHeight
            val x = if (atRight) right - w else left
            val y = top + (height - h + 1) / 2
            val p = child.layoutParams as FrameLayout.LayoutParams
            if (p.width != w || p.height != h || p.leftMargin != x || p.topMargin != y) {
                p.width = w
                p.height = h
                p.leftMargin = x
                p.topMargin = y
                child.layoutParams = p
            }
        }
        position(title, rtl)
        position(interval, !rtl)
        return geometry
    }

    fun bind(heading: TextView?, appearance: NativeLibraryTrimAppearance, dark: Boolean, width: Int = Int.MAX_VALUE) {
        if (heading !== view) {
            view?.let { old ->
                val icons = old.compoundDrawablesRelative
                if (icons[0] === glyph) {
                    old.setCompoundDrawablesRelative(null, icons[1], icons[2], icons[3])
                    old.compoundDrawablePadding = priorGap
                }
            }
            measuredHeight = -1
            view = heading
            glyph = heading?.context?.getDrawable(R.drawable.reverb_icon_content_cut)?.mutate()
            priorGap = heading?.compoundDrawablePadding ?: 0
        }
        val art = glyph ?: return
        val title = requireNotNull(heading)
        val density = title.resources.displayMetrics.density
        val size = (appearance.headingGlyphDp * density).roundToInt().coerceAtLeast(1)
        art.setBounds(0, 0, minOf(width, size), size)
        art.setTint(NativeSurfaceMaterial.color(title.context, dark, NativeSurfaceMaterial.FILLED_FILL))
        title.compoundDrawablePadding = (appearance.headingGlyphGapDp * density).roundToInt()
        val icons = title.compoundDrawablesRelative
        title.setCompoundDrawablesRelative(art, icons[1], icons[2], icons[3])
    }
}
