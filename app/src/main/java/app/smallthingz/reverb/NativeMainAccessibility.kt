/*
 * Uncovered-node traversal adapted from AndroidX UI 1.11.2 SemanticsOwner.
 * Copyright 2020 The Android Open Source Project. Apache License 2.0.
 */
package app.smallthingz.reverb

import smallthingz.ui.scroll.NativeVerticalViewport

import smallthingz.ui.input.phase.NativeClickPhaseHost

import smallthingz.ui.text.view.NativeMergedRowAccessibilityHost
import smallthingz.ui.text.view.NativePlainTextViewGeometry
import smallthingz.ui.text.view.NativeSourceAccessibilityNode
import smallthingz.ui.text.view.NativeSourceAccessibilityNodeProvider
import smallthingz.ui.text.view.NativeTextSemanticsClip
import smallthingz.ui.text.view.NativeTextSemanticsClipPolicy
import smallthingz.ui.text.view.ParagraphView
import smallthingz.ui.text.view.PlainTextAccessibilityGeometry
import smallthingz.ui.text.view.nativeMergedRoleBoundsInScreen
import android.graphics.Rect
import android.graphics.Region
import android.view.View
import android.view.ViewGroup
import smallthingz.ui.geometry.Offset
import smallthingz.ui.geometry.Rect as ComposeRect
import smallthingz.ui.unit.roundToIntRect
import smallthingz.ui.graphics.Matrix
import smallthingz.ui.graphics.setFrom
import androidx.recyclerview.widget.RecyclerView
import app.smallthingz.reverb.nativeui.*
import java.util.IdentityHashMap

/**
 * Finite Main-screen source mapping over the actual placed Views. The caller supplies the released
 * layer order, own-node hideFromAccessibility flags and inactive surface admission. No retained semantic tree,
 * replacement text cursor, alpha-based subtree removal or layout reconstruction is introduced.
 */
