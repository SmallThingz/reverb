package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding

import app.smallthingz.nativecomponents.reverb.HomeRangeMath
import app.smallthingz.nativecomponents.reverb.PlayerTime.formatRangeTimeInput

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import kotlin.math.roundToInt

/** The outer timeline is in unscrolled host pixels. Round each dp dimension independently. */
internal data class NativeHomeTimelineAppearance(
    val sideInsetDp: Float = 12f,
    val waveformTopDp: Float = 42f,
    val waveformHeightDp: Float = 146f,
    val endpointWidthDp: Float = 44f,
    val bubbleWidthDp: Float = 84f,
    val bubbleHeightDp: Float = 28f,
    val bubbleTopDp: Float = 3f,
    val bubbleCornerRadiusDp: Float = 10f,
    val bubbleActiveElevationDp: Float = 1f,
    val bubbleTextHorizontalInsetDp: Float = 5f,
    val bubbleTextVerticalInsetDp: Float = 2f,
) {
    fun waveformBounds(timelineBounds: Rect, density: Float): Rect {
        val inset = (sideInsetDp * density).roundToInt().coerceIn(0, timelineBounds.width().coerceAtLeast(0) / 2)
        val left = timelineBounds.left + inset
        val top = timelineBounds.top + (waveformTopDp * density).roundToInt()
        val height = (waveformHeightDp * density).roundToInt().coerceAtMost(timelineBounds.height())
        return Rect(left, top, (timelineBounds.right - inset).coerceAtLeast(left), top + height)
    }
}

