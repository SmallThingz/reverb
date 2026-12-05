package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.ReverbMaterialBinding
import android.content.res.Configuration
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.CheckedTextView
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentDialog
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSettingsInlineCreationWindowTest {
    private class Window(var activity: MainActivity) {
        val root get() = activity.window.decorView
        val page get() = requireNotNull(activity.nativeScreenPage())
        fun item(id: String) = page.items.single { it.id == id }
        fun capsule(): FrameLayout = requireNotNull(root.findViewWithTag("tile.buffer.capsule"))
        fun radio(id: String): CheckedTextView = requireNotNull(root.findViewWithTag("tile.buffer.$id"))
        fun wheel(id: String): NativeSettingsDurationWheel = requireNotNull(root.findViewWithTag(id))
        val viewport get() = generateSequence(wheel("quick.duration").parent) { it.parent }
            .filterIsInstance<ScrollView>().first()
        val content get() = viewport.getChildAt(0) as ViewGroup
        fun dp(amount: Int) = (amount * root.resources.displayMetrics.density).roundToInt()

        private fun descendants(view: View): Sequence<View> = sequence {
            yield(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(descendants(view.getChildAt(i)))
        }

        fun face(id: String): TextView {
            val label = item(id).label
            return descendants(content).filterIsInstance<TextView>().first {
                (it.text.toString() == label || it.contentDescription?.toString() == label) &&
                    (id != "tile.cancel" || it is Button)
            }
        }
        fun editorSurface(inside: View): Rect {
            val wheel = bounds(inside)
            return descendants(content).filterIsInstance<ViewGroup>()
                .filter { it.childCount == 0 && it.background is ReverbMaterialBinding }
                .map(::bounds).single { it.contains(wheel) }
        }
        fun bounds(view: View) = Rect(0, 0, view.width, view.height).apply {
            content.offsetDescendantRectToMyCoords(view, this)
        }
        fun await(label: String, reached: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 10_000
            do {
                var ready = false
                runOnDeviceMain { ready = reached() }
                if (ready) return
                SystemClock.sleep(16)
            } while (SystemClock.uptimeMillis() < deadline)
            throw AssertionError(label)
        }
        fun mounted(id: String) = root.findViewWithTag<NativeSettingsDurationWheel>(id)?.let {
            it.isEnabled && it.height > 0 && it.isAttachedToWindow && it.hasWindowFocus()
        } == true

        fun enableNotification() {
            await("Hydrated Settings") { activity.nativeScreenRoute() == "settings" && page.items.any { it.id == "quick.save" && it.enabled } }
            runOnDeviceMain {
                if (!item("quick.save").checked) assertTrue(activity.dispatchNativeAction("quick.save", ""))
            }
            await("Mounted notification duration") { mounted("quick.duration") }
            runOnDeviceMain {
                val model = requireNotNull(item("quick.duration").settingsDuration)
                assertTrue(wheel("quick.duration").setSeconds(if (model.seconds == 9) 8 else 9))
            }
            await("Dirty parent and admitted Create") { item("save").enabled && page.items.any { it.id == "tile.create" && it.enabled } }
        }

        fun NativeSettingsDurationWheel.setSeconds(seconds: Int) =
            performAccessibilityAction(android.R.id.accessibilityActionSetProgress, Bundle().apply {
                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, seconds.toFloat())
            })
    }

    private fun withSettings(test: Window.(ActivityScenario<MainActivity>, QuickSaveTileOption) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val prefs = getRecorderPreferences(context)
        val onboarding = prefs.snapshotDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN)
        val pending = isOnboardingPending(context)
        val option = QuickSaveTileOptions.create(context, ReverbService.BufferSlot.LOOPING, 2, QuickSaveUnit.MINUTES)
        try {
            if (pending) assertTrue(prefs.edit().putBoolean(PrefKey.ONBOARDING_SHOWN, true).commit())
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                lateinit var window: Window
                scenario.onActivity { window = Window(it) }
                window.await("Home Settings action") {
                    window.activity.nativeScreenRoute() == "home" && window.root.hasWindowFocus() &&
                        window.root.findViewWithTag<View>("nav:settings")?.isEnabled == true
                }
                runOnDeviceMain { assertTrue(window.root.findViewWithTag<View>("nav:settings").performClick()) }
                window.enableNotification()
                window.test(scenario, option)
            }
        } finally {
            try { QuickSaveTileOptions.remove(context, option) } finally {
                if (pending) assertTrue(prefs.edit().restoreDurablePreferenceValue(PrefKey.ONBOARDING_SHOWN, onboarding).commit())
            }
        }
    }

    @Test fun creationSharesTheSettingsViewportAndRetainsTheNotificationWheel() = verifyOpening(false)

    @Test fun expandedTypeInACompactViewportRevealsTheSelectorBelowThePinnedToolbar() = verifyOpening(true)

    @Suppress("DEPRECATION")
    private fun verifyOpening(compact: Boolean) = withSettings { _, option ->
        val original = Configuration(activity.resources.configuration)
        val deleteId = "tile.delete.${option.slot}.${option.revision}"
        val pinId = "tile.pin.${option.slot}.${option.revision}"
        try {
            if (compact) {
                val receipt = QuickSaveTileOptions.beginAddRequest(option)
                QuickSaveTileOptions.recordAddRequestResult(activity, receipt, added = true)
                await("Added tile keeps its Delete action and retires Add") {
                    page.items.any { it.id == deleteId } && page.items.none { it.id == pinId } &&
                        root.findViewWithTag<View>(pinId) == null
                }
                runOnDeviceMain {
                    val config = Configuration(original).apply { fontScale = 1.35f }
                    activity.resources.updateConfiguration(config, null)
                    root.dispatchConfigurationChanged(config)
                    val host = viewport.parent as ViewGroup
                    host.layoutParams = host.layoutParams.apply { height = dp(230) }
                }
                await("Compact measured viewport") { viewport.height == dp(230) && !viewport.isLayoutRequested }
            }
            lateinit var notification: NativeSettingsDurationWheel
            lateinit var delete: Button
            lateinit var child: NativeSettingsDurationWheel
            lateinit var notificationModel: NativeSettingsDurationModel
            var creationTop = 0
            var before = 0
            runOnDeviceMain {
                notification = wheel("quick.duration")
                notificationModel = requireNotNull(item("quick.duration").settingsDuration)
                delete = requireNotNull(root.findViewWithTag(deleteId))
                assertTrue(delete.isEnabled)
                val create = face("tile.create")
                val rect = bounds(create)
                creationTop = rect.top
                viewport.scrollTo(0, rect.bottom - viewport.height + dp(2))
                before = viewport.scrollY
                assertTrue(before > 0)
                assertTrue(create.performClick())
            }
            await("Both real duration controls") { mounted("quick.duration") && mounted("tile.seconds") }
            fun expectedY(): Int {
                val top = bounds(capsule()).top - dp(8)
                val bottom = bounds(face("tile.cancel")).bottom + dp(6)
                val leading = top - face("save").bottom
                return before.coerceIn(minOf(bottom - viewport.height, leading), leading)
            }
            await("Creation row revealed in the live list") { !viewport.isLayoutRequested && viewport.scrollY == expectedY() }
            runOnDeviceMain {
                val ids = page.items.map { it.id }
                assertEquals(ids.size, ids.distinct().size)
                val order = listOf("theme", "choice.mode", "audio.title", "quick.duration", "tiles.title",
                    deleteId, "tile.buffer.ONE_SHOT", "tile.seconds", "tile.cancel", "storage.title", "directory.choose")
                assertTrue(order.all { it in ids } && order.zipWithNext().all { (a, b) -> ids.indexOf(a) < ids.indexOf(b) })
                assertFalse("tile.create" in ids)
                assertSame(notification, wheel("quick.duration"))
                assertSame(delete, root.findViewWithTag<View>(deleteId))
                assertFalse(delete.isEnabled)
                if (compact) {
                    assertFalse(pinId in ids)
                    assertNull(root.findViewWithTag<View>(pinId))
                } else {
                    assertFalse(item(pinId).enabled)
                    assertFalse(root.findViewWithTag<Button>(pinId).isEnabled)
                }
                assertFalse(activity.dispatchNativeAction(pinId, ""))
                assertFalse(activity.dispatchNativeAction(deleteId, ""))
                delete.performClick() // A retained, disabled Android button still owns its old listener.
                assertNull(page.sheet)
                assertFalse(activity.dispatchNativeAction("tile.create", ""))
                assertFalse(activity.dispatchNativeAction("save", ""))
                child = wheel("tile.seconds")
                val tileModel = requireNotNull(item("tile.seconds").settingsDuration)
                assertSame(notificationModel.interaction, item("quick.duration").settingsDuration!!.interaction)
                assertNotSame(notificationModel.interaction, tileModel.interaction)
                assertNotNull(notificationModel.readOwner())
                assertNotNull(tileModel.readOwner())
                assertEquals(dp(160), notification.height)
                assertEquals(dp(160), child.height)
                val selector = bounds(capsule())
                assertEquals(creationTop, selector.top - dp(8))
                assertTrue(bounds(delete).bottom <= creationTop)
                assertTrue(selector.bottom < bounds(child).top)
                val footer = bounds(face("tile.cancel"))
                assertTrue(bounds(child).bottom < footer.top)
                val editor = editorSurface(child)
                assertEquals(creationTop, editor.top)
                assertEquals(footer.bottom + dp(6), editor.bottom)
                val storage = bounds(face("storage.title"))
                assertTrue(editor.bottom <= storage.top)
                val renderer = MainActivity::class.java.getDeclaredField("renderer").run {
                    isAccessible = true
                    get(activity) as NativeReverbWindow
                }
                val intrinsic = requireNotNull(renderer.settingsIntrinsicBottom)
                val directory = content.findViewWithTag<View>("directory.choose") ?: face("directory.choose")
                assertTrue(intrinsic >= bounds(directory).bottom && intrinsic > storage.top)
                assertEquals(maxOf(viewport.height, intrinsic), content.height)
                assertTrue(viewport.scrollY > before)
                val column = notification.getChildAt(2)
                val down = SystemClock.uptimeMillis()
                fun touch(action: Int) {
                    val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                        column.width / 2f, column.height / 2f, 0)
                    try { column.dispatchTouchEvent(event) } finally { event.recycle() }
                }
                touch(MotionEvent.ACTION_DOWN)
                assertTrue(notificationModel.interaction.pending)
                assertFalse(tileModel.interaction.pending)
                activity.onBackPressedDispatcher.onBackPressed()
                assertNotNull(tileModel.readOwner())
                touch(MotionEvent.ACTION_CANCEL)
            }
            await("Parent wheel released") { !notificationModel.interaction.pending }
            var leavingY = 0
            runOnDeviceMain {
                // Once revealed, an unrelated publication and subsequent Back respect the user's position.
                viewport.scrollTo(0, before / 2)
                leavingY = viewport.scrollY
                assertTrue(child.setSeconds(3))
            }
            await("Fresh child value") { item("tile.seconds").settingsDuration?.seconds == 3 }
            runOnDeviceMain {
                assertEquals(leavingY, viewport.scrollY)
                activity.onBackPressedDispatcher.onBackPressed()
            }
            await("Parent restored after child Back") {
                activity.nativeScreenRoute() == "settings" && page.items.any { it.id == "tile.create" && it.enabled } &&
                    !child.isAttachedToWindow && delete.isEnabled
            }
            runOnDeviceMain {
                assertSame(notification, wheel("quick.duration"))
                assertTrue(item("save").enabled)
                assertEquals(leavingY, viewport.scrollY)
                assertFalse(child.setSeconds(11))
                assertFalse(activity.dispatchNativeAction("tile.cancel", ""))
            }
        } finally {
            if (compact) runOnDeviceMain {
                activity.resources.updateConfiguration(original, null)
                root.dispatchConfigurationChanged(original)
            }
        }
    }

    @Test fun tileBufferRadiosKeepKeyboardSelectionAndRejectCoveredAndRetiredOpenings() = withSettings { _, _ ->
        runOnDeviceMain { assertTrue(face("tile.create").performClick()) }
        await("Inline wheel and both buffer choices") {
            mounted("tile.seconds") && root.findViewWithTag<View>("tile.buffer.LOOPING")?.isLaidOut == true
        }
        lateinit var one: CheckedTextView
        lateinit var loop: CheckedTextView
        lateinit var child: NativeSettingsDurationWheel
        lateinit var host: View
        var originalDirection = View.LAYOUT_DIRECTION_INHERIT
        runOnDeviceMain {
            one = radio("ONE_SHOT")
            loop = radio("LOOPING")
            child = wheel("tile.seconds")
            host = viewport.parent as View
            originalDirection = host.layoutDirection
        }
        fun key(code: Int) {
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP))
                assertTrue(root.dispatchKeyEvent(KeyEvent(action, code)))
        }
        try {
            for (rtl in listOf(false, true)) {
                runOnDeviceMain { host.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR }
                await("Logical first radio at the start edge") {
                    one.isLaidOut && (bounds(one).left > bounds(loop).left) == rtl && !viewport.isLayoutRequested
                }
                runOnDeviceMain {
                    assertSame(one, radio("ONE_SHOT"))
                    assertSame(loop, radio("LOOPING"))
                    assertSame(capsule(), one.parent)
                    assertSame(capsule(), loop.parent)
                    val group = capsule().createAccessibilityNodeInfo()
                    assertEquals("android.widget.RadioGroup", group.className)
                    val collection = requireNotNull(group.collectionInfo)
                    assertEquals(AccessibilityNodeInfo.CollectionInfo.SELECTION_MODE_SINGLE, collection.selectionMode)
                    assertEquals(2, collection.columnCount)
                    for ((index, chip) in listOf(one, loop).withIndex()) {
                        val node = chip.createAccessibilityNodeInfo()
                        assertEquals("android.widget.RadioButton", node.className)
                        assertTrue(node.isCheckable)
                        assertEquals(index, requireNotNull(node.collectionItemInfo).columnIndex)
                        assertEquals(index == 1, node.isChecked)
                        assertEquals(chip.text.toString(), node.text.toString())
                    }
                    assertTrue(loop.requestFocusFromTouch())
                    key(KeyEvent.KEYCODE_MOVE_HOME)
                    assertTrue(one.isFocused)
                    key(if (rtl) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT)
                    assertTrue(loop.isFocused)
                    key(KeyEvent.KEYCODE_MOVE_END)
                    key(if (rtl) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT)
                    assertTrue(one.isFocused)
                    assertTrue(loop.isChecked && !one.isChecked)
                    assertTrue(item("tile.buffer.LOOPING").checked)
                    key(KeyEvent.KEYCODE_DPAD_CENTER)
                }
                await("Keyboard commits only the focused buffer") { item("tile.buffer.ONE_SHOT").checked && one.isChecked && !loop.isChecked }
                runOnDeviceMain {
                    assertSame(child, wheel("tile.seconds"))
                    assertTrue(loop.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                }
                await("Accessibility changes the same inline owner") { item("tile.buffer.LOOPING").checked && loop.isChecked }
            }
            lateinit var cover: ComponentDialog
            runOnDeviceMain { cover = ComponentDialog(activity).also { it.show() } }
            try {
                await("Cover owns focus") { cover.window?.decorView?.hasWindowFocus() == true }
                runOnDeviceMain {
                    assertFalse(one.performClick())
                    assertFalse(one.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                    assertTrue(item("tile.buffer.LOOPING").checked)
                }
            } finally { runOnDeviceMain { cover.dismiss() } }
            await("Inline editor regains focus") { loop.hasWindowFocus() }
            runOnDeviceMain {
                assertTrue(face("tile.cancel").performClick())
                assertFalse(one.performClick())
            }
            await("Original capsule retired") { !one.isAttachedToWindow && page.items.any { it.id == "tile.create" } }
            runOnDeviceMain { assertTrue(face("tile.create").performClick()) }
            await("A new inline owner is mounted") { mounted("tile.seconds") }
            runOnDeviceMain {
                assertNotSame(one, radio("ONE_SHOT"))
                assertFalse(one.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
                assertTrue(radio("LOOPING").isChecked)
            }
        } finally { runOnDeviceMain { host.layoutDirection = originalDirection } }
    }

    @Test fun recreationRestoresTheInlineDraftAndScrolledFormUntilItsOpeningRetires() = withSettings { scenario, _ ->
        runOnDeviceMain { assertTrue(face("tile.create").performClick()) }
        await("Tile capacity and mounted child") { mounted("tile.seconds") }
        runOnDeviceMain { assertTrue(activity.dispatchNativeAction("tile.seconds", "unfinished")) }
        await("Invalid tile draft published") { item("tile.seconds").validationError != null && !viewport.isLayoutRequested }
        lateinit var first: NativeSettingsDurationWheel
        var savedY = 0
        runOnDeviceMain {
            first = wheel("tile.seconds")
            viewport.scrollTo(0, bounds(face("storage.title")).top - face("save").bottom)
            savedY = viewport.scrollY
            assertTrue(savedY > 0)
        }
        scenario.recreate()
        scenario.onActivity { activity = it }
        await("Restored child and viewport") {
            activity.nativeScreenRoute() == "settings" && mounted("quick.duration") && mounted("tile.seconds") &&
                item("tile.seconds").value == "unfinished" && viewport.scrollY == savedY
        }
        runOnDeviceMain {
            assertNotSame(first, wheel("tile.seconds"))
            assertFalse(first.setSeconds(12))
            assertFalse(item("tile.save").enabled)
            assertTrue(face("tile.cancel").performClick())
        }
        await("Collapsed creation row") { page.items.any { it.id == "tile.create" && it.enabled } }
        runOnDeviceMain { assertTrue(face("tile.create").performClick()) }
        await("Clean replacement opening") { mounted("tile.seconds") && item("tile.seconds").validationError == null }
        runOnDeviceMain {
            val model = requireNotNull(item("tile.seconds").settingsDuration)
            assertEquals(model.seconds.toString(), item("tile.seconds").value)
            assertNotSame(model.interaction, item("quick.duration").settingsDuration!!.interaction)
        }
    }
}
