package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeHomeGlyphDrawable
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.widget.Button
import androidx.annotation.Keep
import kotlin.math.min
import kotlin.math.roundToInt

/** Artwork on the renderer's original Button. Its text, action, focus and enabled state stay on that node. */
@Keep
internal object ReverbToolbarIcons {
    private val resources = mapOf(
        "incidents-alert" to R.drawable.reverb_icon_warning,
        "incidents" to R.drawable.reverb_icon_warning, "settings" to R.drawable.reverb_icon_settings,
        "library" to R.drawable.reverb_icon_format_list_bulleted, "back" to R.drawable.reverb_icon_arrow_back,
        "save" to R.drawable.reverb_icon_save, "range" to R.drawable.reverb_icon_export_range,
        "discard" to R.drawable.reverb_icon_delete, "delete" to R.drawable.reverb_icon_delete, "cancel" to R.drawable.reverb_icon_close,
        "check" to R.drawable.reverb_icon_check, "undo" to R.drawable.reverb_icon_undo,
        "share" to R.drawable.reverb_icon_share, "select" to R.drawable.reverb_icon_select_all,
        "info" to R.drawable.reverb_icon_info, "edit" to R.drawable.reverb_icon_edit,
        "trim" to R.drawable.reverb_icon_content_cut,
        "folder" to R.drawable.reverb_icon_folder, "reset" to R.drawable.reverb_icon_restart_alt,
    )

    private val captureActions = setOf("save", "range", "discard", "library")
    private val errorRoles = setOf("incidents-alert", "discard", "delete")
    private val errorAttribute = intArrayOf(android.R.attr.colorError)
    private val hiddenInk = ColorStateList.valueOf(Color.TRANSPARENT)

    private class Binding(
        val role: String, val size: Int, val leading: Boolean, val configuration: Int, val edge: Int,
        val art: Drawable, val display: Drawable, var ink: ColorStateList,
        val errorInk: ColorStateList?,
    ) {
        var brandBackground: Drawable? = null
        var tintedEnabled: Boolean? = null
    }

    /** Called immediately after native appearance binds the current ink and background. */
    @JvmStatic fun bind(button: Button, role: String?, sizeDp: Int, leading: Boolean, edgeColor: Int) {
        val previous = button.getTag(R.id.reverb_toolbar_icon_binding) as? Binding
        // The renderer usually refreshes the ink and ripple before binding. Also support rebinding
        // the same Button directly without picking up our transparent text as the glyph tint.
        val ink = if (previous != null && button.textColors === hiddenInk) previous.ink else button.textColors
        if (previous?.role == "brand" && button.background == null && role != "brand") {
            button.background = previous.brandBackground
        }
        app.smallthingz.reverb.nativeui.NativeSettingsStorage.restorePadding(button)
        if (role == null) {
            if (previous != null) {
                button.setTextColor(ink)
                button.foreground = null
                button.setCompoundDrawablesRelative(null, null, null, null)
                button.compoundDrawablePadding = 0
                button.setTag(R.id.reverb_toolbar_icon_binding, null)
            }
            return
        }
        val density = button.resources.displayMetrics.density
        val size = (density * sizeDp).roundToInt().coerceAtLeast(1)
        val configuration = button.resources.configuration.hashCode()
        val binding = if (previous != null && previous.role == role && previous.size == size &&
            previous.leading == leading && previous.configuration == configuration && previous.edge == edgeColor) previous else {
            val art = if (role == "brand") brandFace(button.context) else
                requireNotNull(button.context.getDrawable(resources.getValue(role))).mutate()
            art.setBounds(0, 0, size, size)
            val errorInk = if (!leading && role in errorRoles) {
                val attributes = button.context.obtainStyledAttributes(errorAttribute)
                try { attributes.getColorStateList(0) } finally { attributes.recycle() }
            } else null
            val display = if (leading) art else {
                val layers = if (role == "incidents" || role == "incidents-alert" || role == "settings") {
                    val edge = GradientDrawable().apply {
                        cornerRadius = 15f * density
                        setColor(Color.TRANSPARENT)
                        val stroke = if (role == "incidents-alert") (errorInk ?: ink).withAlpha(140)
                                     else ColorStateList.valueOf(edgeColor)
                        setStroke(density.roundToInt().coerceAtLeast(1), stroke)
                    }
                    arrayOf<Drawable>(edge, art)
                } else arrayOf(art)
                val display = if (role == "save" || role == "range" || role == "discard")
                    NativeHomeGlyphDrawable(layers, density, button.resources.displayMetrics.densityDpi)
                else LayerDrawable(layers)
                display.apply {
                    setLayerGravity(layers.lastIndex, Gravity.CENTER)
                    setLayerSize(layers.lastIndex, size, size)
                }
            }
            Binding(role, size, leading, configuration, edgeColor, art, display, ink, errorInk).also {
                button.setTag(R.id.reverb_toolbar_icon_binding, it)
            }
        }
        if (role != "brand" && (binding.ink !== ink || binding.tintedEnabled != button.isEnabled)) {
            val glyphInk = when {
                !button.isEnabled && !leading && role in captureActions -> ink.withAlpha(71) // 28%
                !button.isEnabled && binding.errorInk != null -> binding.errorInk.withAlpha(97) // 38%
                else -> binding.errorInk ?: ink
            }
            binding.art.setTintList(glyphInk)
            binding.tintedEnabled = button.isEnabled
        }
        binding.ink = ink
        if (leading) {
            button.setTextColor(ink)
            button.foreground = null
            button.compoundDrawablePadding = (density * 8).roundToInt()
            button.setCompoundDrawablesRelative(binding.art, null, null, null)
        } else {
            button.setCompoundDrawablesRelative(null, null, null, null)
            button.foregroundGravity = Gravity.FILL
            button.foreground = binding.display
            // Retain text for Android accessibility while the foreground supplies the visible glyph.
            button.setTextColor(hiddenInk)
            if (role == "brand") {
                // The circular plate fills this Home slot. A rectangular button fill would show at its corners.
                binding.brandBackground = button.background ?: previous?.brandBackground
                button.background = null
            }
        }
    }

