package app.smallthingz.reverb.nativeui

import smallthingz.ui.reverb.ReverbLibraryLayout
import smallthingz.ui.reverb.ReverbSelectionToolbar
import smallthingz.ui.components.NativeToolbarActionTone
import android.content.Context
import android.os.Build
import android.view.View
import android.view.ViewGroup
import app.smallthingz.reverb.R

internal class LibraryToolbarActions(
    back: () -> Unit,
    brand: () -> Unit,
    incidents: () -> Unit,
    settings: () -> Unit,
    val clearSelection: () -> Unit,
    val shareSelection: () -> Unit,
    val deleteSelection: () -> Unit,
) {
    val normal = ReverbAppTopBarActions(brand, incidents, settings, back)
}

/**
 * FilesScreen's compact top bar only. No status-bar padding, route ownership, selection state,
 * predictive-back registration or Home changes. Host supplies the released predictive frame.
 */
internal class ReverbLibraryToolbarView(
    context: Context,
    initialEnvironment: ReverbViewEnvironment,
    private val nativeInputRoot: View,
) : ViewGroup(context) {
    private var environment = initialEnvironment
    private lateinit var model: LibraryChrome
    private var progress = 0f
    private var direction = 1f
    private var actions: LibraryToolbarActions? = null
    private var normal: ReverbAppTopBarView? = null
    private var selection: ReverbSelectionToolbar? = null
    private var buttons: Array<ReverbTopBarIconAction>? = null
    private var leftInset = 0
    private var rightInset = 0
    val contentHeightPx: Int get() = ReverbLibraryLayout.headerHeightPx(environment.textDensity.density)

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        clipChildren = false
        clipToPadding = false
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
    }

    /** Report actual child identity changes, including predictive-Back-only updates. */
    fun bind(value: LibraryChrome, callbacks: LibraryToolbarActions): Boolean {
        val previousNormal = normal
        val previousSelection = selection
        model = value
        actions = callbacks
        val selected = value.selected
        val showNormal = value.normal(progress > 0f)
        if (showNormal && normal == null) {
            normal = ReverbAppTopBarView(context, environment, nativeInputRoot).also { addView(it, 0) }
        } else if (!showNormal) {
            normal?.let(::removeView)
            normal = null
        }
        if (selected && selection == null) {
            val slots = Array(3) { createButton(value.slot(it)) }
            buttons = slots
            selection = ReverbSelectionToolbar(context, environment.theme, slots[0],
                listOf(slots[1], slots[2])).also(::addView)
        } else if (!selected) {
            selection?.let(::removeView)
            selection = null
            buttons = null
        }
        normal?.setActionInsets(leftInset, rightInset)
        normal?.bind(environment, value.incidents, callbacks.normal, applyStatusBarPadding = false)
        selection?.setActionInsets(leftInset, rightInset)
        selection?.let { bindSelection(it, value, callbacks) }
        applyMotion()
        requestLayout()
        return normal !== previousNormal || selection !== previousSelection
    }

    fun setActionInsets(left: Int, right: Int) {
        leftInset = left
        rightInset = right
        normal?.setActionInsets(left, right)
        selection?.setActionInsets(left, right)
    }

    fun setEnvironment(value: ReverbViewEnvironment) {
        environment = value
        actions?.let { bind(model, it) }
        requestLayout()
    }

    /** Only crossing Rust's visibility boundary changes leases or needs a new layout. */
    fun preview(active: Boolean, fraction: Float, edge: Float): Boolean {
        progress = if (active) fraction.coerceIn(0f, 1f) else 0f
        direction = edge
        val callbacks = actions ?: return false
        if (model.normal(progress > 0f) != (normal != null)) return bind(model, callbacks)
        applyMotion()
        return false
    }

    private fun applyMotion() { selection?.previewSelectionBack(progress, direction) }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = contentHeightPx
        ReverbLibraryLayout.measureToolbar(this, width, height)
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(height, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        ReverbLibraryLayout.layoutToolbar(this)
        applyMotion()
    }

    /** All three slots keep their identity until the selection bar leaves the tree. */
    private fun createButton(slot: Int): ReverbTopBarIconAction {
        fun button(icon: ReverbIcon, label: Int) = ReverbTopBarIconAction(
            context, environment, nativeInputRoot, icon, label, true, sharedSurface = slot and 16 != 0)
        return when (slot and 3) {
            1 -> button(ReverbIcon.Close, R.string.clear_selection)
            2 -> button(ReverbIcon.Share, R.string.share_recording)
            3 -> button(ReverbIcon.Delete, R.string.delete_recording)
            else -> error("Invalid selection button")
        }
    }

    private fun bindSelection(bar: ReverbSelectionToolbar, model: LibraryChrome, actions: LibraryToolbarActions) {
        bar.bindSelectionToolbar(environment.theme,
            resources.getQuantityString(R.plurals.recordings_selected, model.count, model.count))
        val slots = checkNotNull(buttons)
        for (index in slots.indices) {
            val slot = model.slot(index)
            val action = when (slot and 3) {
                1 -> actions.clearSelection
                2 -> actions.shareSelection
                3 -> actions.deleteSelection
                else -> error("Invalid selection button")
            }
            val tone = if (slot and 8 != 0) NativeToolbarActionTone.DESTRUCTIVE else NativeToolbarActionTone.NEUTRAL
            slots[index].bind(environment, slot and 4 != 0, tone, action)
        }
    }
}
