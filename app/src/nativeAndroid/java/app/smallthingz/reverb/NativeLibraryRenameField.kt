package app.smallthingz.reverb

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.annotation.Keep
import androidx.core.widget.doAfterTextChanged
import org.smallthingz.ui.NativeReaderPalette
import kotlin.math.roundToInt

private fun View.dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
private fun View.sp(value: Int) =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value.toFloat(), resources.displayMetrics).roundToInt()

private class RenameEditor(context: Context) : EditText(context) {
    private val options = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_FORCE_ASCII or EditorInfo.IME_FLAG_NO_FULLSCREEN

    init {
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        imeOptions = options
        // Set these after single-line/input-type configuration: preserve the raw draft.
        transformationMethod = null
        filters = emptyArray()
        includeFontPadding = false
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? =
        super.onCreateInputConnection(outAttrs)?.also {
            // TextView can add NEXT/PREVIOUS according to other focusable controls.
            outAttrs.imeOptions = options
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Round the aggregate padding once, independently of the two painted edges.
        val height = resolveSize(maxOf(minimumHeight, lineHeight + dp(32)), heightMeasureSpec)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
    }
}

/** One retained Android field. The catalog consumes the measured outline and support as
 * separate rectangles so reveal and the next recording use the same pixels as layout. */
@Keep
internal class NativeLibraryRenameField private constructor(
    context: Context, item: NativeItem,
) : ViewGroup(context) {
    private val actionId = item.id
    private val restoreKey = item.editorRestoreKey
    private val editor = RenameEditor(context)
    private val support = TextView(context)
    private var dispatch: ((String, String) -> Unit)? = null
    private var boundDark: Boolean? = null
    private var invalid: Boolean? = null
    private var typography: Pair<Float, Float>? = null

    init {
        tag = groupTag
        editor.tag = actionId
        addView(editor)
        addView(support)
        support.includeFontPadding = false
        support.gravity = Gravity.CENTER_VERTICAL or Gravity.START
        support.tag = actionId.removeSuffix(".name-edit") + ".name-error"
        editor.doAfterTextChanged { if (editor.isEnabled) dispatch?.invoke(actionId, it.toString()) }
        editor.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE || !editor.isEnabled || dispatch == null) false
            else {
                dispatch?.invoke(actionId.removeSuffix(".name-edit") + ".save", "")
                true
            }
        }
    }

    private fun bind(item: NativeItem, message: String?, dark: Boolean, send: ((String, String) -> Unit)?) {
        dispatch = null
        val config = resources.displayMetrics.density to resources.configuration.fontScale
        val resized = typography != config
        if (resized) {
            typography = config
            editor.textSize = 16f
            editor.setLineHeight(sp(24))
            editor.minimumHeight = dp(56)
            support.textSize = 14f
            support.setLineHeight(sp(20))
            support.setPaddingRelative(dp(16), 0, dp(16), 0)
        }
        val hasError = message != null
        if (boundDark != dark || resized || invalid != hasError) {
            boundDark = dark
            invalid = hasError
            val palette = NativeReaderPalette.resolve(context, dark)
            val colors = context.obtainStyledAttributes(intArrayOf(android.R.attr.colorError, android.R.attr.textColorHighlight))
            val errorInk = try {
                editor.highlightColor = colors.getColor(1, editor.highlightColor)
                colors.getColor(0, palette.onSurface)
            } finally { colors.recycle() }
            editor.setTextColor(palette.onSurface)
            editor.setHintTextColor(palette.onSurfaceVariant)
            support.setTextColor(errorInk)
            fun edge(color: Int, thickness: Int) = GradientDrawable().apply {
                cornerRadius = dp(4).toFloat()
                setColor(Color.TRANSPARENT)
                setStroke(dp(thickness).coerceAtLeast(1), color)
            }
            editor.backgroundTintList = null
            editor.background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), edge(if (hasError) errorInk else palette.primary, 2))
                addState(intArrayOf(), edge(if (hasError) errorInk else palette.onSurfaceVariant, 1))
            }
            val inset = dp(16)
            editor.setPaddingRelative(inset, inset, inset, inset)
        }
        editor.isEnabled = item.enabled
        editor.hint = item.label
        if (editor.text.toString() != item.value) {
            val oldSelection = editor.selectionEnd
            editor.setText(item.value)
            editor.setSelection(if (oldSelection < 0) editor.length() else oldSelection.coerceIn(0, editor.length()))
        }
        support.visibility = if (hasError) VISIBLE else GONE
        if (support.text != message.orEmpty()) support.text = message
        dispatch = send
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val exactWidth = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
        val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        editor.measure(exactWidth, natural)
        var height = editor.measuredHeight
        if (support.visibility == VISIBLE) {
            support.measure(exactWidth, natural)
            val messageHeight = support.lineHeight * maxOf(1, support.lineCount)
            support.measure(exactWidth, MeasureSpec.makeMeasureSpec(messageHeight, MeasureSpec.EXACTLY))
            height += support.measuredHeight
        }
        setMeasuredDimension(width, resolveSize(maxOf(minimumHeight, height), heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val messageHeight = if (support.visibility == VISIBLE) support.measuredHeight else 0
        val outline = (height - messageHeight).coerceAtLeast(0)
        editor.layout(0, 0, width, outline)
        if (support.visibility == VISIBLE) support.layout(0, outline, width, height)
    }

    fun place(items: List<NativeItem>, geometry: IntArray) {
        var offset = 1
        while (offset < geometry.size && geometry[offset] >= 0) {
            if (items[geometry[offset]].id == actionId) {
                val left = geometry[offset + 1]
                val top = geometry[offset + 2]
                val width = geometry[offset + 3] - left
                val params = layoutParams as FrameLayout.LayoutParams
                if (params.leftMargin != left || params.topMargin != top || params.width != width || params.height != measuredHeight) {
                    params.gravity = Gravity.LEFT or Gravity.TOP
                    params.leftMargin = left
                    params.topMargin = top
                    params.width = width
                    params.height = measuredHeight
                    layoutParams = params
                }
                return
            }
            offset += 5
        }
    }

    companion object {
        private val groupTag = Any()

        fun retire(layer: FrameLayout) {
            val field = layer.findViewWithTag<NativeLibraryRenameField>(groupTag) ?: return
            field.dispatch = null
            layer.removeView(field)
        }

        fun prepare(layer: FrameLayout, items: List<NativeItem>, catalog: Boolean, dark: Boolean,
                    send: ((String, String) -> Unit)?): NativeLibraryRenameField? {
            val old = layer.findViewWithTag<NativeLibraryRenameField>(groupTag)
            val item = if (catalog) items.firstOrNull { it.kind == "edit" && it.id.endsWith(".name-edit") } else null
            val retained = old?.takeIf { item != null && it.actionId == item.id && it.restoreKey == item.editorRestoreKey }
            if (old != null && retained == null) retire(layer)
            if (item == null) return null
            val field = retained ?: NativeLibraryRenameField(layer.context, item).also {
                layer.addView(it, FrameLayout.LayoutParams(0, 0))
            }
            val message = items.firstOrNull { it.kind == "text" && it.id == field.support.tag }?.label
            field.bind(item, message, dark, send)
            return field
        }

        @JvmStatic fun measureParts(layer: FrameLayout, width: Int): Long {
            val field = checkNotNull(layer.findViewWithTag<NativeLibraryRenameField>(groupTag))
            field.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
            val outline = field.editor.measuredHeight
            return (outline.toLong() shl 32) or (field.measuredHeight - outline).toLong()
        }
    }
}
