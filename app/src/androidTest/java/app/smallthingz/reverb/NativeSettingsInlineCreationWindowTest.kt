package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationModel
import app.smallthingz.nativecomponents.reverb.NativeSettingsDurationWheel
import app.smallthingz.nativecomponents.reverb.NativeSettingsTileSection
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeSettingsInlineCreationWindowTest {
    @Test fun quickTileShellRejectsCutoutDeliversChildAndConsumesOnlyAdmittedBlank() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            lateinit var shell: app.smallthingz.nativecomponents.reverb.NativeSettingsTileSection
            lateinit var button: Button
            var upperDown = 0
            var lowerBlankDown = 0
            var buttonDown = 0
            var clicks = 0
            scenario.onActivity { activity ->
                val density = activity.resources.displayMetrics.density
                fun dp(n: Int) = (n * density).roundToInt()
                val root = FrameLayout(activity)
                activity.setContentView(root)
                shell = app.smallthingz.nativecomponents.reverb.NativeSettingsTileSection(activity)
                root.addView(shell)
                shell.place(0, 0, dp(160), dp(96), intArrayOf(), false)
                // Upper field plane is blank; the real lower plane's child covers both the cutout
                // coordinate and the center. Neither plane listener consumes or emulates dispatch.
                shell.fieldPane.setOnTouchListener { _, e ->
                    if (e.actionMasked == MotionEvent.ACTION_DOWN) upperDown++
                    false
                }
                shell.nativePane.setOnTouchListener { _, e ->
                    if (e.actionMasked == MotionEvent.ACTION_DOWN) lowerBlankDown++
                    false
                }
                button = Button(activity).apply {
                    isFocusable = true
                    isFocusableInTouchMode = false
                    setOnClickListener { clicks++ }
                    setOnTouchListener { _, e ->
                        if (e.actionMasked == MotionEvent.ACTION_DOWN) buttonDown++
                        false
                    }
                }
                shell.nativePane.addView(button, FrameLayout.LayoutParams(-1, dp(72)))
            }
            instrumentation.waitForIdleSync()
            fun tap(x: Float, y: Float): Pair<Boolean, Boolean> {
                val t = SystemClock.uptimeMillis()
                val pointer = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
                val coords = MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f }
                fun send(action: Int): Boolean {
                    val e = MotionEvent.obtain(t, SystemClock.uptimeMillis(), action, 1, arrayOf(pointer),
                        arrayOf(coords), 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
                    return try { shell.dispatchTouchEvent(e) } finally { e.recycle() }
                }
                return send(MotionEvent.ACTION_DOWN) to send(MotionEvent.ACTION_UP)
            }
            scenario.onActivity {
                assertTrue(shell.isAttachedToWindow && button.isShown && button.isFocusable && button.isClickable)
                assertEquals(shell.width, button.width)
                assertEquals(0, button.left)
                assertEquals(0, button.top)
                assertTrue(shell.height / 2 in 1 until button.bottom && button.bottom < shell.height - 2)
                assertFalse(tap(1f, 1f).first)
                assertEquals(0, upperDown + lowerBlankDown + buttonDown)
                assertEquals(0, clicks)
                assertEquals(true to true, tap(shell.width / 2f, shell.height / 2f))
                assertEquals(1, upperDown)
                assertEquals(1, buttonDown)
                assertEquals(0, lowerBlankDown)
            }
            instrumentation.waitForIdleSync() // stock View can post performClick on UP
            scenario.onActivity {
                assertEquals(1, clicks)
                assertEquals(true to true, tap(shell.width / 2f, shell.height - 2f))
                assertEquals(2, upperDown)
                assertEquals(1, lowerBlankDown)
                assertEquals(1, buttonDown)
                val node = shell.createAccessibilityNodeInfo()
                try {
                    assertFalse(node.isClickable)
                    assertFalse(node.actionList.contains(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK))
                } finally { node.recycle() }
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { assertEquals(1, clicks) }
        }
    }

    @Test fun quickTilePacketCommitsLocalDividersOnlyAfterCompleteValidation() {
        ActivityScenario.launch(androidx.activity.ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val root = FrameLayout(activity)
                activity.setContentView(root)
                val shell = NativeSettingsTileSection(activity)
                root.addView(shell)
                val items = listOf(NativeItem("restart.auto", "Restart"), NativeItem("tile.seconds", "Seconds"))
                val packet = intArrayOf(220, 1, 30, 80, 160, 100, -2, 0, -8, 17, 53, 173, 183, 2, 83, 133)
                assertEquals(6, shell.placeFromGeometry(items, packet, false))
                val field = NativeSettingsTileSection::class.java.getDeclaredField("dividers").apply { isAccessible = true }
                fun assertInstalled() {
                    val lp = shell.layoutParams as FrameLayout.LayoutParams
                    assertEquals(View.VISIBLE, shell.visibility)
                    assertEquals(listOf(17, 53, 156, 130), listOf(lp.leftMargin, lp.topMargin, lp.width, lp.height))
                    assertArrayEquals(intArrayOf(30, 80), field.get(shell) as IntArray)
                }
                assertInstalled()
                packet.fill(0)
                assertInstalled()

                // Different group, same divider count: the first is valid and would overwrite
                // local 30 with 8 if the retained array were updated before the second is checked.
                val bad = intArrayOf(220, 1, 30, 80, 160, 100, -2, 0, -8, 12, 60, 180, 190, 2, 68, 67)
                assertThrows(IllegalArgumentException::class.java) { shell.placeFromGeometry(items, bad, true) }
                assertInstalled()
                val noSection = intArrayOf(220, 1, 30, 80, 160, 100, -2, 0)
                assertThrows(IllegalStateException::class.java) { shell.placeFromGeometry(items, noSection, false) }
                assertInstalled()
                noSection[1] = 0 // Only the ordinary field is present in the packet, not tile.seconds.
                assertEquals(6, shell.placeFromGeometry(items, noSection, false))
                assertEquals(View.GONE, shell.visibility)
            }
        }
    }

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
            val parents = generateSequence(inside.parent) { it.parent }.toList()
            val shell = parents.filterIsInstance<NativeSettingsTileSection>().single()
            assertTrue(parents.any { it === shell.fieldPane })
            val dividers = NativeSettingsTileSection::class.java.getDeclaredField("dividers").run {
                isAccessible = true
                get(shell) as IntArray
            }
            val editor = bounds(shell)
            val lastDivider = dividers.last()
            assertTrue(lastDivider in 1 until shell.height)
            editor.top += lastDivider
            assertTrue(editor.contains(bounds(inside)))
            return editor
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
                assertEquals(item(deleteId).label, delete.contentDescription?.toString())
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

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    @Suppress("DEPRECATION")
    fun savedLoopOptionPaintsInstalledTileArtAndStacksReleasedLabels() = withSettings { _, option ->
        val key = "${option.slot}.${option.revision}"
        val caption = "tile.$key"
        val pinId = "tile.pin.$key"
        val deleteId = "tile.delete.$key"
        val original = Configuration(activity.resources.configuration)
        val renderer = MainActivity::class.java.getDeclaredField("renderer").apply { isAccessible = true }
            .get(activity) as NativeReverbWindow
        fun children(v: View): Sequence<View> = sequence {
            yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(children(v.getChildAt(i)))
        }
        try {
            for (dark in listOf(false, true)) {
                val rtl = dark
                val widthDp = if (rtl) 248 else 320
                val scale = if (rtl) 1.35f else 1f
                runOnDeviceMain {
                    val parent = viewport.parent as ViewGroup
                    val config = Configuration(original).apply { fontScale = scale }
                    activity.resources.updateConfiguration(config, null)
                    root.dispatchConfigurationChanged(config)
                    parent.layoutDirection = if (rtl) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                    parent.layoutParams = parent.layoutParams.apply { this.width = dp(widthDp); height = dp(280) }
                    renderer.setDark(dark)
                }
                await("Qualified tile faces and resized viewport") {
                    val title = root.findViewWithTag<TextView>(caption)
                    (title?.height ?: 0) > 0 && viewport.width == dp(widthDp) && !viewport.isLayoutRequested &&
                        (viewport.layoutDirection == View.LAYOUT_DIRECTION_RTL) == rtl &&
                        root.findViewWithTag<View>(pinId)?.isEnabled == true
                }
                runOnDeviceMain {
                    val title = requireNotNull(root.findViewWithTag<TextView>(caption))
                    val pin = requireNotNull(root.findViewWithTag<Button>(pinId))
                    val remove = requireNotNull(root.findViewWithTag<Button>(deleteId))
                    val t = bounds(title)
                    val duration = children(content).filterIsInstance<TextView>().single {
                        it.text.toString() == "2:00" && bounds(it).top == t.bottom &&
                            (if (rtl) bounds(it).right == t.right else bounds(it).left == t.left)
                    }
                    val d = bounds(duration)
                    val r = bounds(remove)
                    val b = bounds(pin)
                    assertEquals(activity.getString(R.string.buffer_loop), title.text.toString())
                    assertFalse(title.isClickable || duration.isClickable)
                    val ink = activity.getColor(if (dark) android.R.color.system_on_surface_dark else android.R.color.system_on_surface_light)
                    val muted = activity.getColor(if (dark) android.R.color.system_on_surface_variant_dark else android.R.color.system_on_surface_variant_light)
                    assertEquals(ink, title.currentTextColor)
                    assertEquals(muted, duration.currentTextColor)
                    fun sp(value: Float) = android.util.TypedValue.applyDimension(
                        android.util.TypedValue.COMPLEX_UNIT_SP, value, title.resources.displayMetrics)
                    assertEquals(sp(16f), title.textSize, 1f)
                    assertEquals(sp(12f), duration.textSize, 1f)
                    assertEquals(dp(48), b.width())
                    assertEquals(dp(48), r.width())
                    assertEquals(if (rtl) r.right else b.right, if (rtl) b.left else r.left)
                    assertTrue(if (rtl) t.left >= b.right else t.right <= b.left)
                    assertTrue(kotlin.math.abs((t.top + d.bottom) - (r.top + r.bottom)) <= 1)
                    val icon = children(content).single { v ->
                        if (v.width != dp(32) || v.height != dp(32)) false else {
                            val box = bounds(v)
                            (if (rtl) box.left - t.right else t.left - box.right) == dp(12) &&
                                kotlin.math.abs(box.centerY() - r.centerY()) <= 1
                        }
                    }
                    assertFalse(icon.isClickable || icon.isFocusable)
                    assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, icon.importantForAccessibility)
                    val actual = android.graphics.Bitmap.createBitmap(icon.width, icon.height, android.graphics.Bitmap.Config.ARGB_8888)
                    val expected = android.graphics.Bitmap.createBitmap(icon.width, icon.height, android.graphics.Bitmap.Config.ARGB_8888)
                    val source = quickSaveTileBitmap(ReverbService.BufferSlot.LOOPING, 2, QuickSaveUnit.MINUTES)
                    try {
                        icon.draw(android.graphics.Canvas(actual))
                        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or
                            android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.DITHER_FLAG).apply {
                            colorFilter = android.graphics.PorterDuffColorFilter(ink, android.graphics.PorterDuff.Mode.SRC_IN)
                        }
                        android.graphics.Canvas(expected).drawBitmap(source, null, Rect(0, 0, icon.width, icon.height), paint)
                        val pixels = IntArray(icon.width * icon.height)
                        expected.getPixels(pixels, 0, icon.width, 0, 0, icon.width, icon.height)
                        assertTrue(pixels.any { it == ink } && pixels.any { it == 0 })
                        // No candidate row ViewGroup: the actual slot consists of five sibling Views.
                        // Recover its origin from mounted title minus the retained measured local rect.
                        val manager = NativeReverbWindow::class.java.getDeclaredField("tileRows").apply {
                            isAccessible = true
                        }.get(renderer)
                        val owners = manager.javaClass.getDeclaredField("rows").apply { isAccessible = true }
                            .get(manager) as Map<*, *>
                        val owner = requireNotNull(owners[key])
                        val local = owner.javaClass.getDeclaredField("bounds").apply { isAccessible = true }
                            .get(owner) as IntArray
                        val originX = t.left - local[5]
                        val originY = t.top - local[6]
                        // Both cases have all five visible slots, full 32dp icon and 48dp actions.
                        // The final remove end (LTR), or leading icon end (RTL), plus the
                        // reserved logical inset is exactly the assigned width, not viewport.width.
                        val rowWidth = if (rtl) local[3] + dp(16) else local[19] + dp(4)
                        val faces = listOf(icon, title, duration, pin, remove)
                        val rects = org.json.JSONArray()
                        val row = android.graphics.Bitmap.createBitmap(rowWidth, local[0], android.graphics.Bitmap.Config.ARGB_8888)
                        fun sha(bitmap: android.graphics.Bitmap): String {
                            val md = java.security.MessageDigest.getInstance("SHA-256")
                            val scan = IntArray(bitmap.width)
                            val bytes = java.nio.ByteBuffer.allocate(4 * scan.size).order(java.nio.ByteOrder.BIG_ENDIAN)
                            for (y in 0 until bitmap.height) {
                                bitmap.getPixels(scan, 0, scan.size, 0, y, scan.size, 1)
                                bytes.clear()
                                for (pixel in scan) bytes.putInt(pixel)
                                md.update(bytes.array())
                            }
                            return md.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
                        }
                        try {
                            val canvas = android.graphics.Canvas(row)
                            for ((index, v) in faces.withIndex()) {
                                val rect = bounds(v).apply { offset(-originX, -originY) }
                                val at = 1 + 4 * index
                                assertEquals(Rect(local[at], local[at + 1], local[at + 2], local[at + 3]), rect)
                                rects.put(org.json.JSONArray(listOf(rect.left, rect.top, rect.right, rect.bottom)))
                                val save = canvas.save()
                                canvas.clipRect(rect)
                                canvas.translate(rect.left.toFloat(), rect.top.toFloat())
                                v.draw(canvas)
                                canvas.restoreToCount(save)
                            }
                            val cfg = title.resources.configuration
                            val sample = org.json.JSONObject().put("schema", "reverb.quickTileRow.argb32be.v1")
                                .put("case", if (rtl) "compact" else "regular").put("api", android.os.Build.VERSION.SDK_INT)
                                .put("build", android.os.Build.FINGERPRINT).put("densityDpi", cfg.densityDpi)
                                .put("localeTags", cfg.locales.toLanguageTags()).put("fontScale", cfg.fontScale.toDouble())
                                .put("direction", if (rtl) "RTL" else "LTR").put("dark", dark)
                                .put("viewportWidthPx", viewport.width).put("rowWidthPx", rowWidth)
                                .put("rowHeightPx", row.height).put("rects", rects)
                                .put("pinLabel", pin.contentDescription).put("removeLabel", remove.contentDescription)
                                .put("pinEnabled", pin.isEnabled).put("pinFocused", pin.isFocused)
                                .put("removeEnabled", remove.isEnabled).put("removeFocused", remove.isFocused)
                                .put("rowSha256", sha(row)).put("iconSha256", sha(actual))
                            android.util.Log.i("QuickTileRowPair", sample.toString())
                        } finally { row.recycle() }
                        assertTrue("Actual option ink, LOOP, amount and unit (art must not mirror)", expected.sameAs(actual))
                    } finally { actual.recycle(); expected.recycle(); source.recycle() }
                    val following = face("tile.create")
                    assertTrue(bounds(following).top >= maxOf(r.bottom, d.bottom))
                    viewport.scrollTo(0, bounds(following).centerY() - viewport.height / 2)
                    val visible = Rect()
                    assertTrue(viewport.scrollY > 0 && following.getGlobalVisibleRect(visible) && !visible.isEmpty)
                    assertTrue(pin.isClickable && remove.isClickable)
                    assertEquals(activity.getString(R.string.tiles_ui_delete), remove.contentDescription?.toString())
                }
            }
        } finally {
            runOnDeviceMain {
                activity.resources.updateConfiguration(original, null)
                root.dispatchConfigurationChanged(original)
            }
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    @Suppress("DEPRECATION")
    fun savedOptionAndReplacementEditorShareOnePhysicalQuickTileSection() = captureQuickTile(null)

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    fun fullIdleCreateRegular() = captureQuickTile(false)

    @Test @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    fun fullIdleCreateCompact() = captureQuickTile(true)

    @Suppress("DEPRECATION")
    private fun captureQuickTile(createCompact: Boolean?) = withSettings { _, option ->
        val onlyCreate = createCompact != null
        val compact = createCompact == true
        val widthDp = if (compact) 160 else 320
        val scale = if (compact) 1.35f else 1f
        var originalMode = ""
        val key = "${option.slot}.${option.revision}"
        val original = Configuration(activity.resources.configuration)
        fun tree(v: View): Sequence<View> = sequence {
            yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(tree(v.getChildAt(i)))
        }
        fun shell() = tree(content).filterIsInstance<app.smallthingz.nativecomponents.reverb.NativeSettingsTileSection>().single { it.isShown }
        fun inside(v: View, owner: View) = generateSequence<View>(v) { it.parent as? View }.any { it === owner }
        fun screen(v: View): Rect {
            val xy = IntArray(2).also(v::getLocationInWindow)
            return Rect(xy[0], xy[1], xy[0] + v.width, xy[1] + v.height)
        }
        fun array(r: Rect) = org.json.JSONArray(listOf(r.left, r.top, r.right, r.bottom))
        lateinit var retained: TextView
        val config = Configuration(original).apply { fontScale = scale }
        try {
            runOnDeviceMain {
                activity.resources.updateConfiguration(config, null)
                root.dispatchConfigurationChanged(config)
                val host = viewport.parent as ViewGroup
                host.layoutDirection = if (compact) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                host.layoutParams = host.layoutParams.apply { width = dp(widthDp) }
                val renderer = MainActivity::class.java.getDeclaredField("renderer").apply { isAccessible = true }.get(activity) as NativeReverbWindow
                renderer.setDark(false)
            }
            for (second in listOf(false, true)) {
                val open = !onlyCreate && second
                val disabled = onlyCreate && second
                await("single saved option and settled tile section") {
                    page.items.count { it.id.matches(Regex("tile\\.[0-9]+\\.[0-9a-fA-F]{32}")) } == 1 &&
                        viewport.width == dp(widthDp) && !viewport.isLayoutRequested &&
                        (if (open) mounted("tile.seconds") else page.items.any { it.id == "tile.create" && it.enabled == !disabled })
                }
                runOnDeviceMain {
                    viewport.scrollTo(0, bounds(shell()).top - dp(100))
                    assertTrue(root.isHardwareAccelerated && root.hasWindowFocus())
                }
                val committed = CountDownLatch(1)
                runOnDeviceMain {
                    root.viewTreeObserver.registerFrameCommitCallback { committed.countDown() }
                    root.invalidate()
                }
                assertTrue("No hardware frame commit", committed.await(5, TimeUnit.SECONDS))
                lateinit var crop: Rect
                lateinit var bitmap: android.graphics.Bitmap
                lateinit var record: org.json.JSONObject
                val copied = CountDownLatch(1)
                var status = -1
                runOnDeviceMain {
                    val g = shell()
                    val gr = screen(g)
                    val title = face("tiles.title")
                    val heading = screen(title)
                    val optionTitle = requireNotNull(root.findViewWithTag<TextView>("tile.$key"))
                    val pin = requireNotNull(root.findViewWithTag<Button>("tile.pin.$key"))
                    val remove = requireNotNull(root.findViewWithTag<Button>("tile.delete.$key"))
                    assertTrue(inside(optionTitle, g.fieldPane) && inside(remove, g.fieldPane))
                    assertFalse(inside(title, g))
                    assertEquals(!open, pin.isEnabled)
                    assertEquals(!open, remove.isEnabled)
                    if (open) {
                        assertSame(retained, optionTitle)
                        assertFalse(page.items.any { it.id == "tile.create" })
                        assertTrue(inside(wheel("tile.seconds"), g))
                        assertTrue(inside(face("tile.cancel"), g) && inside(face("tile.save"), g))
                    } else {
                        retained = optionTitle
                        assertEquals(1, page.items.count { it.id == "tile.create" })
                        assertTrue(inside(face("tile.create"), g.nativePane))
                        assertFalse(page.items.any { it.id == "tile.seconds" })
                    }
                    val divider = (g.javaClass.getDeclaredField("dividers").apply { isAccessible = true }.get(g) as IntArray).single()
                    assertTrue(divider in 1 until g.height && screen(remove).bottom <= gr.top + divider)
                    val next = screen(if (open) wheel("tile.seconds") else face("tile.create"))
                    assertTrue(next.top >= gr.top + divider && next.bottom <= gr.bottom)
                    assertFalse(inside(face("storage.title"), g))
                    assertTrue(screen(face("storage.title")).top >= gr.bottom)
                    val outerLeft = screen(viewport).left
                    // No enclosing section View on the candidate; register the vertical
                    // origin at the title top minus the released 12dp section inset.
                    val outerTop = heading.top - dp(12)
                    fun relative(r: Rect) = array(Rect(r).apply { offset(-outerLeft, -outerTop) })
                    fun footer(id: String): Any {
                        if (page.items.none { it.id == id }) return org.json.JSONObject.NULL
                        val v = face(id)
                        assertFalse(inside(v, g))
                        assertTrue(screen(v).top >= gr.bottom)
                        return relative(screen(v))
                    }
                    val local = if (onlyCreate) Rect(0, divider, g.width, g.height) else Rect(0, 0, g.width, divider + dp(4))
                    val visible = Rect()
                    assertTrue(g.getLocalVisibleRect(visible) && visible.contains(local))
                    crop = Rect(local).apply { offset(gr.left, gr.top) }
                    assertFalse(root.rootWindowInsets.isVisible(android.view.WindowInsets.Type.ime()))
                    assertEquals(if (compact) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR, g.layoutDirection)
                    assertFalse(pin.isPressed || pin.isFocused || remove.isPressed || remove.isFocused)
                    fun paints(v: View): Boolean = v.isShown && v.alpha > 0f && Rect.intersects(screen(v), crop) &&
                        (v !is ViewGroup || !v.willNotDraw() || v.background != null || v.foreground != null ||
                            (0 until v.childCount).any { paints(v.getChildAt(it)) })
                    var branch: View = g
                    while (branch.parent is ViewGroup) {
                        val parent = branch.parent as ViewGroup
                        check(branch.alpha == 1f && parent.alpha == 1f && branch.matrix.isIdentity)
                        val at = parent.indexOfChild(branch)
                        for (i in 0 until parent.childCount) {
                            val sibling = parent.getChildAt(i)
                            if (sibling.z > branch.z || (sibling.z == branch.z && i > at))
                                check(!paints(sibling)) { "Occluded section crop: ${sibling.javaClass.name}" }
                        }
                        branch = parent
                    }
                    fun paintColor(name: String) = (g.javaClass.getDeclaredField(name).apply { isAccessible = true }
                        .get(g) as android.graphics.Paint).color
                    val done = face("save")
                    assertFalse(inside(done, g))
                    val cfg = g.resources.configuration
                    assertEquals(scale, cfg.fontScale, 0f)
                    record = org.json.JSONObject().put("schema", "reverb.quickTileSection.windowArgb32be.v1")
                        .put("state", if (open) "open" else "closed").put("sectionWidthDp", 320)
                        .put("sectionWidthPx", viewport.width).put("api", android.os.Build.VERSION.SDK_INT)
                        .put("build", android.os.Build.FINGERPRINT).put("localeTags", cfg.locales.toLanguageTags())
                        .put("densityDpi", cfg.densityDpi).put("fontScale", cfg.fontScale.toDouble())
                        .put("direction", "LTR").put("dark", false)
                        .put("groupOriginWindow", org.json.JSONArray(listOf(gr.left, gr.top))).put("cropLocal", array(local))
                        .put("title", relative(heading)).put("group", relative(gr))
                        .put("option", relative(Rect(gr.left, gr.top, gr.right, gr.top + divider)))
                        .put("nextMember", relative(Rect(gr.left, gr.top + divider, gr.right, gr.bottom)))
                        .put("apply", footer("tile.apply")).put("error", footer("tile.failure")).put("retry", footer("tile.retry"))
                        .put("followingStorageHeading", relative(screen(face("storage.title")))).put("toolbarDone", relative(screen(done)))
                        .put("fieldArgb", paintColor("fill")).put("borderArgb", paintColor("border"))
                        .put("pinLabel", pin.contentDescription).put("pinEnabled", pin.isEnabled)
                    if (onlyCreate) {
                        val button = face("tile.create") as Button
                        val label = activity.getString(R.string.tiles_ui_create)
                        assertEquals(label, button.text.toString())
                        assertEquals(!disabled, button.isEnabled)
                        assertFalse(button.isPressed || button.isFocused || button.isHovered)
                        assertEquals("en-US", cfg.locales.toLanguageTags())
                        assertTrue(crop.contains(screen(button)))
                        val layout = requireNotNull(button.layout)
                        assertTrue(if (compact) layout.lineCount > 1 else layout.lineCount == 1)
                        record = org.json.JSONObject().put("schema", "reverb.quickTileCreate.windowArgb32be.v1")
                            .put("case", if (compact) "compact" else "regular").put("state", if (disabled) "disabled" else "enabled")
                            .put("api", android.os.Build.VERSION.SDK_INT).put("build", android.os.Build.FINGERPRINT)
                            .put("densityDpi", cfg.densityDpi).put("localeTags", cfg.locales.toLanguageTags())
                            .put("fontScale", cfg.fontScale.toDouble()).put("direction", if (compact) "RTL" else "LTR")
                            .put("dark", false).put("sectionWidthDp", widthDp).put("sectionWidthPx", viewport.width)
                            .put("groupWindow", array(gr)).put("cropWindow", array(crop)).put("buttonWindow", array(screen(button)))
                            .put("label", label).put("actionEnabled", button.isEnabled).put("labelArgb", button.currentTextColor)
                            .put("lineCount", layout.lineCount).put("firstBaselineWindow", screen(button).top + button.baseline)
                            .put("lastBaselineWindow", screen(button).top + button.baseline +
                                layout.getLineBaseline(layout.lineCount - 1) - layout.getLineBaseline(0))
                            .put("pinLabel", pin.contentDescription).put("pinEnabled", pin.isEnabled)
                            .put("fieldArgb", paintColor("fill")).put("borderArgb", paintColor("border"))
                    }
                    bitmap = android.graphics.Bitmap.createBitmap(crop.width(), crop.height(), android.graphics.Bitmap.Config.ARGB_8888)
                    android.view.PixelCopy.request(activity.window, Rect(crop), bitmap, { result ->
                        status = result
                        copied.countDown()
                    }, android.os.Handler(android.os.Looper.getMainLooper()))
                }
                assertTrue("No window PixelCopy result", copied.await(5, TimeUnit.SECONDS))
                try {
                    assertEquals(android.view.PixelCopy.SUCCESS, status)
                    runOnDeviceMain {
                        val now = screen(shell())
                        assertEquals(crop.left, now.left)
                        if (onlyCreate) {
                            assertEquals(crop.bottom, now.bottom)
                            assertEquals(crop.right, now.right)
                            assertEquals(record.getJSONArray("groupWindow").toString(), array(now).toString())
                            val localDivider = (shell().javaClass.getDeclaredField("dividers").apply { isAccessible = true }
                                .get(shell()) as IntArray).single()
                            assertEquals(crop.top, now.top + localDivider)
                            assertEquals(record.getInt("labelArgb"), face("tile.create").currentTextColor)
                            assertEquals(record.getJSONArray("buttonWindow").toString(), array(screen(face("tile.create"))).toString())
                            assertEquals(!disabled, face("tile.create").isEnabled)
                        } else assertEquals(crop.top, now.top)
                        assertFalse(viewport.isLayoutRequested)
                    }
                    val md = java.security.MessageDigest.getInstance("SHA-256")
                    val pixels = IntArray(bitmap.width)
                    val bytes = java.nio.ByteBuffer.allocate(4 * pixels.size).order(java.nio.ByteOrder.BIG_ENDIAN)
                    for (y in 0 until bitmap.height) {
                        bitmap.getPixels(pixels, 0, pixels.size, 0, y, pixels.size, 1)
                        bytes.clear()
                        for (argb in pixels) bytes.putInt(argb)
                        md.update(bytes.array())
                    }
                    val digest = md.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
                    val png = java.io.File(activity.cacheDir, "quick-tile-section-$digest.png")
                    png.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                    android.util.Log.i(if (onlyCreate) "QuickTileCreatePair" else "QuickTileSectionPair", record.put("cropSha256", digest).put("png", png.absolutePath).toString())
                } finally { bitmap.recycle() }
                if (onlyCreate) runOnDeviceMain {
                    if (!disabled) {
                        originalMode = page.items.single { it.id.startsWith("option.mode.") && it.checked }.id
                        val other = page.items.single { it.id.startsWith("option.mode.") && !it.checked }
                        assertTrue(activity.dispatchNativeAction(other.id, ""))
                    } else {
                        if (InstrumentationRegistry.getArguments().getString("exterior") == "1") {
                            val g = shell()
                            val note = face("tile.apply")
                            val text = activity.getString(R.string.tiles_ui_apply_first)
                            assertEquals(text, item("tile.apply").label)
                            assertEquals(text, note.text.toString())
                            assertSame(face("tiles.title").parent, note.parent)
                            assertFalse(inside(note, g))
                            assertTrue(note.isAttachedToWindow && note.isShown && !note.isLayoutRequested)
                            assertFalse(item("tile.create").enabled || face("tile.create").isEnabled)
                            val group = screen(g)
                            assertEquals(record.getJSONArray("groupWindow").toString(), array(group).toString())
                            val box = screen(note)
                            assertTrue(box.width() > 0 && box.height() > 0 && box.top >= group.bottom)
                            box.offset(-group.left, -group.bottom)
                            val layout = requireNotNull(note.layout)
                            val lines = org.json.JSONArray()
                            for (i in 0 until layout.lineCount) lines.put(org.json.JSONArray(listOf(layout.getLineStart(i),
                                layout.getLineEnd(i), note.baseline + layout.getLineBaseline(i) - layout.getLineBaseline(0))))
                            assertTrue(lines.length() > 0)
                            val companion = org.json.JSONObject().put("schema","reverb.quickTileApply.geometry.v1")
                                .put("text",text).put("boxFromGroupBottomLeft",array(box)).put("lines",lines)
                            for (key in listOf("case","state","api","build","densityDpi","localeTags","fontScale","direction","dark","sectionWidthPx","pinLabel","pinEnabled"))
                            companion.put(key, record.get(key))
                        companion.put("createDigest", record.getString("cropSha256"))
                            android.util.Log.i("QuickTileApplyPair",companion.toString())
                        }
                        face("tile.create").performClick() // Boolean is not admission.
                        assertFalse(activity.dispatchNativeAction("tile.create", ""))
                        assertTrue(page.items.none { it.id == "tile.seconds" || it.id == "tile.save" })
                        assertTrue(activity.dispatchNativeAction(originalMode, ""))
                    }
                } else if (!open) runOnDeviceMain { assertTrue(face("tile.create").performClick()) }
            }
            if (onlyCreate) {
                await("Capacity draft restored before fresh Create") { item("tile.create").enabled && face("tile.create").isEnabled }
                runOnDeviceMain { assertTrue(face("tile.create").performClick()) }
                await("Genuine inline wheel replaced idle Create") {
                    mounted("tile.seconds") && page.items.none { it.id == "tile.create" }
                }
            }
        } finally {
            runOnDeviceMain {
                activity.resources.updateConfiguration(original, null)
                root.dispatchConfigurationChanged(original)
            }
        }
    }

    @Test
    @androidx.test.filters.SdkSuppress(minSdkVersion = 34)
    @Suppress("DEPRECATION")
    fun realSectionTitleWrapsNaturallyAndLeadsItsOwnSurface() = withSettings { _, option ->
        val base = Configuration(activity.resources.configuration)
        fun all(v: View): Sequence<View> = sequence {
            yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(all(v.getChildAt(i)))
        }
        fun win(v: View): Rect {
            val p = IntArray(2).also(v::getLocationInWindow)
            return Rect(p[0], p[1], p[0] + v.width, p[1] + v.height)
        }
        fun box(r: Rect) = org.json.JSONArray(listOf(r.left, r.top, r.right, r.bottom))
        fun metrics(compact: Boolean): Pair<org.json.JSONObject, Rect> {
            val label = activity.getString(R.string.tiles_ui_title)
            assertEquals("Quick Settings tiles", label)
            val title = all(content).filterIsInstance<TextView>().single { it.isShown && it.text.toString() == label }
            val group = all(content).filterIsInstance<app.smallthingz.nativecomponents.reverb.NativeSettingsTileSection>().single { it.isShown }
            val pin = requireNotNull(root.findViewWithTag<Button>("tile.pin.${option.slot}.${option.revision}"))
            assertTrue(pin.isEnabled && !pin.isFocused && !pin.isPressed)
            assertFalse(generateSequence<View>(title) { it.parent as? View }.any { it === group })
            assertTrue(root.hasWindowFocus() && root.isHardwareAccelerated && !viewport.isLayoutRequested)
            assertFalse(root.rootWindowInsets.isVisible(android.view.WindowInsets.Type.ime()))
            val cfg = title.resources.configuration
            assertEquals("en-US", cfg.locales.get(0).toLanguageTag())
            val rtl = title.layoutDirection == View.LAYOUT_DIRECTION_RTL
            assertEquals(compact, rtl)
            val scale = if (compact) 1.35f else 1f
            assertEquals(scale, cfg.fontScale, 0f)
            assertEquals(dp(if (compact) 160 else 320), viewport.width)
            val v = win(viewport)
            val t = win(title)
            val g = win(group)
            assertEquals(dp(16), if (rtl) v.right - t.right else t.left - v.left)
            assertEquals(dp(8), g.top - t.bottom)
            assertTrue(t.width() in 1..(v.width() - 2 * dp(16)))
            val layout = requireNotNull(title.layout)
            assertEquals(500, title.typeface.weight)
            assertEquals(android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP,
                16f, title.resources.displayMetrics), title.textSize, 1f)
            assertFalse(title.includeFontPadding)
            assertEquals(layout.height + title.compoundPaddingTop + title.compoundPaddingBottom, t.height())
            if (compact) assertTrue(layout.lineCount > 1)
            else {
                assertEquals(1, layout.lineCount)
                assertTrue(t.width() < v.width() - 2 * dp(16))
            }
            val lines = org.json.JSONArray()
            for (i in 0 until layout.lineCount) {
                assertEquals(0, layout.getEllipsisCount(i))
                lines.put(org.json.JSONArray(listOf(layout.getLineStart(i), layout.getLineEnd(i),
                    layout.getLineVisibleEnd(i), layout.getLineBaseline(i))))
            }
            assertEquals(label.length, layout.getLineEnd(layout.lineCount - 1))
            val crop = Rect(v.left, t.top, v.right, g.top + dp(4))
            assertTrue(crop.contains(t) && v.contains(crop) && win(root).contains(crop))
            fun sees(view: View, part: Rect): Boolean {
                val local = Rect()
                val origin = win(view)
                return view.getLocalVisibleRect(local) && local.contains(Rect(part).apply { offset(-origin.left, -origin.top) })
            }
            assertTrue(sees(viewport, crop) && sees(title, t) &&
                sees(group, Rect(g.left, g.top, g.right, crop.bottom)))
            // Only allow the actual title, shell and their drawing ancestors above their
            // common backing. Reject e.g. an overlapping pinned toolbar/feedback sibling.
            fun occludes(s: View): Boolean {
                if (s === title || s === group || !s.isShown || s.alpha == 0f || !Rect.intersects(win(s), crop)) return false
                return s !is ViewGroup || !s.willNotDraw() || s.background != null || s.foreground != null ||
                    (0 until s.childCount).any { occludes(s.getChildAt(it)) }
            }
            for (subject in listOf<View>(title, group)) {
                var child = subject
                while (child.parent is ViewGroup) {
                    val parent = child.parent as ViewGroup
                    check(child.alpha == 1f && child.matrix.isIdentity)
                    for (i in 0 until parent.childCount) {
                        val s = parent.getChildAt(i)
                        if (s.z > child.z || (s.z == child.z && i > parent.indexOfChild(child))) check(!occludes(s))
                    }
                    child = parent
                }
            }
            val previous = root.findViewWithTag<View>("restart.auto")
            val offset = title.baseline - layout.getLineBaseline(0)
            val record = org.json.JSONObject().put("schema", "reverb.quickTileHeading.windowArgb32be.v1")
                .put("case", if (compact) "compact" else "regular").put("api", android.os.Build.VERSION.SDK_INT)
                .put("build", android.os.Build.FINGERPRINT).put("localeTags", cfg.locales.toLanguageTags())
                .put("densityDpi", cfg.densityDpi).put("fontScale", cfg.fontScale.toDouble()).put("dark", false)
                .put("direction", if (rtl) "RTL" else "LTR").put("sectionWidthDp", if (compact) 160 else 320).put("sectionWidthPx", v.width()).put("titleText", label)
                .put("titleWindow", box(t)).put("groupWindow", box(g)).put("cropWindow", box(crop))
                .put("sectionOriginWindow", org.json.JSONObject.NULL)
                .put("precedingControlClass", previous?.javaClass?.name ?: org.json.JSONObject.NULL)
                .put("precedingControlVisible", previous?.getLocalVisibleRect(Rect()) == true)
                .put("precedingControlWindow", previous?.let { box(win(it)) } ?: org.json.JSONObject.NULL)
                .put("lineCount", layout.lineCount).put("lines", lines).put("firstBaseline", title.baseline)
                .put("lastBaseline", offset + layout.getLineBaseline(layout.lineCount - 1))
                .put("pinLabel", pin.contentDescription).put("pinEnabled", pin.isEnabled)
            return record to crop
        }
        try {
            for (compact in listOf(false, true)) {
                val widthDp = if (compact) 160 else 320
                runOnDeviceMain {
                    val config = Configuration(base).apply { fontScale = if (compact) 1.35f else 1f }
                    activity.resources.updateConfiguration(config, null)
                    root.dispatchConfigurationChanged(config)
                    val host = viewport.parent as ViewGroup
                    host.layoutDirection = if (compact) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                    host.layoutParams = host.layoutParams.apply { width = dp(widthDp) }
                    val renderer = MainActivity::class.java.getDeclaredField("renderer").apply { isAccessible = true }
                        .get(activity) as NativeReverbWindow
                    renderer.setDark(false)
                }
                await("Actual laid-out tile title at requested width") {
                    viewport.width == dp(widthDp) && !viewport.isLayoutRequested &&
                        (viewport.layoutDirection == View.LAYOUT_DIRECTION_RTL) == compact && face("tiles.title").height > 0
                }
                runOnDeviceMain { viewport.scrollTo(0, bounds(face("tiles.title")).top - dp(96)) }
                val committed = CountDownLatch(1)
                runOnDeviceMain {
                    root.viewTreeObserver.registerFrameCommitCallback { committed.countDown() }
                    root.invalidate()
                }
                assertTrue(committed.await(5, TimeUnit.SECONDS))
                lateinit var image: android.graphics.Bitmap
                lateinit var record: org.json.JSONObject
                var status = -1
                val copied = CountDownLatch(1)
                runOnDeviceMain {
                    val (sample, rect) = metrics(compact)
                    record = sample
                    image = android.graphics.Bitmap.createBitmap(rect.width(), rect.height(), android.graphics.Bitmap.Config.ARGB_8888)
                    android.view.PixelCopy.request(activity.window, rect, image, { status = it; copied.countDown() },
                        android.os.Handler(android.os.Looper.getMainLooper()))
                }
                assertTrue(copied.await(5, TimeUnit.SECONDS))
                try {
                    assertEquals(android.view.PixelCopy.SUCCESS, status)
                    runOnDeviceMain { assertEquals(record.toString(), metrics(compact).first.toString()) }
                    val md = java.security.MessageDigest.getInstance("SHA-256")
                    val scan = IntArray(image.width)
                    val bytes = java.nio.ByteBuffer.allocate(4 * scan.size).order(java.nio.ByteOrder.BIG_ENDIAN)
                    for (y in 0 until image.height) {
                        image.getPixels(scan, 0, scan.size, 0, y, scan.size, 1)
                        bytes.clear()
                        for (color in scan) bytes.putInt(color)
                        md.update(bytes.array())
                    }
                    val sha = md.digest().joinToString("") { "%02x".format(java.util.Locale.ROOT, it.toInt() and 255) }
                    val png = java.io.File(activity.cacheDir, "quick-tile-heading-$sha.png")
                    png.outputStream().use { check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                    android.util.Log.i("QuickTileHeadingPair", record.put("receiptUptimeMs", SystemClock.uptimeMillis()).put("cropSha256", sha).put("png", png.absolutePath).toString())
                } finally { image.recycle() }
            }
        } finally {
            runOnDeviceMain {
                activity.resources.updateConfiguration(base, null)
                root.dispatchConfigurationChanged(base)
            }
        }
    }
}
