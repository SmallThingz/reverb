package app.smallthingz.reverb

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.Keep
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import org.smallthingz.ui.NativeReaderPalette
import org.smallthingz.ui.NativeSurfaceMaterial
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sign

@Keep
internal object NativeCompressionSliderRust {
    init { ReverbAndroidRuntime.ensureLoaded() }
    external fun create(): Long
    external fun bind(handle: Long, level: Int, enabled: Boolean, width: Int, height: Int, density: Float, rtl: Boolean)
    external fun input(handle: Long, op: Int, value: Float): Int
    external fun draw(handle: Long, pixels: ByteBuffer, thumb: Int, active: Int, inactive: Int, activeTick: Int, grainAlpha: Int): Boolean
    external fun close(handle: Long)
}

internal fun nativeOnboardingCompressionSlot(context: Context, kind: String): NativeOnboardingBodySlot? =
    if (kind == "compression-slider") NativeCompressionSlider(context) else null

/** NativeDiscreteSliderLabels layout from the released compression group. */
internal class NativeCompressionSlider(context: Context) : ViewGroup(context), NativeOnboardingBodySlot {
    override val view: View get() = this
    private val field = CompressionInput(context)
    private fun dp(size: Int) = (size * resources.displayMetrics.density).roundToInt()

    private fun label(id: Int, marker: String) = TextView(context).apply {
        tag = marker
        text = context.getString(id)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        includeFontPadding = false
        val line = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, resources.displayMetrics).roundToInt()
        setLineHeight(line)
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }
    private val faster = label(R.string.compression_faster, "compression.slider.faster")
    private val smaller = label(R.string.compression_smaller, "compression.slider.smaller")
    init {
        addView(field)
        addView(faster)
        addView(smaller)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        if (Build.VERSION.SDK_INT >= 29) isForceDarkAllowed = false
    }

    override fun bind(item: NativeItem, dark: Boolean, dispatch: ((String) -> Unit)?) {
        if (field.closed) return
        require(item.kind == "compression-slider")
        tag = item.id
        val muted = NativeSurfaceMaterial.color(context, dark, NativeSurfaceMaterial.MUTED_INK)
        faster.setTextColor(muted)
        smaller.setTextColor(muted)
        importantForAccessibility = if (dispatch == null) IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else IMPORTANT_FOR_ACCESSIBILITY_NO
        field.bind(item, dark, dispatch)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val inner = (width - 2 * dp(16)).coerceAtLeast(0)
        val natural = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        field.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(dp(48), MeasureSpec.EXACTLY))
        faster.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.AT_MOST), natural)
        smaller.measure(MeasureSpec.makeMeasureSpec(inner - faster.measuredWidth, MeasureSpec.AT_MOST), natural)
        val height = 2 * dp(12) + field.measuredHeight + max(faster.measuredHeight, smaller.measuredHeight)
        setMeasuredDimension(resolveSize(width, widthMeasureSpec), resolveSize(height, heightMeasureSpec))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val start = dp(16)
        val top = dp(12)
        val y = top + field.measuredHeight
        field.layout(start, top, start + field.measuredWidth, y)
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        val left = if (rtl) smaller else faster
        val right = if (rtl) faster else smaller
        left.layout(start, y, start + left.measuredWidth, y + left.measuredHeight)
        right.layout(width - start - right.measuredWidth, y, width - start, y + right.measuredHeight)
    }

    override fun cancelGesture() = field.cancelGesture()
    override fun close() {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        field.close()
    }
}

