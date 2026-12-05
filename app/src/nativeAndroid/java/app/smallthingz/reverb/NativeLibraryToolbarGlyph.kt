package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.LibraryToolbarMotion
import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.core.graphics.ColorUtils

/** During Home/Library composition the page pictures carry their normal surfaces, while one
 * stationary toolbar slot paints the changing glyph. Buttons retain all input and semantics. */
internal class NativeLibraryToolbarGlyph(context: Context) {
    private data class Face(val bounds: Rect, val ink: Int, val rtl: Boolean)
    private val path by lazy { NativeBackIncidentPath(context) }
    private val closeMotion = LibraryToolbarMotion()
    private var home: Face? = null
    private var back: Face? = null
    private var selection = false
    private var progress = 0f
    private var heldArt: Drawable? = null
    private var heldAlpha = 255

    fun navigation(from: String, to: String) {
        closeMotion.navigation(from == "library", to == "library")
    }

    fun predictiveBack() = closeMotion.predictiveBack()

    fun sample(pose: Float, preview: Boolean, terminal: Boolean) {
        // The navigation stack stays on Library until a committed Back reaches zero.
        // Its visual close starts at acceptance and retires at that same terminal frame.
        progress = closeMotion.sample(pose, preview, terminal)
    }

    fun releaseArt() {
        heldArt?.alpha = heldAlpha
        heldArt = null
    }

    fun clearFaces() {
        home = null
        back = null
        selection = false
    }

    fun clear() {
        releaseArt()
        clearFaces()
        closeMotion.clear()
        progress = 0f
    }

    /** Detached preview vectors die with the preview. Only a mounted live vector needs restoring. */
    fun separate(root: ViewGroup, homePage: Boolean, detached: Boolean = false) {
        val id = if (homePage) "nav:incidents" else "nav:back"
        val button = root.findViewWithTag<View>(id) as? Button
        val art = button?.let { reverbButtonPresentation.motionArt(it, homePage) }
        val drawable = art?.drawable
        val ink = if (button != null && art != null) art.ink(button) else 0
        if (!detached && heldArt !== drawable) releaseArt()
        if (!homePage) selection = button == null && root.findViewWithTag<View>("library.selection.clear") != null
        if (button == null || art == null || drawable == null || button.width <= 0 || button.height <= 0) return
        val rect = Rect(0, 0, button.width, button.height)
        root.offsetDescendantRectToMyCoords(button, rect)
        // LayerDrawable centers a fixed-size vector using integer Gravity.CENTER in both directions.
        val size = art.size
        val x = rect.left + (rect.width() - size) / 2
        val y = rect.top + (rect.height() - size) / 2
        val face = Face(Rect(x, y, x + size, y + size), ink, button.layoutDirection == View.LAYOUT_DIRECTION_RTL)
        if (homePage) home = face else back = face
        if (!detached && heldArt !== drawable) {
            heldArt = drawable
            heldAlpha = drawable.alpha
        }
        if (drawable.alpha != 0) drawable.alpha = 0
    }

    fun draw(canvas: Canvas, pose: Float, preview: Boolean) {
        // On an ordinary empty Home boundary the live Home action is already authoritative.
        val atHome = pose == 0f && !preview
        if (selection && !atHome) return
        val anchor = (if (atHome) home else home ?: back) ?: return
        val amount = if (atHome) 1f else progress
        val from = back?.ink ?: anchor.ink
        val to = home?.ink ?: from
        path.draw(canvas, anchor.bounds, amount, ColorUtils.blendARGB(from, to, amount), anchor.rtl)
    }
}
