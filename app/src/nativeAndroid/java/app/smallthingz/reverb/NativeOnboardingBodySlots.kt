package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ClearanceDial
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout

/** A retained control paints the supplied item even when its page has no input authority. */
internal interface NativeOnboardingBodySlot : AutoCloseable {
    val view: View
    fun bind(item: NativeItem, dark: Boolean, dispatch: ((String) -> Unit)?)
    fun cancelGesture()
    override fun close()
}

private class OnboardingClearanceSlot(context: Context) : NativeOnboardingBodySlot {
    override val view = ClearanceDial(context, clearanceDialResources)
    override fun bind(item: NativeItem, dark: Boolean, dispatch: ((String) -> Unit)?) {
        view.bind(item, dark, dispatch?.let { accept -> { value -> accept(value.toString()) } })
    }
    override fun cancelGesture() = view.cancelGesture()
    override fun close() = view.close()
}

private fun createSlot(context: Context, kind: String): NativeOnboardingBodySlot? =
    if (kind == "settings-clearance") OnboardingClearanceSlot(context)
    else nativeOnboardingCalibrationSlot(context, kind) ?: nativeOnboardingCompressionSlot(context, kind)

internal class NativeOnboardingBodySlots(
    private val layer: FrameLayout,
    private val dark: Boolean,
    private val ownsInput: () -> Boolean,
    private val action: (String, String) -> Unit,
) {
    private class Mounted(val slot: NativeOnboardingBodySlot, var item: NativeItem) {
        val clip = if (item.kind == "compression-slider") NativeCompressionClip(slot.view.context).apply {
            addView(slot.view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        } else null
        val root: View get() = clip ?: slot.view
        fun mountedIn(layer: FrameLayout) =
            root.parent === layer && (clip == null || slot.view.parent === clip)

        var placed = false
        var hasBounds = false
        var bound: NativeItem? = null
        var activePage = false
        var fitSession: Any? = null
        var token: Any? = null

        fun retire(layer: FrameLayout) {
            token = null
            slot.cancelGesture()
            slot.close()
            layer.removeView(root)
            clip?.removeView(slot.view)
        }
    }

    private val mounted = mutableMapOf<String, Mounted>()
    // One physical FLAC face can reverse before its old height/fade finishes. Each
    // published ID still has an independent input lifetime.
    private fun key(item: NativeItem) = if (item.kind == "compression-slider") item.kind else item.id

    /** Revoke removed or superseded items even before the next paint/layout. */
    fun retain(page: NativePage) {
        val iterator = mounted.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val next = page.items.firstOrNull { it.kind == entry.item.kind && key(it) == key(entry.item) }
            if (next == null) {
                iterator.remove()
                entry.retire(layer)
            } else {
                entry.item = next
            }
        }
    }

    fun place(page: NativePage, geometry: IntArray, compressionAlpha: Float) {
        mounted.values.forEach { it.placed = false }
        for (at in 1 until geometry.size - 4 step 5) {
            val item = page.items.getOrNull(geometry[at]) ?: continue
            val left = geometry[at + 1]
            val top = geometry[at + 2]
            val width = geometry[at + 3] - left
            val height = geometry[at + 4] - top
            if (width <= 0 || height < 0 || height == 0 && item.kind != "compression-slider") continue
            val key = key(item)
            var entry = mounted[key]
            if (entry == null) {
                val slot = createSlot(layer.context, item.kind) ?: continue
                slot.view.tag = item.id
                entry = Mounted(slot, item)
                mounted[key] = entry
            }
            entry.placed = true
            entry.hasBounds = height > 0
            entry.clip?.alpha = compressionAlpha
            val view = entry.root
            val gravity = Gravity.LEFT or Gravity.TOP
            val params = view.layoutParams as? FrameLayout.LayoutParams
            if (view.parent == null || params == null || params.width != width || params.height != height ||
                params.gravity != gravity || params.leftMargin != left || params.topMargin != top) {
                val next = FrameLayout.LayoutParams(width, height, gravity)
                next.leftMargin = left
                next.topMargin = top
                if (view.parent == null) layer.addView(view, next) else view.layoutParams = next
            }
        }
        val iterator = mounted.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (!entry.placed) {
                iterator.remove()
                entry.retire(layer)
            }
        }
    }

    fun bindInput(fitSession: Any?, compressionVisible: Boolean, attached: Boolean = true,
                  settledReadOnly: Boolean = false) {
        if (mounted.isEmpty()) return
        val pageActive = attached && ownsInput()
        for (entry in mounted.values) {
            val item = entry.item
            val active = if (entry.clip == null) pageActive else compressionVisible && entry.hasBounds &&
                (pageActive || attached && settledReadOnly && !item.enabled)
            val session = fitSession.takeIf { item.kind == "settings-clearance" }
            val previous = entry.bound
            if (previous == item && entry.activePage == active && entry.fitSession === session) continue
            val token = if (active) Any() else null
            entry.token = token
            val superseded = entry.fitSession !== session || previous?.editorRestoreKey != item.editorRestoreKey ||
                previous?.id != item.id
            if (!active || !item.enabled || superseded) entry.slot.cancelGesture()
            entry.activePage = active
            entry.fitSession = session
            entry.bound = item
            entry.slot.bind(item, dark, if (token == null) null else { value ->
                if (entry.token === token && entry.item == item && item.enabled &&
                    entry.mountedIn(layer) && ownsInput()) action(item.id, value)
            })
        }
    }

    fun clear() {
        mounted.values.forEach { it.retire(layer) }
        mounted.clear()
    }
}