/** One draft retains these sibling Views. The window owns attachment of the waveform. */
internal class NativeHomeTimelineControls(
    private val view: NativeLibraryRangeView,
    private val durationSeconds: Double,
    private val position: (editingEnd: Boolean) -> Double,
    private val selectedEnd: () -> Boolean,
    private val ready: (menu: Boolean) -> Boolean,
    private val edit: (editingEnd: Boolean, requested: Double?, menu: Boolean) -> Boolean,
) : AutoCloseable {
    private val density get() = view.resources.displayMetrics.density
    private val timeline = Rect()
    private var host: FrameLayout? = null
    private var eligible: ((View) -> Boolean)? = null
    private var closed = false
    private val lightTheme = TypedValue()
    private val start = Endpoint(false)
    private val end = Endpoint(true)
    private val ends = listOf(start, end)
    private val attachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {}
        override fun onViewDetachedFromWindow(v: View) = unmount()
    }
    var appearance = NativeHomeTimelineAppearance()
        set(value) {
            if (field != value) {
                field = value
                update()
            }
        }

    fun endpoint(end: Boolean): View = if (end) this.end.target else start.target
    fun bubble(end: Boolean): View = if (end) this.end.label else start.label
    fun cancelKeys() { ends.forEach { it.cancelKey() } }

    // Released time conversion uses raw Float geometry, even when the physical edges rounded apart.
    fun timelineWidthPixels(): Float = (timeline.width() - 2f * appearance.sideInsetDp * density).coerceAtLeast(1f)
    fun markerCenterPixels(end: Boolean): Float = appearance.sideInsetDp * density +
        timelineWidthPixels() * (position(end).toFloat() / durationSeconds.toFloat()).coerceIn(0f, 1f)
    fun secondsForWaveformX(x: Float): Double =
        (x / timelineWidthPixels()).coerceIn(0f, 1f).toDouble() * durationSeconds

    fun mount(host: FrameLayout, timelineBounds: Rect, targetEligible: (View) -> Boolean) {
        if (closed) return
        if (view.parent !== host) { unmount(); return }
        if (this.host !== host) {
            unmount()
            this.host = host
            for (endpoint in ends) {
                host.addView(endpoint.target)
                endpoint.bind()
            }
            for (endpoint in ends) host.addView(endpoint.label)
            view.addOnAttachStateChangeListener(attachment)
        }
        eligible = targetEligible
        timeline.set(timelineBounds)
        update()
    }

    fun update() {
        val parent = host ?: return
        if (view.parent !== parent) { unmount(); return }
        val wave = appearance.waveformBounds(timeline, density)
        place(view, wave.left, wave.top, wave.width(), wave.height())
        val targetWidth = appearance.endpointWidthDp * density
        val bubbleWidth = appearance.bubbleWidthDp * density
        for (endpoint in ends) {
            val center = markerCenterPixels(endpoint.editingEnd)
            val x = timeline.left + (center - targetWidth * .5f).roundToInt()
            place(endpoint.target, x, wave.top, targetWidth.roundToInt().coerceAtMost(timeline.width()), wave.height())
            val labelX = (center - bubbleWidth * .5f).coerceIn(0f, (timeline.width() - bubbleWidth).coerceAtLeast(0f))
            place(endpoint.label, timeline.left + labelX.roundToInt(), timeline.top + dp(appearance.bubbleTopDp),
                bubbleWidth.roundToInt().coerceAtMost(timeline.width()), dp(appearance.bubbleHeightDp).coerceAtMost(timeline.height()))
            endpoint.refresh()
        }
    }

    private fun dp(value: Float) = (value * density).roundToInt()

    private fun place(child: View, left: Int, top: Int, width: Int, height: Int) {
        val gravity = Gravity.TOP or Gravity.LEFT
        val old = child.layoutParams as? FrameLayout.LayoutParams
        if (old?.gravity == gravity && old.leftMargin == left && old.topMargin == top &&
            old.width == width && old.height == height) return
        child.layoutParams = FrameLayout.LayoutParams(width, height, gravity).apply {
            leftMargin = left
            topMargin = top
        }
        if (child.isLaidOut && child.width == width && child.height == height) {
            child.offsetLeftAndRight(left - child.left)
            child.offsetTopAndBottom(top - child.top)
        }
    }

    private inner class Endpoint(val editingEnd: Boolean) {
        val target = View(view.context).apply {
            contentDescription = context.getString(if (editingEnd) R.string.range_end_accessibility else R.string.range_start_accessibility)
            isFocusableInTouchMode = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        val label = TextView(view.context).apply {
            gravity = Gravity.CENTER
            setSingleLine()
            includeFontPadding = false
            textSize = 11f
            typeface = Typeface.create(Typeface.MONOSPACE, 600, false)
            clipToOutline = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            // The bubble shields controls behind it without taking focus or dispatching a command.
            setOnTouchListener { _, _ -> true }
        }
        private val shape = GradientDrawable()
        private var grain: Bitmap? = null
        private var paintedFill: Int? = null
        private var paintedDark: Boolean? = null
        private var binding: View.AccessibilityDelegate? = null
        private var keyCode = KeyEvent.KEYCODE_UNKNOWN
        private var keyTime = 0L
        private var keyDevice = 0
        private val limits = DoubleArray(2).also { HomeRangeMath.limits(durationSeconds, editingEnd, it) }
        private val visible = Rect()

        fun cancelKey() { keyCode = KeyEvent.KEYCODE_UNKNOWN }

        fun refresh() {
            target.isEnabled = view.isEnabled
            target.isSelected = selectedEnd() == editingEnd
            if (!target.isEnabled || !ready(false)) keyCode = KeyEvent.KEYCODE_UNKNOWN
            val value = formatRangeTimeInput(position(editingEnd))
            if (label.text.toString() != value) label.text = value
            val theme = host?.context?.theme
            val dark = if (theme?.resolveAttribute(android.R.attr.isLightTheme, lightTheme, true) == true)
                lightTheme.data == 0
            else view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            val active = target.isSelected
            val horizontal = dp(appearance.bubbleTextHorizontalInsetDp)
            val vertical = dp(appearance.bubbleTextVerticalInsetDp)
            label.setPadding(horizontal, vertical, horizontal, vertical)
            val radius = appearance.bubbleCornerRadiusDp * density
            if (shape.cornerRadius != radius) shape.cornerRadius = radius
            val fill = bubbleColor(active, dark, ink = false)
            val tile = ReverbMaterialBinding.cachedGrain()
            if (tile !== grain || paintedFill != fill || paintedDark != dark) {
                grain = tile
                paintedFill = fill
                paintedDark = dark
                shape.setColor(fill)
                label.background = if (tile == null) shape else LayerDrawable(arrayOf(
                    shape, ReverbMaterialBinding.grainLayer(tile, if (dark) 128 else 51, 0, 0)))
            }
            val ink = bubbleColor(active, dark, ink = true)
            if (label.currentTextColor != ink) label.setTextColor(ink)
            label.elevation = if (active) appearance.bubbleActiveElevationDp * density else 0f
        }

        private fun admitted(menu: Boolean) = binding != null && target.parent === host &&
            view.parent === host && target.isAttachedToWindow && target.isShown && target.isEnabled &&
            target.windowVisibility == View.VISIBLE && target.getGlobalVisibleRect(visible) &&
            !visible.isEmpty && target.windowToken === view.windowToken && eligible?.invoke(target) == true && ready(menu) &&
            (if (menu) target.isImportantForAccessibility else view.hasWindowFocus())

        private fun apply(requested: Double?, menu: Boolean = false): Boolean {
            if ((requested != null && !requested.isFinite()) || !admitted(menu)) return false
            return edit(editingEnd, requested, menu)
        }

        fun bind() {
            target.onFocusChangeListener = View.OnFocusChangeListener { _, focused ->
                if (focused) apply(null) else keyCode = KeyEvent.KEYCODE_UNKNOWN
            }
            target.setOnKeyListener { _, code, event -> key(code, event) }
            val delegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    val enabled = binding === this && admitted(true)
                    val (minimum, maximum) = limits
                    val value = position(editingEnd).coerceIn(minimum, maximum)
                    info.className = "android.widget.SeekBar"
                    info.contentDescription = target.contentDescription
                    AccessibilityNodeInfoCompat.wrap(info).stateDescription = formatRangeTimeInput(value)
                    info.rangeInfo = AccessibilityNodeInfo.RangeInfo.obtain(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,
                        minimum.toFloat(), maximum.toFloat(), value.toFloat())
                    info.isEnabled = enabled
                    info.isSelected = selectedEnd() == editingEnd
                    info.isClickable = true
                    info.isScrollable = enabled
                    if (enabled) {
                        info.addAction(AccessibilityAction.ACTION_CLICK)
                        info.addAction(AccessibilityAction.ACTION_SET_PROGRESS)
                        if (value < maximum) info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD)
                        if (value > minimum) info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
                        info.addAction(AccessibilityAction(earlier, view.context.getString(R.string.range_endpoint_earlier)))
                        info.addAction(AccessibilityAction(later, view.context.getString(R.string.range_endpoint_later)))
                    }
                }

                override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                    if (binding !== this || host !== target) return false
                    val value = position(editingEnd)
                    return when (action) {
                        earlier -> apply(value - 1.0, menu = true)
                        later -> apply(value + 1.0, menu = true)
                        AccessibilityNodeInfo.ACTION_CLICK -> apply(null)
                        AccessibilityAction.ACTION_SET_PROGRESS.id -> {
                            val name = AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE
                            args != null && args.containsKey(name) && apply(args.getFloat(name).toDouble())
                        }
                        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> {
                            val step = (limits[1] - limits[0]) / 20
                            apply(value + if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) step else -step)
                        }
                        else -> super.performAccessibilityAction(host, action, args)
                    }
                }
            }
            binding = delegate
            target.accessibilityDelegate = delegate
        }

        private fun key(code: Int, event: KeyEvent): Boolean {
            if (!event.hasNoModifiers() || event.isCanceled) { cancelKey(); return false }
            val requested = when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN -> position(editingEnd) - 1.0
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP -> position(editingEnd) + 1.0
                KeyEvent.KEYCODE_MOVE_HOME -> limits[0]
                KeyEvent.KEYCODE_MOVE_END -> limits[1]
                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE -> null
                else -> return false
            }
            if (event.action == KeyEvent.ACTION_UP) {
                if (code == keyCode && event.downTime == keyTime && event.deviceId == keyDevice) keyCode = KeyEvent.KEYCODE_UNKNOWN
                return true
            }
            if (event.action != KeyEvent.ACTION_DOWN) return false
            if (event.repeatCount == 0) {
                keyCode = if (admitted(false)) code else KeyEvent.KEYCODE_UNKNOWN
                keyTime = event.downTime
                keyDevice = event.deviceId
            }
            if (code == keyCode && event.downTime == keyTime && keyDevice == event.deviceId && !apply(requested))
                keyCode = KeyEvent.KEYCODE_UNKNOWN
            return true
        }

        fun retire() {
            binding = null
            keyCode = KeyEvent.KEYCODE_UNKNOWN
            target.accessibilityDelegate = null
            target.onFocusChangeListener = null
            target.setOnKeyListener(null)
        }
    }

    fun unmount() {
        val parent = host ?: return
        host = null
        eligible = null
        view.removeOnAttachStateChangeListener(attachment)
        for (endpoint in ends) {
            endpoint.retire()
            parent.removeView(endpoint.target)
            parent.removeView(endpoint.label)
        }
    }

    override fun close() {
        closed = true
        unmount()
    }

    private fun bubbleColor(active: Boolean, dark: Boolean, ink: Boolean): Int {
        if (!active && !ink) return if (dark) 0xff0e0e0e.toInt() else 0xfffcfcfc.toInt()
        val resource = when {
            Build.VERSION.SDK_INT >= 34 -> when {
                !active -> if (dark) android.R.color.system_on_surface_variant_dark else android.R.color.system_on_surface_variant_light
                ink -> if (dark) android.R.color.system_on_primary_container_dark else android.R.color.system_on_primary_container_light
                else -> if (dark) android.R.color.system_primary_container_dark else android.R.color.system_primary_container_light
            }
            Build.VERSION.SDK_INT >= 31 -> when {
                !active -> if (dark) android.R.color.system_neutral2_200 else android.R.color.system_neutral2_700
                ink -> if (dark) android.R.color.system_accent1_100 else android.R.color.system_accent1_900
                else -> if (dark) android.R.color.system_accent1_700 else android.R.color.system_accent1_100
            }
            else -> return when {
                !active -> if (dark) 0xffcac4d0.toInt() else 0xff49454f.toInt()
                ink -> if (dark) 0xffeaddff.toInt() else 0xff21005d.toInt()
                else -> if (dark) 0xff4f378b.toInt() else 0xffeaddff.toInt()
            }
        }
        return view.context.getColor(resource)
    }

    private companion object {
        val earlier = androidx.core.R.id.accessibility_custom_action_0
        val later = androidx.core.R.id.accessibility_custom_action_1
    }
}
