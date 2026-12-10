package app.smallthingz.reverb

import android.content.Context
import android.content.res.Configuration
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import kotlin.math.roundToInt

/** One live Settings slider. Onboarding owns its own physical view in each pager body. */
internal class NativeSettingsCompressionSlot(private val dispatch: (String, String) -> Unit) {
    private var clip: NativeCompressionClip? = null
    private var slider: NativeCompressionSlider? = null
    private var published: NativeItem? = null
    private var action: ((String) -> Unit)? = null
    private val readOnly: (String) -> Unit = {}
    private var interactive = false
    private var suppressed = false
    private var dark = false
    val mounted get() = slider != null

    fun retain(item: NativeItem?, covered: Boolean, reversing: Boolean = false) {
        val old = published ?: return
        if (item == null) {
            close()
            return
        }
        val replaced = old.id != item.id || old.editorRestoreKey != item.editorRestoreKey
        if (replaced && !reversing) {
            close()
            return
        }
        if (replaced || !item.enabled || covered) {
            action = null
            if (replaced || covered) interactive = false
            published = item
            applyBinding()
        }
    }

    fun suppress(value: Boolean) {
        if (suppressed == value) return
        suppressed = value
        applyBinding()
    }

    fun place(layer: FrameLayout, item: NativeItem, geometry: IntArray, at: Int, dark: Boolean, admitted: Boolean, alpha: Float) {
        retain(item, !admitted)
        val wrapper = clip ?: NativeCompressionClip(layer.context).also { clip = it }
        val face = slider ?: NativeCompressionSlider(layer.context).also {
            slider = it
            wrapper.addView(it, FrameLayout.LayoutParams(-1, -2))
        }
        wrapper.alpha = alpha
        face.tag = item.id
        val left = geometry[at + 1]
        val top = geometry[at + 2]
        val width = geometry[at + 3] - left
        val height = geometry[at + 4] - top
        val old = wrapper.layoutParams as? FrameLayout.LayoutParams
        if (old == null || old.leftMargin != left || old.topMargin != top || old.width != width || old.height != height) {
            val params = FrameLayout.LayoutParams(width, height, Gravity.LEFT or Gravity.TOP).apply {
                leftMargin = left
                topMargin = top
            }
            if (wrapper.parent == null) layer.addView(wrapper, params) else wrapper.layoutParams = params
        }
        published = item
        interactive = admitted && width > 0 && height > 0
        this.dark = dark
        applyBinding()
    }

    private fun applyBinding() {
        val face = slider ?: return
        val item = published ?: return
        val admitted = interactive && !suppressed && item.enabled
        if (!admitted) {
            action = null
            face.cancelGesture()
        } else if (action == null) {
            action = object : (String) -> Unit {
                override fun invoke(value: String) {
                    if (action === this && slider === face) dispatch(item.id, value)
                }
            }
        }
        val callback = if (interactive && !suppressed && !item.enabled) readOnly else action
        face.bind(item, dark, callback)
    }

    fun close() {
        published = null
        action = null
        interactive = false
        slider?.let { face ->
            slider = null
            face.close()
            clip?.removeView(face)
        }
        clip?.let { (it.parent as? FrameLayout)?.removeView(it) }
        clip = null
    }
}

/** Both scenes use the same group gutter. Measure the localized endpoint row in the real composite. */
internal class NativeCompressionBandMeasure {
    private var config: Configuration? = null
    private var measuredWidth = -1
    private var direction = -1
    private var dark = false
    private var height = 0

    fun height(context: Context, items: List<NativeItem>, width: Int, layoutDirection: Int, dark: Boolean): Int {
        val item = items.firstOrNull { it.kind == "compression-slider" } ?: return 0
        val resources = context.resources
        val gutter = (16f * resources.displayMetrics.density).roundToInt().coerceAtMost(width / 8)
        val groupWidth = width - 2 * gutter
        if (measuredWidth == groupWidth && direction == layoutDirection && this.dark == dark &&
            config == resources.configuration) return height
        val probe = NativeCompressionSlider(context)
        try {
            probe.layoutDirection = layoutDirection
            probe.bind(item, dark, null)
            probe.measure(View.MeasureSpec.makeMeasureSpec(groupWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            height = probe.measuredHeight
        } finally {
            probe.close()
        }
        config = Configuration(resources.configuration)
        measuredWidth = groupWidth
        direction = layoutDirection
        this.dark = dark
        return height
    }
}
