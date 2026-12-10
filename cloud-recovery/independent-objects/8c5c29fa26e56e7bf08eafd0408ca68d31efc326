package app.smallthingz.reverb.nativeui

import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.view.View.MeasureSpec
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.Keep
import app.smallthingz.reverb.R
import kotlin.math.roundToInt

/** Intrinsics for the Rust Storage row. The window's own buttons keep their actions and input. */
@Keep
internal object NativeSettingsStorage {
    private fun View.dp(n: Int) = (resources.displayMetrics.density * n).roundToInt()

    private data class MeasureKey(val path: String, val width: Int, val move: String, val inner: Int,
                                  val rtl: Boolean, val config: Configuration)

    private class Measurement(val key: MeasureKey, val sizes: IntArray, val moveInset: Int)

    @JvmStatic fun measure(host: FrameLayout, path: String, width: Int, move: String, inner: Int, rtl: Boolean): IntArray {
        val previous = host.getTag(R.id.native_settings_storage) as? Measurement
        val config = host.resources.configuration
        val key = MeasureKey(path, width, move, inner, rtl, config)
        if (previous != null && previous.key == key) return previous.sizes
        fun label(text: String, kind: String, limit: Int, mode: Int) = TextView(host.context).apply {
            layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
            this.text = text
            ReverbAndroidTypography.bind(this, kind)
            measure(MeasureSpec.makeMeasureSpec(limit, mode), MeasureSpec.UNSPECIFIED)
        }
        val pathHeight = label(path, "storage-path", width, MeasureSpec.EXACTLY).measuredHeight
        val padding = 2 * host.dp(12)
        val caption = label(move, "button", (inner - padding).coerceAtLeast(0), MeasureSpec.AT_MOST)
        val moveWidth = maxOf(host.dp(58), caption.measuredWidth + padding).coerceAtMost(inner)
        val visualHeight = maxOf(host.dp(40), caption.measuredHeight + 2 * host.dp(8))
        val touchHeight = maxOf(host.dp(48), visualHeight)
        val sizes = intArrayOf(pathHeight, moveWidth, touchHeight)
        host.setTag(R.id.native_settings_storage, Measurement(key.copy(config = Configuration(config)),
            sizes, touchHeight - visualHeight))
        return sizes
    }

    fun restorePadding(button: Button) {
        val padding = button.getTag(R.id.native_settings_storage) as? IntArray ?: return
        button.setPaddingRelative(padding[0], padding[1], padding[2], padding[3])
        button.setTag(R.id.native_settings_storage, null)
    }

    @JvmStatic fun surface(host: FrameLayout, button: Button, move: Boolean, fill: Int, ripple: Int) {
        button.setTag(R.id.native_settings_storage,
            intArrayOf(button.paddingStart, button.paddingTop, button.paddingEnd, button.paddingBottom))
        val shape = GradientDrawable().apply {
            setColor(fill)
            cornerRadius = button.dp(if (move) 12 else 14).toFloat()
        }
        val face = RippleDrawable(ColorStateList.valueOf(ripple), shape, null)
        // The released text surface is at least 40dp inside a 48dp touch target.
        val extra = if (move) (host.getTag(R.id.native_settings_storage) as Measurement).moveInset else 0
        val top = (extra / 2f).roundToInt()
        button.background = if (extra == 0) face else InsetDrawable(face, 0, top, 0, extra - top)
        val horizontal = if (move) button.dp(12) else 0
        button.setPaddingRelative(horizontal, 0, horizontal, 0)
    }
}
