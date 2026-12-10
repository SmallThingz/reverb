package app.smallthingz.reverb.nativeui

import android.content.Context
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.Layout
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import androidx.annotation.Keep
import app.smallthingz.reverb.NativeItem
import app.smallthingz.reverb.NativeWindowActionFocus
import org.smallthingz.ui.NativeSurfaceMaterial
import kotlin.math.ceil
import kotlin.math.roundToInt

/** The screen gives each trim entry its own action IDs. Keep the same framework controls
 * while those IDs are live so a transport update cannot interrupt an accepted key press. */
@Keep
internal class NativeLibraryTrimButtons(private val dispatch: ((String, String) -> Unit)?) {
    private class Face(context: Context, val actionId: String) : Button(context) {
        private var boundListener: View.OnClickListener? = null
        private var trackingTouch = false
        private var darkStyle: Boolean? = null
        private var enabledStyle = false

        init {
            tag = actionId
            isAllCaps = false
            setSingleLine(false)
            setHorizontallyScrolling(false)
            maxLines = Int.MAX_VALUE
            ellipsize = null
            minimumWidth = 0
            minWidth = 0
            minHeight = dp(48)
            minimumHeight = dp(48)
            setPaddingRelative(dp(8), dp(4), dp(8), dp(4))
            gravity = Gravity.CENTER
        }

        fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()

        fun bind(item: NativeItem, dark: Boolean, enabled: Boolean, listener: View.OnClickListener?) {
            if (!android.text.TextUtils.equals(text, item.label)) text = item.label
            ReverbAndroidTypography.bind(this, "button")
            if (darkStyle != dark || enabledStyle != enabled) {
                darkStyle = dark
                enabledStyle = enabled
                val filled = actionId.endsWith(".save")
                val fill = if (filled) NativeSurfaceMaterial.FILLED_FILL else NativeSurfaceMaterial.NEUTRAL_FILL
                val ink = when {
                    !enabled -> NativeSurfaceMaterial.MUTED_INK
                    filled -> NativeSurfaceMaterial.FILLED_INK
                    else -> NativeSurfaceMaterial.NEUTRAL_INK
                }
                backgroundTintList = ColorStateList.valueOf(NativeSurfaceMaterial.color(context, dark, fill))
                setTextColor(NativeSurfaceMaterial.color(context, dark, ink))
            }
            if (isEnabled && !enabled) cancelActivation()
            isEnabled = enabled
            val next = if (enabled) listener else null
            if (boundListener !== next) {
                boundListener = next
                setOnClickListener(next)
            }
            isClickable = enabled && listener != null
            isFocusable = isClickable
        }

        private fun cancelActivation() {
            trackingTouch = false
            cancelPendingInputEvents()
            cancelLongPress()
            isPressed = false
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) trackingTouch = isEnabled && isClickable
            if (!trackingTouch) return false
            val handled = super.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) trackingTouch = false
            return handled
        }

        override fun performClick(): Boolean =
            isEnabled && isClickable && isAttachedToWindow && isShown && super.performClick()

        override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
            if (action == AccessibilityNodeInfo.ACTION_CLICK && (!isEnabled || !isClickable || !isAttachedToWindow)) return false
            return super.performAccessibilityAction(action, arguments)
        }

        fun revokeInput() {
            cancelActivation()
            boundListener = null
            setOnClickListener(null)
            isClickable = false
            isFocusable = false
        }

        fun retire() {
            revokeInput()
            isEnabled = false
            (parent as? FrameLayout)?.removeView(this)
        }
    }

    private var cancel: Face? = null
    private var save: Face? = null
    private val keys = NativeWindowActionFocus()
    private val click = View.OnClickListener { view ->
        val current = if (view === cancel) cancel else if (view === save) save else null
        if (current != null && current.isEnabled) dispatch?.invoke(current.actionId, "")
    }

    fun prepare(layer: FrameLayout, items: List<NativeItem>, dark: Boolean, available: Boolean) {
        var cancelItem: NativeItem? = null
        var saveItem: NativeItem? = null
        for (item in items) {
            if (item.kind != KIND) continue
            when {
                item.id.endsWith(".cancel") -> cancelItem = item
                item.id.endsWith(".save") -> saveItem = item
            }
            if (saveItem != null && cancelItem != null) break
        }
        if (cancelItem == null || saveItem == null) {
            clear()
            return
        }
        if (cancel?.actionId != cancelItem.id || save?.actionId != saveItem.id || cancel?.parent !== layer) {
            clear()
            fun add(id: String) = Face(layer.context, id).also { layer.addView(it, FrameLayout.LayoutParams(0, 0)) }
            cancel = add(cancelItem.id)
            save = add(saveItem.id)
        }
        keys.begin(layer.findFocus())
        fun bind(face: Face, item: NativeItem) {
            face.bind(item, dark, available && item.enabled, click.takeIf { dispatch != null })
            if (dispatch != null) keys.bind(face, "library", item.id)
        }
        bind(checkNotNull(cancel), cancelItem)
        bind(checkNotNull(save), saveItem)
        keys.end()
    }

    fun place(items: List<NativeItem>, geometry: IntArray) {
        if (cancel == null) return
        var at = 1
        while (at < geometry.size && geometry[at] >= 0) {
            val item = items[geometry[at]]
            val face = when (item.id) {
                cancel?.actionId -> cancel
                save?.actionId -> save
                else -> null
            }
            if (face != null) {
                val left = geometry[at + 1]
                val top = geometry[at + 2]
                val width = geometry[at + 3] - left
                val height = geometry[at + 4] - top
                val old = face.layoutParams as FrameLayout.LayoutParams
                if (old.leftMargin != left || old.topMargin != top || old.width != width || old.height != height) {
                    face.layoutParams = FrameLayout.LayoutParams(width, height, Gravity.TOP or Gravity.LEFT).apply {
                        leftMargin = left
                        topMargin = top
                    }
                }
            }
            at += 5
        }
    }

    fun cover() {
        keys.clear()
        cancel?.revokeInput()
        save?.revokeInput()
    }

    fun clear() {
        if (cancel == null && save == null) return
        keys.clear()
        cancel?.retire()
        save?.retire()
        cancel = null
        save = null
    }

    companion object {
        private const val KIND = "library-trim-button"

        /** Signed high word is Cancel's height (negative when stacked). Low word is Save's. */
        @JvmStatic fun measureParts(layer: FrameLayout, width: Int): Long {
            var cancel: Face? = null
            var save: Face? = null
            for (i in 0 until layer.childCount) {
                val face = layer.getChildAt(i) as? Face ?: continue
                if (face.actionId.endsWith(".cancel")) cancel = face else save = face
            }
            val leading = checkNotNull(cancel)
            val trailing = checkNotNull(save)
            val available = width.coerceAtLeast(0)
            val pair = (available - leading.dp(6)).coerceAtLeast(0)
            val half = pair / 2
            fun minimum(face: Face) = maxOf(face.dp(48), face.compoundPaddingLeft + face.compoundPaddingRight +
                ceil(Layout.getDesiredWidth(face.text, face.paint).toDouble()).toInt())
            val stacked = minimum(leading) > half || minimum(trailing) > pair - half
            fun height(face: Face, targetWidth: Int): Int {
                face.measure(View.MeasureSpec.makeMeasureSpec(targetWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                return face.measuredHeight.coerceAtLeast(1)
            }
            val first = height(leading, if (stacked) available else half)
            val second = height(trailing, if (stacked) available else pair - half)
            return ((if (stacked) -first else first).toLong() shl 32) or second.toLong()
        }
    }
}
