package app.smallthingz.reverb

import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.FocusFinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Scroller
import androidx.activity.BackEventCompat
import androidx.activity.OnBackPressedCallback
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import androidx.annotation.Keep
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.findViewTreeLifecycleOwner
import org.smallthingz.ui.ChoiceRow
import org.smallthingz.ui.ChoiceStyle
import org.smallthingz.ui.ChoiceWheel
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Reverb's progressive selection policy on the component's Android wheel. The
 * scrollable Settings scene owns the anchor; the Activity content owns this modal. */
@Keep
internal class NativeSettingsDropdownWindow(
    val anchor: ChoiceRow,
    private val style: ChoiceStyle,
    private val host: FrameLayout,
    private val item: NativeItem,
    private val select: (String) -> Unit,
    private val terminal: (NativeSettingsDropdownWindow) -> Unit,
) {
    private val context = host.context
    private val model = checkNotNull(item.dropdown)
    private val last = model.keys.lastIndex
    private var target = model.selected
    private var published = target
    private var closing = false
    private var retired = false
    private val direction = anchor.layoutDirection
    private val openingFontScale = anchor.resources.configuration.fontScale
    private val lifecycle = anchor.findViewTreeLifecycleOwner()?.lifecycle
    private val originalFocus = host.findFocus()
    private val hidden = mutableMapOf<View, Int>()
    private val savedFocusPolicy = mutableMapOf<ViewGroup, Int>()
    private val anchorOrigin = IntArray(2)
    private val hostOrigin = IntArray(2)
    private val observed = IntArray(2)
    private val bounds = Rect()
    private val frame = Rect()
    private val width = anchor.width
    private val row = anchor.height
    private val hostWidth = host.width
    private val hostHeight = host.height
    private var slot = 0
    private var available = 0
    private val wheel: ChoiceWheel = ChoiceWheel(style, target, ::redraw)
    private val scroller = Scroller(context)
    private val config = ViewConfiguration.get(context)
    private val rows = mutableMapOf<Int, ChoiceRow>()
    private var backKey = KeyEvent.KEYCODE_UNKNOWN
    private val scrim = View(context)
    private val panel: Panel = Panel()
    private val previous = Cue(-1)
    private val next = Cue(1)
    private val overlay = object : FrameLayout(context) {
        override fun focusSearch(focused: View?, direction: Int): View =
            FocusFinder.getInstance().findNextFocus(this, focused, direction) ?: panel
        override fun dispatchKeyEvent(event: KeyEvent): Boolean = key(event) || super.dispatchKeyEvent(event)
        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            if (!hasWindowFocus) retireFromTraversal()
        }
        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            retireFromTraversal()
        }
    }
    private val back = object : OnBackPressedCallback(true) {
        override fun handleOnBackStarted(backEvent: BackEventCompat) { overlay.alpha = 1f }
        override fun handleOnBackProgressed(backEvent: BackEventCompat) { overlay.alpha = 1f - backEvent.progress.coerceIn(0f, 1f) }
        override fun handleOnBackCancelled() { overlay.alpha = 1f }
        override fun handleOnBackPressed() = collapse(target)
    }
    private val focusChanged = ViewTreeObserver.OnGlobalFocusChangeListener { _, _ -> disarm() }
    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_DESTROY) close()
    }
    private val handler = Handler(Looper.getMainLooper())
    private val remove = Runnable { finish() }
    private val track = ViewTreeObserver.OnPreDrawListener {
        if (!retired && !live()) close()
        true
    }

    fun accepts(update: NativeItem): Boolean {
        val next = update.dropdown ?: return false
        if (anchor.resources.configuration.fontScale != openingFontScale ||
            !update.enabled || update.label != item.label || next.keys != model.keys || next.labels != model.labels ||
            (next.selected != published && next.selected != ownerSelection)) return false
        ownerSelection = next.selected
        return true
    }
    private var ownerSelection = target

    private fun safeFrame(output: Rect) {
        host.getWindowVisibleDisplayFrame(output)
        if (Build.VERSION.SDK_INT >= 30) {
            val insets = host.rootWindowInsets?.getInsets(WindowInsets.Type.systemBars() or
                WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            if (insets != null) {
                val window = context.getSystemService(WindowManager::class.java).currentWindowMetrics.bounds
                output.top = maxOf(output.top, window.top + insets.top)
                output.bottom = minOf(output.bottom, window.bottom - insets.bottom)
            }
        }
        output.top = maxOf(output.top, hostOrigin[1])
        output.bottom = minOf(output.bottom, hostOrigin[1] + hostHeight)
    }

    private fun live(): Boolean {
        if (retired || !anchor.isAttachedToWindow || !anchor.isEnabled || !anchor.isShown || !anchor.hasWindowFocus() ||
            overlay.parent !== host || anchor.windowToken != host.windowToken || anchor.layoutDirection != direction ||
            anchor.resources.configuration.fontScale != openingFontScale ||
            lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == false ||
            anchor.width != width || anchor.height != row || host.width != hostWidth || host.height != hostHeight) return false
        anchor.getLocationOnScreen(observed)
        if (!observed.contentEquals(anchorOrigin)) return false
        host.getLocationOnScreen(observed)
        if (!observed.contentEquals(hostOrigin)) return false
        safeFrame(frame)
        return frame == bounds
    }

    fun show() {
        ReverbAndroidRuntime.ensureLoaded()
        anchor.getLocationOnScreen(anchorOrigin)
        host.getLocationOnScreen(hostOrigin)
        safeFrame(bounds)
        available = bounds.height()
        slot = anchorOrigin[1] - bounds.top
        if (row <= 0 || width <= 0 || slot < 0 || slot + row > available || target !in 0..last ||
            lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == false) { close(); return }
        overlay.layoutDirection = direction
        overlay.accessibilityPaneTitle = item.label
        overlay.filterTouchesWhenObscured = true
        overlay.isClickable = true
        scrim.setBackgroundColor(0x8c000000.toInt())
        scrim.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        scrim.setOnClickListener { collapse(target) }
        scrim.isFocusable = false
        var outside = -1
        var outsideX = 0f
        var outsideY = 0f
        scrim.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { outside = e.getPointerId(0); outsideX = e.x; outsideY = e.y }
                MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                    if (outside != e.getPointerId(0) || moved(e, outsideX, outsideY)) outside = -1
                    if (e.actionMasked == MotionEvent.ACTION_UP && outside >= 0) { outside = -1; v.performClick() }
                }
                else -> outside = -1
            }
            true
        }
        overlay.addView(scrim, FrameLayout.LayoutParams(-1, -1))
        panel.isFocusableInTouchMode = true
        panel.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        panel.addView(previous)
        panel.addView(next)
        overlay.addView(panel, FrameLayout.LayoutParams(width, available, Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = anchorOrigin[0] - hostOrigin[0]
            topMargin = bounds.top - hostOrigin[1]
        })
        for (index in 0 until host.childCount) {
            val child = host.getChildAt(index)
            hidden[child] = child.importantForAccessibility
            child.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            if (child is ViewGroup) {
                savedFocusPolicy[child] = child.descendantFocusability
                child.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
            }
        }
        host.addView(overlay, FrameLayout.LayoutParams(-1, -1))
        panel.requestFocus()
        lifecycle?.addObserver(lifecycleObserver)
        host.findViewTreeOnBackPressedDispatcherOwner()?.onBackPressedDispatcher?.addCallback(back)
        host.viewTreeObserver.addOnPreDrawListener(track)
        host.viewTreeObserver.addOnGlobalFocusChangeListener(focusChanged)
        redraw()
        wheel.animate(target.toFloat(), 1f, 300)
    }

    private fun publish(index: Int) {
        if (index == published || retired) return
        if (!live()) { close(); return }
        rows[published]?.isSelected = false
        published = index
        rows[index]?.isSelected = true
        select(model.keys[index])
    }

    private fun step(delta: Int) {
        if (retired || closing) return
        if (!live()) { close(); return }
        resetTouch()
        val index = (target + delta).coerceIn(0, last)
        target = index
        wheel.animate(index.toFloat(), 1f, 210, end = {
            publish(index)
            if (!retired) panel.announceForAccessibility(model.labels[index])
        })
    }

    private fun collapse(index: Int) {
        if (closing || retired) return
        if (!live()) { close(); return }
        resetTouch()
        closing = true
        target = index
        publish(index)
        if (!retired) wheel.animate(index.toFloat(), 0f, 240, end = ::close)
    }

    private var armedKey = KeyEvent.KEYCODE_UNKNOWN
    private var armedView: View? = null
    private fun disarm() {
        armedView?.isPressed = false
        armedView = null
        armedKey = KeyEvent.KEYCODE_UNKNOWN
    }

    private fun key(e: KeyEvent): Boolean {
        if (retired) return true
        val down = e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0 && e.hasNoModifiers()
        return when (e.keyCode) {
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                if (down) backKey = e.keyCode
                if (e.action == KeyEvent.ACTION_UP) {
                    val accepted = backKey == e.keyCode && !e.isCanceled
                    backKey = KeyEvent.KEYCODE_UNKNOWN
                    if (accepted) collapse(if (e.keyCode == KeyEvent.KEYCODE_ESCAPE) published else target)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (down) {
                    disarm()
                    step(if (e.keyCode == KeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                }
                true
            }
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DPAD_CENTER -> {
                val focused = overlay.findFocus()
                val control = if (focused === panel) rows[target] else focused
                if (down) {
                    disarm()
                    armedView = control?.takeIf { it.isEnabled && it.isShown && it.isFocusable }
                    armedKey = e.keyCode
                    armedView?.isPressed = true
                } else if (e.action == KeyEvent.ACTION_UP) {
                    val accepted = !e.isCanceled && control != null && control === armedView && armedKey == e.keyCode &&
                        control.isPressed && control.isEnabled && control.isShown && control.isFocusable
                    disarm()
                    if (accepted) control?.performClick()
                }
                true
            }
            else -> false
        }
    }

    private val fullTop get() = maxOf(0f, slot - wheel.position * row)
    private val fullBottom get() = minOf(available.toFloat(), slot + row + (last - wheel.position) * row)
    private val revealTop get() = slot + (fullTop - slot) * wheel.reveal
    private val revealBottom get() = slot + row + (fullBottom - slot - row) * wheel.reveal

    private inner class Panel : FrameLayout(this@NativeSettingsDropdownWindow.context) {
        override fun dispatchDraw(canvas: Canvas) {
            val top = fullTop
            canvas.save()
            canvas.translate(0f, top)
            wheel.draw(canvas, width, (fullBottom - top).roundToInt(), slot - top, row, false, false) {
                canvas.save()
                canvas.translate(0f, -top)
                super.dispatchDraw(canvas)
                canvas.restore()
            }
            canvas.restore()
        }

        override fun dispatchTouchEvent(e: MotionEvent): Boolean {
            if (e.actionMasked == MotionEvent.ACTION_DOWN && (e.y < revealTop || e.y >= revealBottom)) return false
            return touch(e)
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = "android.widget.NumberPicker"
            info.isScrollable = last > 0
            info.isDismissable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_DISMISS)
            if (target > 0) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
            if (target < last) info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        }

        override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean = when {
            retired || closing -> false
            action == AccessibilityNodeInfo.ACTION_DISMISS -> { collapse(target); true }
            action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD && target < last -> { step(1); true }
            action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD && target > 0 -> { step(-1); true }
            else -> super.performAccessibilityAction(action, args)
        }
    }

    private fun redraw() {
        if (retired) return
        val position = wheel.position
        val range = mountedRows(model.keys.size, position, ceil(slot.toFloat() / row).toInt(),
            ceil((available - slot - row).toFloat() / row).toInt())
        val mounted = (range ushr 32).toInt()..range.toInt()
        val iterator = rows.iterator()
        while (iterator.hasNext()) {
            val (index, face) = iterator.next()
            if (index !in mounted) { panel.removeView(face); iterator.remove() }
        }
        for (index in mounted) {
            val face = rows.getOrPut(index) {
                settingsDropdownRow(context, style).also { face ->
                    face.bind(item.label, model.labels[index], option = false, marked = false)
                    face.contentDescription = model.labels[index]
                    face.surface(false, false, popup = true)
                    face.setOnClickListener { if (face.isFocusable && rows[index] === face) collapse(index) }
                    panel.addView(face, 0, FrameLayout.LayoutParams(-1, row, Gravity.TOP))
                }
            }
            val y = slot + (index - position) * row
            face.translationY = y
            face.isSelected = published == index
            face.isFocusable = !closing && y >= revealTop - .5f && y + row <= revealBottom + .5f
            face.importantForAccessibility = if (face.isFocusable) View.IMPORTANT_FOR_ACCESSIBILITY_YES
                else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        val up = !closing && wheel.reveal > 0f && position * row > slot + .5f
        val down = !closing && wheel.reveal > 0f && (last - position) * row > available - slot - row + .5f
        previous.place(up, up && down)
        next.place(down, up && down)
        scrim.alpha = wheel.reveal
        panel.invalidate()
    }

    private inner class Cue(private val delta: Int) : View(this@NativeSettingsDropdownWindow.context) {
        private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = this@NativeSettingsDropdownWindow.style.ink
            strokeWidth = 1.5f * resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
        }
        init {
            contentDescription = context.getString(if (delta < 0) R.string.native_dropdown_previous_option
                else R.string.native_dropdown_next_option)
            foreground = RippleDrawable(ColorStateList.valueOf(0x30888888), null, null)
            setOnClickListener { if (isEnabled && isShown) step(delta) }
        }
        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
        fun place(show: Boolean, both: Boolean) {
            val inset = style.dp(1)
            val top = ceil(revealTop).toInt() + inset
            val bottom = floor(revealBottom).toInt() - inset
            val space = bottom - top
            val targetPx = style.dp(48)
            val edge = if (both) space / 3 else maxOf(space / 3, space - targetPx)
            val lane = if (delta < 0) floor(slot + row / 3f).toInt() - top
                else bottom - ceil(slot + row * (2f / 3f)).toInt()
            val h = minOf(targetPx, edge, lane)
            isEnabled = show && h > 0
            visibility = if (isEnabled) VISIBLE else INVISIBLE
            isFocusable = isEnabled
            if (!isEnabled) { isPressed = false; return }
            val w = minOf(this@NativeSettingsDropdownWindow.width, targetPx)
            val params = layoutParams as FrameLayout.LayoutParams
            if (params.width != w || params.height != h) {
                layoutParams = FrameLayout.LayoutParams(w, h, Gravity.TOP or Gravity.LEFT)
            }
            translationX = (this@NativeSettingsDropdownWindow.width - w) / 2f
            translationY = (if (delta < 0) top else bottom - h).toFloat()
        }

        fun contains(x: Float, y: Float): Boolean = isEnabled && x >= this.x && x < this.x + width &&
            y >= this.y && y < this.y + height

        override fun onDraw(canvas: Canvas) {
            val d = resources.displayMetrics.density
            val half = minOf(3f * d, height / 3f, width / 3f)
            val inset = if (height >= 8f * d) 5f * d else (height - half) / 2
            val tip = if (delta < 0) inset else height - inset
            val end = tip - delta * half
            canvas.drawLine(width / 2f - half, end, width / 2f, tip, ink)
            canvas.drawLine(width / 2f, tip, width / 2f + half, end, ink)
        }
    }

    private var tracker: VelocityTracker? = null
    private var pointer = -1
    private var downX = 0f
    private var downY = 0f
    private var startPosition = 0f
    private var pressed: View? = null
    private var dragging = false
    private var coasting = false
    private var interruptedCoast = false
    private fun resetTouch() {
        pressed?.isPressed = false
        pressed = null
        tracker?.recycle()
        tracker = null
        pointer = -1
        dragging = false
        coasting = false
    }

    private fun moved(e: MotionEvent, x: Float, y: Float): Boolean {
        val slop = config.scaledTouchSlop
        return abs(e.x - x) > slop || abs(e.y - y) > slop || (0 until e.historySize).any {
            abs(e.getHistoricalX(it) - x) > slop || abs(e.getHistoricalY(it) - y) > slop
        }
    }

    private fun hit(x: Float, y: Float): View? {
        if (x < 0 || x >= width || y < revealTop || y >= revealBottom) return null
        if (previous.contains(x, y)) return previous
        if (next.contains(x, y)) return next
        return rows[floor((y - slot) / row + wheel.position).toInt()]
    }

    private fun dragTo(position: Float) {
        wheel.drag(position.coerceIn(0f, last.toFloat()))
        target = wheel.position.roundToInt()
        publish(target)
    }

    private fun touch(e: MotionEvent): Boolean {
        if (retired) return true
        if (!live()) { close(); return true }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                disarm()
                interruptedCoast = coasting
                resetTouch()
                if (closing) {
                    closing = false
                    wheel.animate(target.toFloat(), 1f, 300)
                    return true
                }
                pointer = e.getPointerId(0)
                downX = e.x
                downY = e.y
                startPosition = wheel.position
                if (interruptedCoast) wheel.stop()
                tracker = VelocityTracker.obtain().also { it.addMovement(e) }
                if (!interruptedCoast) {
                    pressed = hit(e.x, e.y)
                    pressed?.let {
                        it.drawableHotspotChanged(e.x - it.x, e.y - it.y)
                        it.isPressed = true
                    }
                }
            }
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                if (pointer >= 0) {
                    resetTouch()
                    step(0)
                }
            }
            MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                if (pointer < 0 || pointer != e.getPointerId(0)) return true
                tracker?.addMovement(e)
                if (moved(e, downX, downY)) {
                    pressed?.isPressed = false
                    pressed = null
                }
                val delta = downY - e.y
                if (abs(delta) > config.scaledTouchSlop || dragging) {
                    dragging = true
                    dragTo(startPosition + delta / row)
                    if (retired) return true
                }
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    val clicked = pressed?.takeIf { hit(e.x, e.y) === it && it.isPressed }
                    val fling = dragging
                    tracker?.computeCurrentVelocity(1000, config.scaledMaximumFlingVelocity.toFloat())
                    val velocity = -(tracker?.getYVelocity(pointer) ?: 0f).roundToInt()
                    resetTouch()
                    when {
                        fling -> {
                            coasting = true
                            wheel.coast(scroller, velocity, config.scaledMinimumFlingVelocity, row, last,
                                done = { coasting = false }) {
                                target = wheel.position.roundToInt()
                                publish(target)
                            }
                        }
                        interruptedCoast -> step(0)
                        clicked is Cue -> clicked.performClick()
                        clicked != null -> {
                            val index = rows.entries.firstOrNull { it.value === clicked }?.key
                            if (index != null) {
                                if (clicked.isFocusable) clicked.performClick() else collapse(index)
                            }
                        }
                    }
                }
            }
        }
        return true
    }

    // Android traverses siblings during focus/detach dispatch. Revoke input immediately
    // and remove the modal after the traversal returns.
    private fun retireFromTraversal() {
        if (retired) return
        retired = true
        wheel.stop()
        handler.post(remove)
    }

    fun close() {
        retired = true
        finish()
    }

    private var finished = false
    private fun finish() {
        if (finished) return
        finished = true
        handler.removeCallbacks(remove)
        disarm()
        wheel.stop()
        resetTouch()
        back.remove()
        lifecycle?.removeObserver(lifecycleObserver)
        if (host.viewTreeObserver.isAlive) {
            host.viewTreeObserver.removeOnPreDrawListener(track)
            host.viewTreeObserver.removeOnGlobalFocusChangeListener(focusChanged)
        }
        if (overlay.parent === host) host.removeView(overlay)
        for ((view, before) in savedFocusPolicy) {
            if (view.descendantFocusability == ViewGroup.FOCUS_BLOCK_DESCENDANTS) view.descendantFocusability = before
        }
        for ((view, before) in hidden) {
            if (view.importantForAccessibility == View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS)
                view.importantForAccessibility = before
        }
        hidden.clear()
        savedFocusPolicy.clear()
        if (host.hasWindowFocus() && anchor.isAttachedToWindow) {
            val previous = originalFocus?.takeIf { it.isEnabled && it.isShown && it.windowToken == anchor.windowToken }
            // A still-visible leaf can now sit inside a blocked focus group.
            if (previous?.requestFocus() != true && previous !== anchor && anchor.isEnabled && anchor.isShown) {
                anchor.requestFocus()
            }
        }
        terminal(this)
    }

    companion object {
        @Keep @JvmStatic private external fun mountedRows(count: Int, position: Float, above: Int, below: Int): Long
    }
}
