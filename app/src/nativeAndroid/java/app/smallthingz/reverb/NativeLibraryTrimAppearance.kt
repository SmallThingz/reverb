package app.smallthingz.reverb

import android.graphics.drawable.Drawable
import android.widget.TextView
import kotlin.math.roundToInt
import org.smallthingz.ui.NativeSurfaceMaterial

internal data class NativeLibraryTrimAppearance(
    val sideInsetDp: Float = 14f,
    val waveformHeightDp: Float = 128f,
    val controlGapDp: Float = 2f,
    val headingGlyphDp: Float = 17f,
    val headingGlyphGapDp: Float = 7f,
) {
    init {
        require(listOf(sideInsetDp, waveformHeightDp, controlGapDp, headingGlyphDp, headingGlyphGapDp)
            .all { it.isFinite() && it >= 0f })
        require(waveformHeightDp > 0f && headingGlyphDp > 0f)
    }

    fun metrics(density: Float) = intArrayOf((sideInsetDp * density).roundToInt(),
        (waveformHeightDp * density).roundToInt().coerceAtLeast(1), (controlGapDp * density).roundToInt())
}

/** A native text slot can become an ordinary heading again without being detached. */
internal class NativeLibraryTrimHeading {
    private var view: TextView? = null
    private var glyph: Drawable? = null
    private var priorGap = 0

    fun bind(heading: TextView?, appearance: NativeLibraryTrimAppearance, dark: Boolean) {
        if (heading !== view) {
            view?.let { old ->
                val icons = old.compoundDrawablesRelative
                if (icons[0] === glyph) {
                    old.setCompoundDrawablesRelative(null, icons[1], icons[2], icons[3])
                    old.compoundDrawablePadding = priorGap
                }
            }
            view = heading
            glyph = heading?.context?.getDrawable(R.drawable.reverb_icon_content_cut)?.mutate()
            priorGap = heading?.compoundDrawablePadding ?: 0
        }
        val art = glyph ?: return
        val title = requireNotNull(heading)
        val density = title.resources.displayMetrics.density
        val size = (appearance.headingGlyphDp * density).roundToInt().coerceAtLeast(1)
        art.setBounds(0, 0, size, size)
        art.setTint(NativeSurfaceMaterial.color(title.context, dark, NativeSurfaceMaterial.FILLED_FILL))
        title.compoundDrawablePadding = (appearance.headingGlyphGapDp * density).roundToInt()
        val icons = title.compoundDrawablesRelative
        title.setCompoundDrawablesRelative(art, icons[1], icons[2], icons[3])
    }
}
