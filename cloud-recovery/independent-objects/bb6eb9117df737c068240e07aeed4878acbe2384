package app.smallthingz.reverb

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Rect
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.Locale
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeOnboardingPermissionButtonWrapTest {
    @Test fun frenchOverlayCaptionWrapsWithinOriginalActionBounds() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        val french = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
            setLocale(Locale.FRENCH)
        })
        val label = french.getString(R.string.onboarding_restart_resume_title)
        val detail = french.getString(R.string.onboarding_restart_resume_body)
        val caption = "$label\n$detail"
        val id = "permission.OVERLAY"
        val actions = mutableListOf<String>()
        var requests = 0
        lateinit var host: FrameLayout
        var window: NativeReverbWindow? = null
        fun buttons(view: View): Sequence<Button> = sequence {
            if (view is Button) yield(view)
            if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(buttons(view.getChildAt(index)))
        }
        fun row() = buttons(host).single { it.text.toString() == caption }
        try {
            runOnDeviceMain {
                val english = activity.createConfigurationContext(Configuration(activity.resources.configuration).apply {
                    setLocale(Locale.ENGLISH)
                })
                assertNotEquals(english.getString(R.string.onboarding_restart_resume_title), label)
                assertNotEquals(english.getString(R.string.onboarding_restart_resume_body), detail)
                val form = NativeFormEntries(french.getString(R.string.onboarding_permissions_title)).apply {
                    restartPermission(french, granted = false, ready = true) { requests++ }
                }
                val page = form.page()
                assertEquals(id, page.items.single().id)
                val empty = NativePage("", emptyList())
                val pager = NativeOnboardingPagerModel(listOf(page, empty, empty), emptyList(), currentPage = 0,
                    offsetFraction = 0f, settledPage = 0, targetPage = null, moving = false, visible = true,
                    vertical = listOf(0, 0, 0), enabled = true, onPosition = { _, _, _, _ -> }, onVertical = { _, _ -> })
                val density = activity.resources.displayMetrics.density
                host = FrameLayout(activity)
                activity.setContentView(FrameLayout(activity).apply {
                    addView(host, FrameLayout.LayoutParams((280 * density).roundToInt(), (320 * density).roundToInt()))
                })
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { key, value ->
                    actions += key
                    form.action(key, value)
                    true
                }
                window!!.setStarted(true)
                window!!.present("onboarding", page.copy(onboardingPager = pager))
            }
            instrumentation.waitForIdleSync()
            lateinit var screenBounds: Rect
            fun tap(x: Int) {
                val origin = IntArray(2).also(host::getLocationOnScreen)
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now, action, x - origin[0] + .5f,
                        screenBounds.centerY() - origin[1] + .5f, 0)
                    try { host.dispatchTouchEvent(event) } finally { event.recycle() }
                }
            }
            runOnDeviceMain {
                val button = row()
                val density = host.resources.displayMetrics.density
                val margin = (16 * density).roundToInt()
                val viewport = requireNotNull(host.findViewWithTag<View>("onboarding.page.0"))
                assertEquals(viewport.width - 2 * margin, button.width)
                assertEquals(((88 * density).roundToInt() * host.resources.configuration.fontScale.coerceAtLeast(1f)).roundToInt(),
                    button.height)
                val layout = requireNotNull(button.layout)
                assertEquals(button.width - button.compoundPaddingLeft - button.compoundPaddingRight, layout.width)
                assertEquals(caption, layout.text.toString())
                val detailLine = layout.getLineForOffset(label.length + 1)
                assertEquals(label.length + 1, layout.getLineStart(detailLine))
                assertTrue("The detail must soft-wrap after the explicit newline", layout.lineCount > detailLine + 1)
                assertEquals(caption.length, layout.getLineEnd(layout.lineCount - 1))
                for (line in 0 until layout.lineCount) {
                    assertEquals(0, layout.getEllipsisCount(line))
                    assertTrue(layout.getLineMax(line) <= layout.width + 1f)
                }
                val pos = IntArray(2).also(button::getLocationOnScreen)
                screenBounds = Rect(pos[0], pos[1], pos[0] + button.width, pos[1] + button.height)
                val node = button.createAccessibilityNodeInfo()
                try {
                    assertTrue(node.isVisibleToUser && node.isEnabled && node.isClickable)
                    assertEquals(Button::class.java.name, node.className.toString())
                    assertEquals(caption, node.text.toString())
                    assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                    val accessible = Rect()
                    node.getBoundsInScreen(accessible)
                    assertEquals(screenBounds, accessible)
                } finally { node.recycle() }
                tap(screenBounds.left - 1)
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                assertTrue(actions.isEmpty())
                assertEquals(0, requests)
                tap(screenBounds.left)
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                assertEquals(listOf(id), actions)
                assertEquals(1, requests)
            }
        } finally {
            runOnDeviceMain { try { window?.close() } finally { activity.finish() } }
        }
    }
}