internal class NativeMainAccessibility(
    private val windowRoot: View,
    private val root: ViewGroup,
    private val layersInDrawOrder: () -> List<View>,
    private val ownNodeHidden: (View) -> Boolean,
    private val clip: (View) -> NativeTextSemanticsClip,
    private val minimumTouch: (View) -> Float,
    private val inactiveLayer: (View) -> Boolean = { false },
) : NativeSourceAccessibilityNodeProvider {
    val geometry = NativePlainTextViewGeometry(windowRoot, NativeTextSemanticsClipPolicy(clip))
    private val unclipped = NativePlainTextViewGeometry(windowRoot,
        NativeTextSemanticsClipPolicy { NativeTextSemanticsClip.Unclipped })

    /** Every node uses its OWN source minimum, independently of which node is queried. */
    fun node(view: View): NativeSourceAccessibilityNode =
        if (inInactiveLayer(view)) NativeSourceAccessibilityNode(false, true, false, Rect())
        else capture()[view] ?: NativeSourceAccessibilityNode.absent()

    /** Surface admission is inherited; own-node hiding deliberately is not. */
    fun inInactiveLayer(view: View): Boolean {
        var current: View? = view
        while (current != null && current !== root) {
            if (inactiveLayer(current)) return true
            current = current.parent as? View
        }
        return false
    }

    override fun invoke(view: View): NativeSourceAccessibilityNode = node(view)

    override fun snapshotNodes(): Map<View, NativeSourceAccessibilityNode> = capture()

    /** Keep Android's ordering/importance traversal, but never advertise an absent source layer.
     * With INCLUDE_NOT_IMPORTANT_VIEWS the candidates are layout layers; ordinary traversal can
     * flatten them into descendants. Unmapped wrappers are not themselves proof of absence. */
    fun retainPresentLayerChildren(children: ArrayList<View>, firstIndex: Int) {
        val layers = layersInDrawOrder()
        val nodes = capture(layers)
        var write = firstIndex
        for (read in firstIndex until children.size) {
            val child = children[read]
            var layer: View? = child
            while (layer != null && layer.parent !== root) layer = layer.parent as? View
            if (!inInactiveLayer(child) && (layer !in layers || nodes[layer]?.present == true)) children[write++] = child
        }
        if (write != children.size) children.subList(write, children.size).clear()
    }

    /** The caller owns semantic action children, rather than arbitrary layout wrappers. */
    fun retainPresentSemanticChildren(children: ArrayList<View>, firstIndex: Int,
                                      semanticChild: (View) -> View?) {
        val nodes = capture()
        var write = firstIndex
        for (read in firstIndex until children.size) {
            val child = children[read]
            val semantic = semanticChild(child)
            if (!inInactiveLayer(child) && (semantic == null || nodes[semantic]?.present == true)) children[write++] = child
        }
        if (write != children.size) children.subList(write, children.size).clear()
    }

    private fun semantic(view: View, layers: List<View>): Boolean {
        if (view is NativeMergedRowAccessibilityHost) return view.hasAccessibilitySemanticNode
        return view in layers || view is ParagraphView || view is NativeClickPhaseHost ||
            view is NativeRangeEndpointView || view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_YES ||
            view is NativeVerticalViewport || view is RecyclerView ||
            view.isScreenReaderFocusable || !view.contentDescription.isNullOrEmpty()
    }

    private fun bounds(view: View, minimumTouch: Float): ComposeRect {
        val base = if (view is ParagraphView) view.originalAccessibilityBoundsInView()
            else (view as? NativeMergedRowAccessibilityHost)?.accessibilityBoundsInView
                ?: ComposeRect(0f, 0f, view.width.toFloat(), view.height.toFloat())
        if (minimumTouch <= 0f) return base
        val dx = ((minimumTouch - base.width) / 2f).coerceAtLeast(0f)
        val dy = ((minimumTouch - base.height) / 2f).coerceAtLeast(0f)
        return ComposeRect(base.left - dx, base.top - dy, base.right + dx, base.bottom + dy)
    }

    /** NodeCoordinator975–1002/1302–1337: click touch bounds use the minimum-aware clip at
     * EACH clipping layer before its float transform. Ordinary text bounds use geometry.capture. */
    private fun touchGeometry(view: View, local: ComposeRect, minimum: Float): PlainTextAccessibilityGeometry? {
        val plain = unclipped.capture(view, Offset.Zero, local) ?: return null
        var bounds = local
        var current = view
        while (current !== windowRoot) {
            val parent = current.parent as? View ?: return null
            val sourceClip = clip(current)
            if (sourceClip is NativeTextSemanticsClip.Rectangle) {
                bounds = nativeMinimumTouchClip(bounds, sourceClip.bounds, minimum)
                if (bounds.isEmpty) break
            }
            bounds = Matrix().apply { setFrom(current.matrix) }.map(bounds).translate(Offset(
                current.left.toFloat() - parent.scrollX, current.top.toFloat() - parent.scrollY))
            if (bounds.isEmpty) break
            current = parent
        }
        return PlainTextAccessibilityGeometry(plain.paragraphPositionInRoot,
            if (bounds.isEmpty) ComposeRect.Zero else bounds, plain.rootToScreen)
    }

    /** SemanticsOwner339–363: only the nearest source scroll parent enables this rule. */
    private fun partiallyOutsideScrollParent(view: View): Boolean {
        var parent = view.parent as? View
        while (parent != null && parent !== windowRoot) {
            if (parent is NativeVerticalViewport || parent is RecyclerView) {
                val mapped = NativePlainTextViewGeometry(parent,
                    NativeTextSemanticsClipPolicy { NativeTextSemanticsClip.Unclipped }).capture(view,
                    Offset.Zero, ComposeRect(0f, 0f, view.width.toFloat(), view.height.toFloat())) ?: return false
                val bounds = mapped.visibleBoundsInRoot
                return bounds != bounds.intersect(ComposeRect(0f, 0f, parent.width.toFloat(), parent.height.toFloat()))
            }
            parent = parent.parent as? View
        }
        return false
    }

    private fun hidden(view: View): Boolean {
        if (ownNodeHidden(view)) return true
        var current: View? = view
        while (current != null) {
            if (current.alpha <= 0f) return true
            if (current === windowRoot) break
            current = current.parent as? View
        }
        return false
    }

    private fun important(view: View): Boolean {
        if (view is NativeMergedRowAccessibilityHost) return view.hasAccessibilitySemanticNode
        return view is ParagraphView || view is NativeClickPhaseHost ||
            view is NativeRangeEndpointView || view is android.widget.TextView ||
            view is NativeVerticalViewport || view is RecyclerView ||
            view.isScreenReaderFocusable || !view.contentDescription.isNullOrEmpty()
    }

    private fun capture(layers: List<View> = layersInDrawOrder()): IdentityHashMap<View, NativeSourceAccessibilityNode> {
        val result = IdentityHashMap<View, NativeSourceAccessibilityNode>()
        if (!root.isAttachedToWindow || !root.isLaidOut) return result
        val rootGeometry = geometry.capture(root, Offset.Zero,
            ComposeRect(0f, 0f, root.width.toFloat(), root.height.toFloat())) ?: return result
        val rootBounds = rootGeometry.visibleBoundsInRoot.roundToIntRect()
        val uncovered = Region(rootBounds.left, rootBounds.top, rootBounds.right, rootBounds.bottom)

        // Local to one traversal, so reentrant platform queries never share scratch state.
        val available = Region()
        val adjusted = Rect()
        fun visit(view: View, remaining: Region, retainOffscreen: Boolean, flatten: Boolean) {
            if (remaining.isEmpty || view.visibility != View.VISIBLE) return
            if (flatten && !semantic(view, layers)) {
                if (view is ViewGroup) for (index in view.childCount - 1 downTo 0)
                    visit(view.getChildAt(index), remaining, retainOffscreen, true)
                return
            }
            if (inactiveLayer(view) || !view.isAttachedToWindow) return
            val minimum = minimumTouch(view)
            val local = bounds(view, minimum)
            val mapped = if (minimum > 0f) touchGeometry(view, local, minimum)
                else geometry.capture(view, Offset.Zero, local)
            if (mapped == null) return
            // effectiveBoundsInRoot(useMinimumTouchTarget=true) uses touchBoundsInRoot for BOTH
            // clipped and unclipped calls. Never substitute a fully unclipped click rectangle.
            // Only a partially merged row or its off-screen child needs the second
            // walk through Android transforms. These two uses are mutually exclusive.
            fun fullBounds() = if (minimum > 0f) mapped.visibleBoundsInRoot
                else unclipped.capture(view, Offset.Zero, local)?.visibleBoundsInRoot
            val touch = if (retainOffscreen && mapped.visibleBoundsInRoot.isEmpty)
                fullBounds() ?: return else mapped.visibleBoundsInRoot
            val rounded = touch.roundToIntRect()
            available.set(rounded.left, rounded.top, rounded.right, rounded.bottom)
            if (!available.op(remaining, Region.Op.INTERSECT)) return
            available.getBounds(adjusted)
            val adjustedGeometry = PlainTextAccessibilityGeometry(mapped.paragraphPositionInRoot,
                ComposeRect(adjusted.left.toFloat(), adjusted.top.toFloat(), adjusted.right.toFloat(),
                    adjusted.bottom.toFloat()), mapped.rootToScreen)
            val ownHidden = hidden(view)
            result[view] = NativeSourceAccessibilityNode(true, ownHidden,
                !ownHidden && !mapped.visibleBoundsInRoot.isEmpty,
                nativeMergedRoleBoundsInScreen(adjustedGeometry, true))
            val merged = view as? NativeMergedRowAccessibilityHost
            val partial = !retainOffscreen && (merged?.mergesAccessibilityDescendants ?: (view is NativeClickPhaseHost)) &&
                partiallyOutsideScrollParent(view)
            val childSpace = if (partial) {
                val full = fullBounds()?.roundToIntRect() ?: return
                Region(full.left, full.top, full.right, full.bottom)
            } else remaining
            val ordered = when {
                view === root -> layers
                merged != null -> merged.mergedRowAccessibility.sourceOrderedChildren()
                else -> null
            }
            if (ordered != null) {
                for (index in ordered.indices.reversed()) visit(ordered[index], childSpace, retainOffscreen || partial, false)
            } else if (view is ViewGroup) {
                for (index in view.childCount - 1 downTo 0)
                    visit(view.getChildAt(index), childSpace, retainOffscreen || partial, true)
            }
            if (!ownHidden && important(view))
                remaining.op(rounded.left, rounded.top, rounded.right, rounded.bottom, Region.Op.DIFFERENCE)
        }
        for (index in layers.indices.reversed()) visit(layers[index], uncovered, false, false)
        return result
    }
}