    /** The actual themed vector, size and ink of a mounted Home/Library toolbar action. */
    internal fun motionArt(button: Button, home: Boolean): NativeToolbarGlyphArt? {
        val binding = button.getTag(R.id.reverb_toolbar_icon_binding) as? Binding ?: return null
        if (if (home) binding.role != "incidents" && binding.role != "incidents-alert" else binding.role != "back") return null
        val colors = binding.errorInk ?: binding.ink
        return NativeToolbarGlyphArt(binding.art, binding.size,
            colors.getColorForState(button.drawableState, colors.defaultColor))
    }

    private fun brandFace(context: Context): Drawable {
        val plate = requireNotNull(context.getDrawable(R.drawable.reverb_brand_plate))
        val mark = requireNotNull(context.getDrawable(R.drawable.ic_launcher_foreground))
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = context.resources.displayMetrics.density
            color = context.getColor(R.color.reverb_brand_outline)
        }
        val face = object : Drawable() {
            val circle = Path()
            override fun draw(canvas: Canvas) {
                val radius = min(bounds.width(), bounds.height()) / 2f
                if (radius <= 0) return
                val cx = bounds.exactCenterX()
                val cy = bounds.exactCenterY()
                circle.rewind()
                circle.addCircle(cx, cy, radius, Path.Direction.CW)
                val state = canvas.save()
                canvas.clipPath(circle)
                plate.bounds = bounds
                mark.bounds = bounds
                plate.draw(canvas)
                mark.draw(canvas)
                canvas.restoreToCount(state)
                canvas.drawCircle(cx, cy, (radius - ring.strokeWidth / 2f).coerceAtLeast(0f), ring)
            }
            override fun setAlpha(alpha: Int) { plate.alpha = alpha; mark.alpha = alpha; ring.alpha = alpha }
            override fun setColorFilter(filter: ColorFilter?) { plate.colorFilter = filter; mark.colorFilter = filter }
            @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
        val mask = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
        return RippleDrawable(ColorStateList.valueOf(0x33ffffff), face, mask)
    }
}
