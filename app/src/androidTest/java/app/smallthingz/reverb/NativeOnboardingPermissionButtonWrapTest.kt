package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeFormEntries

import app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerModel

import app.smallthingz.nativecomponents.reverb.grantedOnboardingPermissionRows
import app.smallthingz.reverb.nativeui.OnboardingPermissionStatus
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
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
                val form = NativeFormEntries(french.getString(R.string.onboarding_permissions_title), NativePage).apply {
                    restartPermission(french, granted = false, ready = true) { requests++ }
                }
                val page = form.page()
                assertEquals(id, page.items.single().id)
                val empty = NativePage("", emptyList())
                val pager = NativeOnboardingPagerModel<NativePage, NativeItem>(listOf(page, empty, empty), emptyList(), currentPage = 0,
                    offsetFraction = 0f, settledPage = 0, targetPage = null, moving = false, visible = true,
                    vertical = listOf(0, 0, 0), enabled = true, onPosition = { _, _, _, _, _ -> }, onVertical = { _, _ -> })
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

    @Test fun grantedMicrophoneProjectsPassiveNodeOnlyUntilNextPublication() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        lateinit var host: FrameLayout
        var window: NativeReverbWindow? = null
        val allowed = activity.getString(R.string.onboarding_allowed)
        val mic = activity.getString(R.string.onboarding_microphone_title)
        val detail = activity.getString(R.string.onboarding_microphone_body)
        val notification = activity.getString(R.string.onboarding_notifications_title)
        val battery = activity.getString(R.string.onboarding_background_title)
        fun faces(v: View): Sequence<Button> = sequence {
            if (v is Button) yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(faces(v.getChildAt(i)))
        }
        fun body() = requireNotNull(host.findViewWithTag<View>("onboarding.page.0"))
        fun face(title: String) = faces(body()).single { it.text.toString().substringBefore('\n') == title }
        lateinit var grantedPage: NativePage
        fun awaitPlaced() {
            val until = SystemClock.uptimeMillis() + 5000
            do {
                instrumentation.waitForIdleSync()
                var ready = false
                runOnDeviceMain {
                    val pager = host.findViewWithTag<app.smallthingz.nativecomponents.reverb.NativeOnboardingPagerViewport>("onboarding.pager")
                    val viewport = host.findViewWithTag<View>("onboarding.page.0")
                    val leaf = viewport?.let { faces(it).firstOrNull { b -> b.text.toString().substringBefore('\n') == mic } }
                    ready = pager != null && pager.currentPage == 0 && pager.settledPage == 0 &&
                        pager.currentPageOffsetFraction == 0f && leaf != null && leaf.isAttachedToWindow &&
                        leaf.isShown && leaf.hasWindowFocus() && leaf.width > 0 && leaf.height > 0 && !leaf.isLayoutRequested
                }
                if (ready) return
            } while (SystemClock.uptimeMillis() < until)
            fail("Permission page 0 did not settle with a shown, window-focused microphone row")
        }
        fun publish(granted: Boolean) {
            val status = OnboardingPermissionStatus(granted, false, false, false, false,
                false, false, false, true, overlayAllowed = true)
            val form = NativeFormEntries("Permissions", NativePage)
            form.permissionRows(activity, status, ready = true) { error("Unexpected permission request") }
            val page = form.page()
            assertEquals(!granted, page.items.single { it.id == "permission.MICROPHONE" }.enabled)
            val empty = NativePage("", emptyList())
            val pager = NativeOnboardingPagerModel<NativePage, NativeItem>(listOf(page, empty, empty),
                emptyList(), currentPage = 0, offsetFraction = 0f, settledPage = 0, targetPage = null,
                moving = false, visible = true, vertical = listOf(0, 0, 0), enabled = true,
                onPosition = { _, _, _, _, _ -> }, onVertical = { _, _ -> },
                grantedPermissionRows = grantedOnboardingPermissionRows(status.microphoneAllowed,
                    status.notificationsAllowed, status.batteryOptimizationAllowed))
            val publication = page.copy(onboardingPager = pager)
            if (granted) grantedPage = publication
            requireNotNull(window).present("onboarding", publication)
        }
        fun stock(button: Button, enabled: Boolean) {
            assertEquals(enabled, button.isEnabled)
            val node = button.createAccessibilityNodeInfo()
            try {
                assertEquals(Button::class.java.name, node.className.toString())
                assertEquals(enabled, node.isEnabled)
                if (enabled) assertTrue(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                assertNotEquals(allowed, AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString())
            } finally { node.recycle() }
        }
        try {
            runOnDeviceMain {
                host = FrameLayout(activity)
                activity.setContentView(host)
                window = NativeReverbWindow(activity, host, NativeBlobBinding(activity)) { _, _ ->
                    error("Unexpected Window action")
                }
                window!!.setStarted(true)
                publish(true)
            }
            awaitPlaced()
            runOnDeviceMain {
                val button = face(mic)
                assertFalse(button.isEnabled)
                assertEquals("$mic\n$allowed", button.text.toString())
                val visible = Rect()
                assertTrue(button.getLocalVisibleRect(visible))
                assertEquals(Rect(0, 0, button.width, button.height), visible)
                val point = IntArray(2).also(button::getLocationOnScreen)
                val node = button.createAccessibilityNodeInfo()
                try {
                    val compat = AccessibilityNodeInfoCompat.wrap(node)
                    assertEquals(View::class.java.name, node.className.toString())
                    assertEquals(mic, node.text?.toString())
                    assertEquals(allowed, compat.stateDescription?.toString())
                    assertTrue(node.isVisibleToUser && node.isEnabled && compat.isScreenReaderFocusable)
                    assertFalse(node.isClickable || node.isLongClickable || node.isCheckable || node.isFocusable)
                    assertFalse(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_FOCUS })
                    assertFalse(node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK })
                    val bounds = Rect().also(node::getBoundsInScreen)
                    assertEquals(Rect(point[0], point[1], point[0] + button.width, point[1] + button.height), bounds)
                } finally { node.recycle() }
                stock(face(notification), false)
                stock(face(battery), true)
                // Withdraw only the semantic grant. Keep the very same body pages,
                // items, visible strings, enabled flags, callbacks and pager position.
                val previous = requireNotNull(grantedPage.onboardingPager)
                assertTrue(previous.grantedPermissionRows != 0)
                requireNotNull(window).present("onboarding", grantedPage.copy(
                    onboardingPager = previous.copy(grantedPermissionRows = 0)))
            }
            awaitPlaced()
            runOnDeviceMain {
                val unchanged = face(mic)
                assertEquals("$mic\n$allowed", unchanged.text.toString())
                stock(unchanged, false)
                val plain = unchanged.createAccessibilityNodeInfo()
                try { assertNull(AccessibilityNodeInfoCompat.wrap(plain).stateDescription) }
                finally { plain.recycle() }
                publish(false)
            }
            awaitPlaced()
            runOnDeviceMain {
                val current = face(mic)
                assertEquals("$mic\n$detail", current.text.toString())
                stock(current, true)
                assertFalse(faces(body()).any { it.text.toString() == "$mic\n$allowed" })
            }
        } finally {
            runOnDeviceMain { try { window?.close() } finally { activity.finish() } }
        }
    }
}
