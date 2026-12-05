package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.SwitchMarkInspection
import android.animation.ValueAnimator
import android.view.Choreographer
import android.view.ViewParent
import android.graphics.Rect
import java.time.Duration
import org.robolectric.shadows.ShadowChoreographer
import android.app.Activity
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.BitmapShader
import android.graphics.Shader
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.CheckedTextView
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "fr")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeToggleRowTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().visible().get()
    private val parent = FrameLayout(activity)
    private val row = CheckedTextView(activity)
    private val tile = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply {
        eraseColor(0x11000000)
    }
    private val changes = mutableListOf<Boolean>()

    init {
        activity.setContentView(parent)
        parent.addView(row, FrameLayout.LayoutParams(360, 64))
        row.isFocusable = true
        row.setOnClickListener { changes += !row.isChecked }
        bind(false)
        layout()
    }

    private fun layout() {
        val decor = activity.window.decorView
        decor.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        decor.layout(0, 0, 360, 800)
    }

    // native-ui owns these CheckedTextView properties before the Reverb appearance bind.
    private fun bind(checked: Boolean, enabled: Boolean = true, density: Float = 1f,
                     track: Int = Color.BLUE, thumb: Int = Color.WHITE, grainAlpha: Int = 51) {
        row.isChecked = checked
        row.isEnabled = enabled
        row.isSelected = checked
        ReverbSwitchPorts.binding().bind(row, density, checked, enabled, track, thumb, Color.GRAY, Color.BLACK, tile, grainAlpha)
    }

    private val mark get() = requireNotNull(row.checkMarkDrawable)
    private fun key(action: Int) = row.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ENTER))
    private fun touch(action: Int) {
        val event = MotionEvent.obtain(1L, 2L, action, 16f, 16f, 0)
        try { row.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    private fun activate() = row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)

    @Test
    fun oneVisibleSwitchNodeReadsBoundLabelSummaryStateAndRequestsOppositeValue() {
        row.text = "Mode automatique\nPermission requise"
        bind(true)
        val node = row.createAccessibilityNodeInfo()
        assertTrue(node.isVisibleToUser)
        assertEquals("android.widget.Switch", node.className)
        assertTrue(node.isChecked && node.isCheckable && node.isEnabled)
        assertEquals(0, node.childCount)
        assertEquals(row.text.toString(), node.text.toString())
        assertEquals("Activé", node.stateDescription.toString())
        assertEquals("Changer", androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node).roleDescription.toString())
        assertTrue(activate())
        assertTrue(row.isChecked)
        row.text = "Mode automatique"
        bind(false)
        val next = row.createAccessibilityNodeInfo()
        assertEquals("Mode automatique", next.text.toString())
        assertEquals("Désactivé", next.stateDescription.toString())
        assertFalse(next.isChecked)
        assertTrue(activate())
        assertEquals(listOf(false, true), changes)
    }

    @Test fun samePhysicalMarkRebindsLocalizedDelegateWithoutReplacingRippleOrLeaf() {
        // Initial bind is unchecked and settled. Change only the resource port, not the target.
        val installed = mark
        val ripple = row.background
        assertFalse(SwitchMarkInspection.pending(mark))
        val alternate = app.smallthingz.nativecomponents.reverb.SwitchBinding(
            R.string.state_on, R.string.state_off, R.string.switch_role)
        alternate.bind(row, 1f, false, true, Color.BLUE, Color.WHITE, Color.GRAY, Color.BLACK, tile, 51)
        assertSame(installed, mark)
        assertSame(ripple, row.background)
        assertFalse(SwitchMarkInspection.pending(mark))
        val node = row.createAccessibilityNodeInfo()
        assertFalse(node.isChecked)
        assertEquals(row.resources.getString(R.string.switch_role), node.stateDescription.toString())
        assertEquals(row.resources.getString(R.string.state_on),
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node).roleDescription.toString())
        bind(false)
        assertSame(installed, mark)
        assertSame(ripple, row.background)
        assertFalse(SwitchMarkInspection.pending(mark))
        val restored = row.createAccessibilityNodeInfo()
        assertEquals(row.resources.getString(R.string.state_off), restored.stateDescription.toString())
        assertEquals(row.resources.getString(R.string.switch_role),
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(restored).roleDescription.toString())
    }

    /** SDK35 sandbox only: inspect waiting records, not the callback list extracted for dispatch. */
    private fun queuedFrames(clock: Choreographer, action: Any): Int {
        fun field(obj: Any, name: String): Any? =
            obj.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(obj)
        var count = 0
        for (queue in field(clock, "mCallbackQueues") as Array<*>) {
            var entry = field(requireNotNull(queue), "mHead")
            while (entry != null) {
                if (field(entry, "action") === action) count++
                entry = field(entry, "next")
            }
        }
        return count
    }

    @Test fun parentRebindDuringFrameLeavesExactlyOneMarkCallback() {
        val clock = Choreographer.getInstance()
        val main = shadowOf(Looper.getMainLooper())
        val previousDelay = ShadowChoreographer.getFrameDelay()
        val previousPaused = ShadowChoreographer.isPaused()
        val oldScale = ValueAnimator.getDurationScale()
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        var onDamage: (() -> Unit)? = null
        val container = object : FrameLayout(activity) {
            override fun onDescendantInvalidated(child: View, target: View) {
                onDamage?.invoke()
                super.onDescendantInvalidated(child, target)
            }
            @Suppress("DEPRECATION")
            override fun invalidateChildInParent(location: IntArray, dirty: Rect): ViewParent? {
                onDamage?.invoke()
                return super.invalidateChildInParent(location, dirty)
            }
        }
        val bitmap = Bitmap.createBitmap(360, 64, Bitmap.Config.ARGB_8888)
        val installed = mark
        var rebound = 0
        var waiting = -1
        val inspect = Choreographer.FrameCallback {
            assertTrue(installed.javaClass.getDeclaredMethod("moving").apply { isAccessible = true }
                .invoke(installed) as Boolean)
            waiting = queuedFrames(clock, installed)
        }
        try {
            ShadowChoreographer.setFrameDelay(Duration.ofMillis(16))
            ShadowChoreographer.setPaused(true)
            setScale.invoke(null, 1f)
            parent.removeView(row)
            parent.addView(container, FrameLayout.LayoutParams(360, 64))
            container.addView(row, FrameLayout.LayoutParams(360, 64))
            layout()
            assertTrue(row.isAttachedToWindow && row.isShown)
            assertSame(row, installed.callback)
            bind(true)
            // Establish drawn, nonempty drawable bounds after the initial bind invalidation.
            row.draw(Canvas(bitmap))
            assertFalse(installed.bounds.isEmpty)
            assertEquals(1, queuedFrames(clock, installed))
            onDamage = {
                if (Thread.currentThread().stackTrace.any { it.className == installed.javaClass.name &&
                        it.methodName.endsWith("doFrame") }) {
                    onDamage = null
                    rebound++
                    bind(false)
                    assertSame(installed, mark)
                    assertTrue(SwitchMarkInspection.pending(mark))
                }
            }
            // Same dispatch, after the installed mark. The waiting queue now holds the NEXT frame.
            clock.postFrameCallback(inspect)
            main.idleFor(Duration.ofMillis(17))
            assertEquals("no synchronous same-mark parent rebind", 1, rebound)
            assertEquals("duplicate or absent waiting callback", 1, waiting)
            assertTrue(SwitchMarkInspection.pending(mark))
            container.removeView(row)
            assertFalse(SwitchMarkInspection.pending(installed))
            assertEquals(0, queuedFrames(clock, installed))
            main.idleFor(Duration.ofMillis(32))
            assertEquals(0, queuedFrames(clock, installed))
        } finally {
            onDamage = null
            clock.removeFrameCallback(inspect)
            if (row.parent === container) container.removeView(row)
            bitmap.recycle()
            ShadowChoreographer.setFrameDelay(previousDelay)
            ShadowChoreographer.setPaused(previousPaused)
            setScale.invoke(null, oldScale)
        }
    }

    @Test fun cancelDisableDetachAndReattachAdmitOnlyFreshInput() {
        touch(MotionEvent.ACTION_DOWN)
        touch(MotionEvent.ACTION_CANCEL)
        touch(MotionEvent.ACTION_UP)
        assertTrue(key(KeyEvent.ACTION_DOWN))
        bind(false, enabled = false)
        key(KeyEvent.ACTION_UP)
        assertFalse(activate())
        row.isEnabled = true
        val disabled = row.createAccessibilityNodeInfo()
        assertFalse(disabled.isEnabled)
        assertFalse(disabled.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
        assertFalse(activate())
        bind(false)
        key(KeyEvent.ACTION_UP)
        assertTrue(key(KeyEvent.ACTION_DOWN))
        parent.removeView(row)
        assertFalse(activate())
        key(KeyEvent.ACTION_UP)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(changes.isEmpty())
        parent.addView(row)
        layout()
        assertTrue(key(KeyEvent.ACTION_DOWN))
        assertTrue(key(KeyEvent.ACTION_UP))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(true), changes)
    }

    @Test
    fun detachSettlesNewPaletteAndReattachKeepsSizedMarkUntilNextBind() {
        val initial = mark
        val ripple = row.background
        bind(false)
        assertFalse(row.isLayoutRequested)
        bind(true, track = Color.RED, thumb = Color.YELLOW, grainAlpha = 128)
        assertTrue(SwitchMarkInspection.pending(mark))
        parent.removeView(row)
        assertFalse(SwitchMarkInspection.pending(mark))
        val image = Bitmap.createBitmap(52, 32, Bitmap.Config.ARGB_8888)
        try {
            mark.setBounds(0, 0, 52, 32)
            mark.draw(Canvas(image))
            val reference = Bitmap.createBitmap(52, 32, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(reference)
                val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG or Paint.FILTER_BITMAP_FLAG)
                val grain = Paint(fill).apply {
                    shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
                    alpha = 128
                }
                fun rounded(left: Float, top: Float, right: Float, bottom: Float, radius: Float, color: Int) {
                    fill.color = color
                    canvas.drawRoundRect(left, top, right, bottom, radius, radius, fill)
                    canvas.drawRoundRect(left, top, right, bottom, radius, radius, grain)
                }
                rounded(0f, 0f, 52f, 32f, 16f, Color.RED)
                rounded(24f, 4f, 48f, 28f, 12f, Color.YELLOW)
                // Compare the same local coordinates so dithering has the same phase.
                assertEquals(reference.getPixel(7, 16), image.getPixel(7, 16))
                assertEquals(reference.getPixel(36, 16), image.getPixel(36, 16))
            } finally { reference.recycle() }
            parent.addView(row)
            bind(true, track = Color.RED, thumb = Color.YELLOW, grainAlpha = 128)
            assertFalse(SwitchMarkInspection.pending(mark))
            assertSame(initial, mark)
            assertSame(ripple, row.background)
            bind(false, density = 2f)
            assertEquals(104, mark.intrinsicWidth)
            assertEquals(64, mark.intrinsicHeight)
            assertEquals(48, SwitchMarkInspection.diameter(mark))
            assertTrue(changes.isEmpty())
        } finally { image.recycle() }
    }
}
