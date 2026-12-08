package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeConfirmationWindow
import android.content.Intent
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentDialog
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeConfirmationWindowTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Test fun inertClearPresentationUpdatesTheMountedWindowOnlyForTheSameOwnerAndOperation() {
        // No Home/service instance. Only immutable presentation snapshots are supplied to the Window.
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            lateinit var renderer: NativeConfirmationWindow
            lateinit var first: ComponentDialog
            lateinit var bar: android.widget.ProgressBar
            lateinit var button: Button
            data class Owner(val key: Int)
            val owner = Owner(7)
            val status = BufferClearStatus(41L, ReverbService.BufferSlot.ONE_SHOT, BufferClearPhase.STARTING)
            fun dialog() = NativeConfirmationWindow::class.java.getDeclaredField("dialog").run {
                isAccessible = true; get(renderer) as ComponentDialog
            }
            fun views(v: android.view.View): Sequence<android.view.View> = sequence {
                yield(v)
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount) yieldAll(views(v.getChildAt(i)))
            }
            fun checkSheet(d: ComponentDialog, sheet: NativeConfirmationSheet, fraction: Float?) {
                val payload = requireNotNull(sheet.clearProgress)
                val children = views(requireNotNull(d.window).decorView).toList()
                val text = children.filterIsInstance<android.widget.TextView>().filter { it.isShown }.map { it.text.toString() }
                for (expected in listOf(sheet.title, sheet.message, payload.note, sheet.actions.single().label))
                    assertTrue("Missing visible text: $expected", expected in text)
                val progress = children.filterIsInstance<android.widget.ProgressBar>().single()
                assertTrue(progress.isAttachedToWindow && progress.isShown)
                assertEquals(fraction == null, progress.isIndeterminate)
                val node = progress.createAccessibilityNodeInfo()
                try {
                    assertEquals("android.widget.ProgressBar", node.className.toString())
                    assertEquals(payload.stateDescription,
                        androidx.core.view.accessibility.AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString())
                    if (fraction == null) assertNull(node.rangeInfo) else {
                        val range = requireNotNull(node.rangeInfo)
                        assertEquals(android.view.accessibility.AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT, range.type)
                        assertEquals(0f, range.min, 0f)
                        assertEquals(1f, range.max, 0f)
                        assertEquals(fraction, range.current, 0f)
                    }
                } finally { node.recycle() }
                assertFalse(sheet.admits(sheet.dismissId))
                assertEquals(sheet.actions.single().enabled, children.filterIsInstance<Button>().single().isEnabled)
            }
            try {
                scenario.onActivity { activity ->
                    renderer = NativeConfirmationWindow(activity, confirmationWindowResources) { error("Unexpected action") }
                    renderer.bind(requireNotNull(status.toHomeClearProgress(activity, owner)), false)
                    first = dialog()
                }
                awaitFocus(first)
                scenario.onActivity { activity ->
                    val root = requireNotNull(first.window).decorView
                    checkSheet(first, requireNotNull(status.toHomeClearProgress(activity, owner)), null)
                    bar = views(root).filterIsInstance<android.widget.ProgressBar>().single()
                    button = views(root).filterIsInstance<Button>().single()
                    assertTrue(button.requestFocusFromTouch())
                    val running = status.copy(phase = BufferClearPhase.RUNNING, totalBytes = 997L, remainingBytes = 846L)
                    val next = requireNotNull(running.toHomeClearProgress(activity, owner))
                    renderer.bind(next, false)
                    assertSame(first, dialog())
                    assertSame(bar, views(root).filterIsInstance<android.widget.ProgressBar>().single())
                    assertSame(button, views(root).filterIsInstance<Button>().single())
                    assertSame(button, root.findFocus())
                    checkSheet(first, next, (151.0 / 997.0).toFloat())
                    val ending = running.copy(phase = BufferClearPhase.CANCELLING, remainingBytes = 701L)
                    val last = requireNotNull(ending.toHomeClearProgress(activity, owner))
                    renderer.bind(last, false)
                    assertSame(first, dialog())
                    assertSame(bar, views(root).filterIsInstance<android.widget.ProgressBar>().single())
                    assertSame(button, views(root).filterIsInstance<Button>().single())
                    checkSheet(first, last, (296.0 / 997.0).toFloat())
                    assertFalse(button.isEnabled)
                    // Equal owner value and identical counts/phase/operation, but not the same owner.
                    val replacement = owner.copy()
                    assertNotSame(owner, replacement)
                    renderer.bind(requireNotNull(ending.toHomeClearProgress(activity, replacement)), false)
                    assertNotSame(first, dialog())
                    assertFalse(first.isShowing)
                    assertTrue(dialog().isShowing)
                }
            } finally { scenario.onActivity { renderer.close() } }
        }
    }

    @Test fun registeredSettledClearIndicatorWindowStrip() {
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getArguments().getString("clearProgressPair") == "1" &&
            android.os.Build.VERSION.SDK_INT >= 34)
        androidx.test.core.app.ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            lateinit var owner: NativeConfirmationWindow
            lateinit var dialog: ComponentDialog
            lateinit var bar: android.widget.ProgressBar
            fun bars(v: android.view.View): Sequence<android.widget.ProgressBar> = sequence {
                if (v is android.widget.ProgressBar) yield(v)
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount) yieldAll(bars(v.getChildAt(i)))
            }
            scenario.onActivity { activity ->
                owner = NativeConfirmationWindow(activity, confirmationWindowResources) { error("Unexpected action") }
            }
            try {
                scenario.onActivity { activity ->
                    val model = BufferClearStatus(73L, ReverbService.BufferSlot.ONE_SHOT, BufferClearPhase.RUNNING,
                        totalBytes = 8L, remainingBytes = 5L)
                    owner.bind(requireNotNull(model.toHomeClearProgress(activity, Any())), false)
                    dialog = NativeConfirmationWindow::class.java.getDeclaredField("dialog").run {
                        isAccessible = true; get(owner) as ComponentDialog
                    }
                }
                awaitFocus(dialog)
                val frameDone = java.util.concurrent.CountDownLatch(1)
                val frame = Runnable { frameDone.countDown() }
                val w = requireNotNull(dialog.window)
                val decor = w.decorView
                scenario.onActivity {
                    bar = bars(decor).single()
                    assertTrue(decor.isHardwareAccelerated && bar.isHardwareAccelerated && !w.isWideColorGamut)
                    decor.viewTreeObserver.registerFrameCommitCallback(frame)
                    decor.invalidate()
                }
                try { assertTrue(frameDone.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
                finally { scenario.onActivity { decor.viewTreeObserver.unregisterFrameCommitCallback(frame) } }
                fun xy(v: android.view.View) = IntArray(2).also(v::getLocationInWindow)
                fun origin(): List<Int> {
                    val a = IntArray(2).also(decor::getLocationOnScreen)
                    val b = xy(decor)
                    return listOf(a[0]-b[0], a[1]-b[1])
                }
                fun bounds(v: android.view.View): android.graphics.Rect {
                    val a = xy(v)
                    return android.graphics.Rect(a[0], a[1], a[0]+v.width, a[1]+v.height)
                }
                fun visible(v: android.view.View) = android.graphics.Rect().also {
                    assertTrue(v.isAttachedToWindow && v.isShown && v.getLocalVisibleRect(it))
                    assertEquals(android.graphics.Rect(0,0,v.width,v.height), it)
                }
                fun json(r: android.graphics.Rect) = org.json.JSONArray(listOf(r.left,r.top,r.right,r.bottom))
                val sampleId = java.util.UUID.randomUUID().toString()
                fun record(type: String) = org.json.JSONObject().put("schema","reverb.clearProgress.windowStrip.v1")
                    .put("sampleId",sampleId).put("layer","candidate").put("record",type)
                lateinit var barRect: android.graphics.Rect
                lateinit var strip: android.graphics.Rect
                lateinit var decorRect: android.graphics.Rect
                lateinit var screen: List<Int>
                lateinit var header: org.json.JSONObject
                scenario.onActivity {
                    val cf = bar.resources.configuration
                    assertEquals(160, cf.densityDpi)
                    assertEquals(1f, cf.fontScale, 0f)
                    assertEquals("en-US", cf.locales.toLanguageTags())
                    assertEquals(android.content.res.Configuration.UI_MODE_NIGHT_NO,
                        cf.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    assertEquals(android.view.View.LAYOUT_DIRECTION_LTR,bar.layoutDirection)
                    visible(bar)
                    barRect = bounds(bar)
                    val column = bar.parent as android.view.ViewGroup
                    assertEquals(column.width-column.paddingLeft-column.paddingRight,bar.width)
                    assertEquals(4,bar.height)
                    assertEquals(bar.measuredWidth,bar.width)
                    assertEquals(bar.measuredHeight,bar.height)
                    strip = android.graphics.Rect(barRect).apply { top--; bottom++ }
                    decorRect = bounds(decor)
                    assertTrue(decorRect.contains(strip))
                    screen = origin()
                    val node = bar.createAccessibilityNodeInfo()
                    try {
                        assertFalse(bar.isIndeterminate)
                        val range = requireNotNull(node.rangeInfo)
                        assertEquals(android.view.accessibility.AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,range.type)
                        assertEquals(0f,range.min,0f); assertEquals(1f,range.max,0f); assertEquals(.375f,range.current,0f)
                        assertTrue(bar.isScreenReaderFocusable && node.isScreenReaderFocusable)
                        assertEquals(android.view.View.IMPORTANT_FOR_ACCESSIBILITY_YES,bar.importantForAccessibility)
                        assertFalse(bar.isFocusable || bar.isClickable || node.isClickable)
                        assertFalse(node.actionList.any { it.id == android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK ||
                            it.id == android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id })
                        header = record("header").put("api",android.os.Build.VERSION.SDK_INT).put("build",android.os.Build.FINGERPRINT)
                            .put("densityDpi",cf.densityDpi).put("fontScale",cf.fontScale.toDouble()).put("localeTags",cf.locales.toLanguageTags())
                            .put("direction",bar.layoutDirection).put("light",true).put("decorSize",org.json.JSONArray(listOf(decor.width,decor.height)))
                            .put("windowOriginScreen",org.json.JSONArray(screen)).put("barWindow",json(barRect)).put("stripWindow",json(strip))
                            .put("width",strip.width()).put("height",strip.height()).put("fraction",range.current.toDouble())
                            .put("rangeType",range.type).put("rangeMin",range.min.toDouble()).put("rangeMax",range.max.toDouble())
                            .put("wordCount",strip.width()*strip.height())
                    } finally { node.recycle() }
                }
                val image = android.graphics.Bitmap.createBitmap(strip.width(),strip.height(),android.graphics.Bitmap.Config.ARGB_8888)
                val refs = java.util.concurrent.atomic.AtomicInteger(1)
                fun release() { if (refs.decrementAndGet() == 0) image.recycle() }
                val done = java.util.concurrent.CountDownLatch(1)
                var result = android.view.PixelCopy.ERROR_UNKNOWN
                try {
                    scenario.onActivity {
                        refs.incrementAndGet()
                        try {
                            android.view.PixelCopy.request(w,strip,image,{
                                result = it; release(); done.countDown()
                            },android.os.Handler(android.os.Looper.getMainLooper()))
                        } catch (failure: Throwable) { release(); throw failure }
                    }
                    assertTrue(done.await(5,java.util.concurrent.TimeUnit.SECONDS))
                    assertEquals(android.view.PixelCopy.SUCCESS,result)
                    scenario.onActivity {
                        assertTrue(dialog.isShowing && decor.hasWindowFocus())
                        assertSame(bar,bars(decor).single()); visible(bar)
                        assertEquals(barRect,bounds(bar)); assertEquals(decorRect,bounds(decor)); assertEquals(screen,origin())
                    }
                    val words = IntArray(image.width*image.height)
                    image.getPixels(words,0,image.width,0,0,image.width,image.height)
                    assertTrue("Nonopaque strip",words.all { android.graphics.Color.alpha(it) == 255 })
                    fun log(obj: org.json.JSONObject) { android.util.Log.i("ClearProgressPair",obj.toString()) }
                    log(header)
                    for (row in 0 until image.height) for (offset in 0 until image.width step 96) {
                        val count = minOf(96,image.width-offset)
                        val start = row*image.width+offset
                        log(record("chunk").put("row",row).put("offset",offset).put("count",count)
                            .put("argb",org.json.JSONArray(words.slice(start until start+count))))
                    }
                    log(record("end").put("wordCount",words.size))
                } finally { release() }
            } finally { scenario.onActivity { owner.close() } }
        }
    }

    private fun awaitFocus(dialog: ComponentDialog) {
        val deadline = SystemClock.uptimeMillis() + 5000
        do {
            var focused = false
            runOnDeviceMain { focused = dialog.window?.decorView?.hasWindowFocus() == true }
            if (focused) return
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        fail("Dialog did not acquire window focus")
    }

    @Test
    fun acceptedAnimatedBackCannotRetireOrRearmReplacementSheet() {
        org.junit.Assume.assumeTrue("Requires an animated dismissal", android.animation.ValueAnimator.areAnimatorsEnabled())
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val cancel = NativeItem("cancel", "Cancel")
        val confirm = NativeItem("confirm", "Confirm")
        val first = NativeConfirmationSheet("First", "Review first", listOf(cancel, confirm),
            cancel.id, animateDismiss = true)
        val replacement = first.copy(title = "Replacement", actions = listOf(cancel, confirm.copy(enabled = false)),
            animateDismiss = false)
        val callbacks = mutableListOf<String>()
        val rebound = java.util.concurrent.CountDownLatch(1)
        lateinit var owner: NativeConfirmationWindow
        owner = NativeConfirmationWindow(activity, confirmationWindowResources) { id ->
            callbacks += id
            if (callbacks.size == 1 && id == cancel.id) {
                owner.bind(replacement, false)
                rebound.countDown()
            }
            true
        }
        // Same physical-dialog observation seam as the existing mounted selector.
        fun mounted() = NativeConfirmationWindow::class.java.getDeclaredField("dialog").run {
            isAccessible = true
            get(owner) as app.smallthingz.nativecomponents.reverb.NativeConfirmationDialog
        }
        lateinit var original: app.smallthingz.nativecomponents.reverb.NativeConfirmationDialog
        lateinit var staleCancel: () -> Unit
        lateinit var next: ComponentDialog
        try {
            runOnDeviceMain {
                owner.bind(first, false)
                original = mounted()
            }
            awaitFocus(original)
            runOnDeviceMain {
                staleCancel = requireNotNull(original.requestCancel)
                original.onBackPressedDispatcher.onBackPressed()
                // Back commits the exit now; dispatch belongs to its completion, not entry.
                assertTrue(callbacks.isEmpty())
            }
            assertTrue("Animated dismissal did not dispatch", rebound.await(5, java.util.concurrent.TimeUnit.SECONDS))
            runOnDeviceMain {
                next = mounted()
                assertNotSame(original, next)
                assertFalse(original.isShowing)
                assertTrue(next.isShowing)
            }
            awaitFocus(next)
            runOnDeviceMain {
                val footer = requireNotNull(next.findViewById<FrameLayout>(R.id.confirm_actions))
                val disabled = footer.getChildAt(1) as Button
                assertFalse(disabled.isEnabled)
                // The old and new sheets both admit cancel: an ID-only check would accept this.
                staleCancel()
                disabled.performClick()
                assertEquals(listOf(cancel.id), callbacks)
                assertTrue(next.isShowing)
                next.onBackPressedDispatcher.onBackPressed()
                assertEquals(listOf(cancel.id, cancel.id), callbacks)
                assertFalse(next.isShowing)
            }
        } finally {
            runOnDeviceMain { owner.close(); activity.finish() }
        }
    }

    @Test
    fun bottomWindowRequiresFocusAndRetriesRejectedActionsBeforeDismissal() {
        val context = instrumentation.targetContext
        val activity = instrumentation.startActivitySync(Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        val calls = mutableListOf<String>()
        var accept = false
        lateinit var shown: ComponentDialog
        var duringDispatch: (() -> Unit)? = null
        val owner = NativeConfirmationWindow(activity, confirmationWindowResources) { id ->
            calls += id
            // Back during the synchronous owner callback cannot dispatch again.
            shown.onBackPressedDispatcher.onBackPressed()
            duringDispatch?.invoke()
            accept
        }
        val clear = NativeItem("clear", "Clear buffer")
        val cancel = NativeItem("cancel", "Cancel")
        val sheet = NativeConfirmationSheet("Clear loop?", "All loop audio will be cleared.",
            listOf(cancel, clear), cancel.id, clear.id)
        fun currentDialog() = NativeConfirmationWindow::class.java.getDeclaredField("dialog").run {
            isAccessible = true
            get(owner) as ComponentDialog
        }
        fun open() {
            runOnDeviceMain {
                owner.bind(sheet, false)
                shown = currentDialog()
            }
            awaitFocus(shown)
        }
        fun outside() {
            val touch = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, -32f, -32f, 0)
            try { shown.dispatchTouchEvent(touch) } finally { touch.recycle() }
        }
        var cover: ComponentDialog? = null
        try {
            open()
            lateinit var positive: Button
            runOnDeviceMain {
                val window = requireNotNull(shown.window)
                assertNotSame(activity.window, window)
                assertEquals(Gravity.BOTTOM, window.attributes.gravity and Gravity.VERTICAL_GRAVITY_MASK)
                assertEquals(WindowManager.LayoutParams.WRAP_CONTENT, window.attributes.height)
                assertEquals(.32f, window.attributes.dimAmount, .01f)
                positive = requireNotNull(shown.findViewById<FrameLayout>(R.id.confirm_actions)).getChildAt(1) as Button
                assertEquals(clear.label, positive.text.toString())
                cover = ComponentDialog(activity).also { it.show() }
            }
            awaitFocus(requireNotNull(cover))
            runOnDeviceMain {
                assertFalse(shown.window!!.decorView.hasWindowFocus())
                positive.performClick()
                shown.cancel()
                assertTrue(calls.isEmpty())
                cover?.dismiss()
            }
            awaitFocus(shown)
            runOnDeviceMain {
                positive.performClick()
                assertEquals(listOf("clear"), calls)
                assertTrue(shown.isShowing)
                accept = true
                positive.performClick()
                assertFalse(shown.isShowing)
                positive.performClick()
                shown.cancel()
                assertEquals(listOf("clear", "clear"), calls)
            }
            open()
            runOnDeviceMain {
                positive.performClick()
                assertEquals(2, calls.size)
                accept = false
                outside()
                assertTrue(shown.isShowing)
                assertEquals(listOf("clear", "clear", "cancel"), calls)
                shown.onBackPressedDispatcher.onBackPressed()
                assertTrue(shown.isShowing)
                accept = true
                outside()
                assertFalse(shown.isShowing)
                shown.cancel()
                assertEquals(listOf("clear", "clear", "cancel", "cancel", "cancel"), calls)
            }
            open()
            runOnDeviceMain {
                shown.onBackPressedDispatcher.onBackPressed()
                assertFalse(shown.isShowing)
                assertEquals(6, calls.size)
            }
            open()
            val original = shown
            lateinit var originalButton: Button
            runOnDeviceMain {
                owner.bind(sheet.copy(), false)
                assertSame(original, currentDialog())
                originalButton = requireNotNull(shown.findViewById<FrameLayout>(R.id.confirm_actions)).getChildAt(1) as Button
                duringDispatch = { owner.bind(sheet.copy(message = "Another loop"), false) }
                originalButton.performClick()
                duringDispatch = null
                shown = currentDialog()
                assertNotSame(original, shown)
                assertFalse(original.isShowing)
                assertTrue(shown.isShowing)
            }
            awaitFocus(shown)
            runOnDeviceMain {
                originalButton.performClick()
                original.cancel()
                assertEquals(7, calls.size)
                accept = false
                shown.cancel()
                assertTrue(shown.isShowing)
                assertTrue(shown.window!!.decorView.hasWindowFocus())
                accept = true
                shown.cancel()
                assertFalse(shown.isShowing)
                assertEquals(listOf("clear", "cancel", "cancel"), calls.takeLast(3))
            }
        } finally {
            runOnDeviceMain { cover?.dismiss(); owner.close(); activity.finish() }
        }
    }
}