/** Exact pinned calculateMinimumTouchTargetOffset + rectInParent intersection, in layer coordinates. */
internal fun nativeMinimumTouchClip(bounds: ComposeRect, layer: ComposeRect, minimum: Float): ComposeRect {
    // No clipping or origin translation on an ordinary fully contained child.
    if (layer.left == 0f && layer.top == 0f && bounds.left.toRawBits() >= 0 && bounds.top.toRawBits() >= 0 &&
        bounds.right <= layer.right && bounds.bottom <= layer.bottom && minimum > 0f && minimum.isFinite() &&
        !bounds.isEmpty && bounds.isFinite) return bounds
    val left = bounds.left - layer.left
    val top = bounds.top - layer.top
    val right = bounds.right - layer.left
    val bottom = bounds.bottom - layer.top
    val outside = right < 0f || left > layer.width || bottom < 0f || top > layer.height
    val x = LibraryRouter.touchAxis(left, right, layer.width, minimum, outside)
    val y = LibraryRouter.touchAxis(top, bottom, layer.height, minimum, outside)
    val l = Float.fromBits((x shr 32).toInt())
    val t = Float.fromBits((y shr 32).toInt())
    val r = Float.fromBits(x.toInt())
    val b = Float.fromBits(y.toInt())
    return if (l >= r || t >= b) ComposeRect.Zero
        else ComposeRect(l + layer.left, t + layer.top, r + layer.left, b + layer.top)
}