private class CompressionInput(context: Context) : View(context) {
    private var handle = NativeCompressionSliderRust.create()
    val closed get() = handle == 0L
    private var owner: String? = null
    private var revision: String? = null
    private var publish: ((String) -> Unit)? = null
    private var level = 0
    private var pointer = MotionEvent.INVALID_POINTER_ID
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var dragging = false
    private var dragAllowed = false
    private var tapAllowed = false
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val visibleRect = Rect()
    private var lifecycle: Lifecycle? = null
    private val observer = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE) cancelGesture()
    }
    private var thumb = 0
    private var active = 0
    private var inactive = 0
    private var activeTick = 0
    private var grainAlpha = 0
    private var paintDark: Boolean? = null
    private var paintEnabled = false
    private var bitmap: Bitmap? = null
    private var pixels: ByteBuffer? = null
    private var dirty = true

    init {
        tag = "compression.slider.input"
        defaultFocusHighlightEnabled = false
        isScreenReaderFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        isClickable = false
        isFocusable = false
        check(!closed)
    }

    fun bind(item: NativeItem, dark: Boolean, dispatch: ((String) -> Unit)?) {
        if (closed) return
        val parsed = item.value.toIntOrNull()?.takeIf { it in 0..8 }
        val interactive = parsed != null && item.enabled && dispatch != null
        if (owner != item.id || revision != item.editorRestoreKey || !interactive) cancelGesture()
        owner = item.id
        revision = item.editorRestoreKey
        publish = dispatch.takeIf { interactive }
        val value = parsed ?: 0
        val paintChanged = paintDark != dark || paintEnabled != item.enabled
        val changed = level != value || isEnabled != interactive || paintChanged
        level = value
        isEnabled = interactive
        isFocusable = interactive
        if (contentDescription != item.label) contentDescription = item.label
        ViewCompat.setStateDescription(this, level.toFloat().toString())
        if (paintChanged) {
            resolvePaint(dark, item.enabled)
            paintDark = dark
            paintEnabled = item.enabled
        }
        if (changed) project()
    }

    private fun resolvePaint(dark: Boolean, enabled: Boolean) {
        val palette = NativeReaderPalette.resolve(context, dark)
        grainAlpha = NativeSurfaceMaterial.foregroundGrainAlpha(dark)
        val secondary = when {
            Build.VERSION.SDK_INT >= 34 -> context.getColor(if (dark) android.R.color.system_secondary_container_dark
                else android.R.color.system_secondary_container_light)
            Build.VERSION.SDK_INT >= 31 -> context.getColor(if (dark) android.R.color.system_accent2_700
                else android.R.color.system_accent2_100)
            dark -> 0xff4a4458.toInt()
            else -> 0xffe8def8.toInt()
        }
        active = if (enabled) palette.primary else ColorUtils.setAlphaComponent(palette.onSurface, 97)
        activeTick = if (enabled) secondary else ColorUtils.setAlphaComponent(palette.onSurface, 31)
        inactive = if (enabled) compositeOnOpaque(0x2e000000, secondary) else activeTick
        thumb = if (enabled) active else compositeOnOpaque(active, palette.background)
    }

    // Released Color.compositeOver packs its opaque sRGB result by rounding each channel.
    private fun compositeOnOpaque(foreground: Int, background: Int): Int {
        val alpha = Color.alpha(foreground)
        fun channel(top: Int, bottom: Int) = (top * alpha + bottom * (255 - alpha) + 127) / 255
        return Color.rgb(channel(Color.red(foreground), Color.red(background)),
            channel(Color.green(foreground), Color.green(background)), channel(Color.blue(foreground), Color.blue(background)))
    }

    private fun project() {
        if (closed) return
        NativeCompressionSliderRust.bind(handle, level, isEnabled, width, height,
            resources.displayMetrics.density, layoutDirection == LAYOUT_DIRECTION_RTL)
        dirty = true
        invalidate()
    }
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { project() }
    override fun onRtlPropertiesChanged(layoutDirection: Int) {
        super.onRtlPropertiesChanged(layoutDirection)
        cancelGesture()
        project()
    }

    override fun onDraw(canvas: Canvas) {
        if (closed || width == 0 || height == 0) return
        var face = bitmap
        if (face == null || face.width != width || face.height != height) {
            face = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            face.density = Bitmap.DENSITY_NONE
            bitmap = face
            pixels = ByteBuffer.allocateDirect(face.byteCount)
            dirty = true
        }
        if (dirty) {
            val buffer = requireNotNull(pixels)
            if (!NativeCompressionSliderRust.draw(handle, buffer, thumb, active, inactive, activeTick, grainAlpha)) return
            buffer.rewind()
            face.copyPixelsFromBuffer(buffer)
            dirty = false
        }
        canvas.drawBitmap(face, 0f, 0f, null)
    }

    private fun admitted() = !closed && publish != null && isEnabled && isAttachedToWindow &&
        isShown && windowVisibility == VISIBLE && hasWindowFocus() && getLocalVisibleRect(visibleRect) &&
        lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true

    private fun input(op: Int, value: Float = 0f) = NativeCompressionSliderRust.input(handle, op, value)
    private fun deliver(result: Int): Boolean {
        if (result == -2) return false
        if (result in 0..8) publish?.invoke(result.toString())
        return true
    }

    private fun scrollParent(): ScrollView? {
        var ancestor = parent
        while (ancestor is View) {
            if (ancestor is ScrollView && ancestor.isEnabled &&
                (ancestor.canScrollVertically(-1) || ancestor.canScrollVertically(1))) return ancestor
            ancestor = ancestor.parent
        }
        return null
    }

    private fun isMouse(event: MotionEvent, index: Int): Boolean = when (event.getToolType(index)) {
        MotionEvent.TOOL_TYPE_MOUSE -> true
        MotionEvent.TOOL_TYPE_FINGER -> event.isFromSource(InputDevice.SOURCE_MOUSE) ||
            event.isFromSource(InputDevice.SOURCE_TOUCHPAD)
        else -> false
    }

    private fun outsideTapBounds(event: MotionEvent, index: Int): Boolean {
        val touch = event.getToolType(index) == MotionEvent.TOOL_TYPE_FINGER && !isMouse(event, index)
        val density = resources.displayMetrics.density
        val visualHeight = (44 * density).roundToInt()
        val visualTop = ((height - visualHeight) * .5f).roundToInt()
        val extraX = if (touch) max(0f, (48 * density - width) / 2f) else 0f
        val extraY = if (touch) max(0f, (48 * density - visualHeight) / 2f) else 0f
        val x = event.getX(index)
        val y = event.getY(index)
        return x < -extraX || x > width + extraX || y < visualTop - extraY || y > visualTop + visualHeight + extraY
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!admitted()) {
            cancelGesture()
            return false
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            cancelGesture()
            if (event.x < visibleRect.left || event.x >= visibleRect.right ||
                event.y < visibleRect.top || event.y >= visibleRect.bottom || input(PRESS, event.x) == -2) return false
            pointer = event.getPointerId(0)
            downX = event.x
            lastX = downX
            downY = event.y
            tapAllowed = true
            // Released tap accepts every mouse button. Only a primary-button DOWN arms draggable.
            dragAllowed = !isMouse(event, 0) ||
                event.buttonState and MotionEvent.BUTTON_PRIMARY != 0
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        if (pointer == MotionEvent.INVALID_POINTER_ID) return false
        val index = event.findPointerIndex(pointer)
        if (index < 0 || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            cancelGesture()
            return true
        }
        val x = event.getX(index)
        val y = event.getY(index)
        if (tapAllowed && event.actionMasked != MotionEvent.ACTION_UP &&
            (0 until event.pointerCount).any { outsideTapBounds(event, it) }) tapAllowed = false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                var delta = x - lastX
                if (!dragging) {
                    if (!dragAllowed) return true
                    val dx = x - downX
                    val dy = y - downY
                    val threshold = if (isMouse(event, index)) slop / 144f else slop.toFloat()
                    if (abs(dy) >= slop && Math.toDegrees(atan2(abs(dy.toDouble()), abs(dx.toDouble()))) > 30.0) {
                        val viewport = scrollParent()
                        if (viewport != null) {
                            cancelGesture()
                            // Let the viewport intercept the remaining stream; an outer pager
                            // must not take its diagonal drag before the viewport sees it.
                            viewport.parent?.requestDisallowInterceptTouchEvent(true)
                            return true
                        }
                    }
                    if (abs(dx) < threshold || dx == 0f) return true
                    if (input(BEGIN_DRAG) == -2) { cancelGesture(); return true }
                    dragging = true
                    tapAllowed = false
                    delta = dx - sign(dx) * threshold
                    project()
                }
                lastX = x
                deliver(input(DRAG, delta))
            }
            MotionEvent.ACTION_POINTER_UP -> if (index == event.actionIndex) {
                val replacement = if (index == 0) 1 else 0
                val nextX = event.getX(replacement)
                downX += nextX - x
                downY += event.getY(replacement) - y
                lastX = nextX
                pointer = event.getPointerId(replacement)
            }
            MotionEvent.ACTION_UP -> {
                val source = publish
                val result = if (tapAllowed && !dragging) input(TAP) else -1
                cancelGesture()
                if (source === publish && admitted()) deliver(result)
            }
        }
        return true
    }

    fun cancelGesture() {
        if (closed || pointer == MotionEvent.INVALID_POINTER_ID) return
        pointer = MotionEvent.INVALID_POINTER_ID
        dragging = false
        dragAllowed = false
        tapAllowed = false
        input(CANCEL)
        project()
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun key(code: Int) = when (code) {
        KeyEvent.KEYCODE_DPAD_UP -> 6
        KeyEvent.KEYCODE_DPAD_DOWN -> 7
        KeyEvent.KEYCODE_DPAD_LEFT -> 8
        KeyEvent.KEYCODE_DPAD_RIGHT -> 9
        KeyEvent.KEYCODE_MOVE_HOME -> 10
        KeyEvent.KEYCODE_MOVE_END -> 11
        KeyEvent.KEYCODE_PAGE_UP -> 12
        KeyEvent.KEYCODE_PAGE_DOWN -> 13
        else -> 0
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val op = key(keyCode)
        if (op == 0) return super.onKeyDown(keyCode, event)
        return isFocused && admitted() && deliver(input(op))
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        if (key(keyCode) == 0) super.onKeyUp(keyCode, event) else isFocused && admitted()

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.SeekBar::class.java.name
        info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
            0f, 8f, level.toFloat())
        AccessibilityNodeInfoCompat.wrap(info).stateDescription = level.toFloat().toString()
        info.isClickable = false
        info.isCheckable = false
        info.isEnabled = admitted()
        if (info.isEnabled) {
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS)
            if (level < 8) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
            if (level > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        }
        val bounds = Rect()
        val density = resources.displayMetrics.density
        val extra = (10f * density).roundToInt()
        val visualTop = ((height - (44f * density).roundToInt()) * .5f).roundToInt()
        val visualBottom = height - (44f * density).roundToInt() - visualTop
        fun expand() { bounds.left -= extra; bounds.right += extra; bounds.top += visualTop; bounds.bottom -= visualBottom }
        info.getBoundsInScreen(bounds)
        expand()
        info.setBoundsInScreen(bounds)
        info.getBoundsInParent(bounds)
        expand()
        info.setBoundsInParent(bounds)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val op = when (action) {
            AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id -> SET_PROGRESS
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> SCROLL_FORWARD
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> SCROLL_BACKWARD
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (!admitted()) return false
        if (op != SET_PROGRESS) return deliver(input(op))
        val value = arguments?.getFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Float.NaN) ?: return false
        if (!value.isFinite()) return false
        return deliver(input(op, value))
    }

    override fun onCancelPendingInputEvents() {
        cancelGesture()
        super.onCancelPendingInputEvents()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        lifecycle = findViewTreeLifecycleOwner()?.lifecycle
        lifecycle?.addObserver(observer)
    }
    override fun onDetachedFromWindow() {
        cancelGesture()
        lifecycle?.removeObserver(observer)
        lifecycle = null
        super.onDetachedFromWindow()
    }
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (!hasWindowFocus) cancelGesture()
    }
    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility != VISIBLE) cancelGesture()
    }

    fun close() {
        if (closed) return
        cancelGesture()
        publish = null
        isEnabled = false
        isFocusable = false
        NativeCompressionSliderRust.close(handle)
        handle = 0
        bitmap = null
        pixels = null
        invalidate()
    }

    private companion object {
        const val PRESS = 1
        const val BEGIN_DRAG = 2
        const val DRAG = 3
        const val TAP = 4
        const val CANCEL = 5
        const val SET_PROGRESS = 14
        const val SCROLL_FORWARD = 15
        const val SCROLL_BACKWARD = 16
    }
}
