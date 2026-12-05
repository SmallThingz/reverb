package app.smallthingz.reverb

import android.content.Intent
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercise pointer timers and native action tokens on Buttons actually allocated by the Rust window. */
@RunWith(AndroidJUnit4::class)
class NativeLibraryMountedIdentityGestureTest {
    @Test fun sameIdReplacementCancelsHeldTapAndFreshTapUsesReplacement() = checkGesture(false, true)
    @Test fun sameIdReplacementCancelsHeldLeadingLongPressAndFreshPressUsesReplacement() = checkGesture(true, true)
    @Test fun sameAssetMetadataRebindPreservesHeldTapAndLeadingLongPress() {
        checkGesture(false, false)
        checkGesture(true, false)
    }

    // Inspect the actual retained roots and their installed delegates (public getter on API 29+).
    @androidx.test.filters.SdkSuppress(minSdkVersion = 29)
    @Test fun equalMembershipRetainsRowResourcesAndOnlyChangedButtonsRebind() = withMount(false) {
        val records = ('A'..'F').associateWith { key ->
            first.copy(id = "/$key.wav", displayName = "$key.wav", fileIdentity = "asset-$key")
        }
        runOnDeviceMain {
            catalog = records.values.toList()
            screen.action("library.refresh", "")
        }
        instrumentation.waitForIdleSync()
        runOnDeviceMain {
            val page = screen.page()
            val ids = records.mapValues { (_, r) -> page.items.single { it.label == r.displayName }.id }
            val keys = ids.entries.associate { (key, id) -> id to key }
            fun publish(selected: Set<Char>, blocked: Set<Char>, revision: Int) {
                window.present("library", page.copy(items = page.items.map { item ->
                    val key = keys[item.id] ?: return@map item
                    item.copy(kind = if (key in selected) "library-recording-selected" else "library-recording",
                        enabled = key !in blocked, value = "metadata $revision")
                }))
            }
            window.setDark(false)
            val selected = mutableSetOf('A', 'B', 'C')
            val blocked = mutableSetOf('D', 'E')
            publish(selected, blocked, 0)
            val buttons = records.mapValues { (_, r) -> button(r) }
            val ripples = buttons.mapValues { it.value.background as android.graphics.drawable.RippleDrawable }
            val markers = buttons.mapValues { checkNotNull(it.value.compoundDrawablesRelative[0]) }
            val delegates = buttons.mapValues { it.value.accessibilityDelegate }
            fun checkRows(wantSelected: Set<Char>, wantBlocked: Set<Char>, rev: Int) {
                assertEquals(wantSelected, buttons.filterValues { it.isSelected }.keys)
                assertEquals(wantBlocked, buttons.filterValues { !it.isEnabled }.keys)
                for ((key, view) in buttons) {
                    assertSame(view, button(records.getValue(key)))
                    // Equal membership alone can hit present()'s equal-page early return.
                    assertEquals("${records.getValue(key).displayName}\nmetadata $rev", view.text.toString())
                    assertSame(ripples.getValue(key), view.background)
                    assertEquals(key !in wantBlocked, view.accessibilityDelegate != null)
                }
            }
            checkRows(setOf('A','B','C'), setOf('D','E'), 0)
            val nextSelected = selected.toMutableSet()
            val nextBlocked = blocked.toMutableSet()
            window.setDark(true)
            publish(nextSelected, nextBlocked, 1)
            nextSelected.remove('B')
            nextBlocked.add('F')
            selected.clear()
            blocked.clear()
            checkRows(setOf('A','B','C'), setOf('D','E'), 1)
            for ((key, view) in buttons) {
                assertSame(markers.getValue(key), view.compoundDrawablesRelative[0])
                assertSame(delegates.getValue(key), view.accessibilityDelegate)
            }
            val a = buttons.getValue('A')
            assertFalse(a.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertTrue(a.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLEAR_SELECTION, null))
            val aSelect = ids.getValue('A') to "select"
            assertEquals(listOf(aSelect), delivered)

            publish(nextSelected, nextBlocked, 2)
            nextSelected.clear()
            nextBlocked.clear()
            checkRows(setOf('A','C'), setOf('D','E','F'), 2)
            for ((key, view) in buttons) {
                assertEquals("marker $key", key == 'B', markers.getValue(key) !== view.compoundDrawablesRelative[0])
                assertEquals("delegate $key", key == 'F', delegates.getValue(key) !== view.accessibilityDelegate)
            }
            val f = buttons.getValue('F')
            assertFalse(f.isLongClickable)
            assertFalse(f.performLongClick())
            assertFalse(checkNotNull(delegates['F']).performAccessibilityAction(f, AccessibilityNodeInfo.ACTION_SELECT, null))
            val b = buttons.getValue('B')
            assertFalse(b.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLEAR_SELECTION, null))
            assertTrue(b.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            val bSelect = ids.getValue('B') to "select"
            assertEquals(listOf(aSelect, bSelect), delivered)

            // The real renderer replaces the Button for a changed asset. Don't simulate reuse by hand.
            val replacement = records.getValue('A').copy(displayName = "Replacement.wav", fileIdentity = "new-asset")
            catalog = listOf(replacement)
            screen.action("library.refresh", "")
            val freshId = present().items.single { it.label == replacement.displayName }.id
            assertNotEquals(ids.getValue('A'), freshId)
            val fresh = button(replacement)
            assertNotSame(a, fresh)
            assertNotSame(ripples.getValue('A'), fresh.background)
            assertNotSame(delegates.getValue('A'), fresh.accessibilityDelegate)
            assertFalse(a.isAttachedToWindow)
            assertFalse(b.isAttachedToWindow)
            assertFalse(b.performLongClick())
            assertFalse(checkNotNull(delegates['A']).performAccessibilityAction(a, AccessibilityNodeInfo.ACTION_CLEAR_SELECTION, null))
            assertTrue(fresh.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertEquals(listOf(aSelect, bSelect, freshId to "select"), delivered)
        }
    }

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private class Mount(val activity: ComponentActivity, deliver: Boolean) : AutoCloseable {
        val first = RecordingEntity("/gesture.wav", "Original.wav", "audio/wav", 1000, 2000, 8000,
            "PCM", RecordingStorageType.FILE, "/Music", "original")
        val other = first.copy(id = "/other.wav", displayName = "Other.wav", fileIdentity = "other")
        var catalog = listOf(first, other)
        var pending: CompletableDeferred<List<RecordingEntity>>? = null
        val delivered = mutableListOf<Pair<String, String>>()
        private val host = object : NativeScreenHost {
            override val activity = this@Mount.activity
            override fun invalidate() {}
            override fun previewTheme(mode: AppThemeMode?) {}
            override fun navigate(route: String) = error(route)
            override fun launchPicker(code: Int, intent: Intent) = error("Unexpected picker")
            override fun requestPermissions(code: Int, names: Array<String>) = error("Unexpected permission")
        }
        val screen = NativeLibraryScreen(host, knownRecordings = { catalog },
            refreshRecordings = { pending?.await() ?: catalog }, playbackState = MutableStateFlow(RecordingPlaybackState()))
        private val frame = FrameLayout(activity)
        val window = NativeReverbWindow(activity, frame, NativeBlobBinding(activity)) { id, value ->
            delivered.add(id to value)
            if (deliver) screen.action(id, value)
            true
        }

        fun present() = screen.page().also { window.present("library", it) }

        fun start() {
            activity.setContentView(frame)
            screen.start()
            window.setStarted(true)
            present()
        }

        private fun buttons(view: View): Sequence<Button> = sequence {
            if (view is Button) yield(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(buttons(view.getChildAt(i)))
        }

        fun button(record: RecordingEntity) = buttons(checkNotNull(window.libraryViewport))
            .single { it.text.toString().substringBefore('\n') == record.displayName }

        override fun close() {
            try { screen.close() } finally { window.close() }
        }
    }

    private fun withMount(deliver: Boolean, block: Mount.() -> Unit) {
        val activity = instrumentation.startActivitySync(Intent(instrumentation.targetContext, ComponentActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as ComponentActivity
        var opened: Mount? = null
        try {
            runOnDeviceMain { opened = Mount(activity, deliver).also { it.start() } }
            instrumentation.waitForIdleSync()
            checkNotNull(opened).block()
        } finally {
            runOnDeviceMain { try { opened?.close() } finally { activity.finish() } }
        }
    }

    @Test fun delayedReorderRetainsSelectedButtonAndRejectsRetiredClick() = withMount(true) {
        runOnDeviceMain {
            val old = present()
            val oldModel = checkNotNull(old.libraryWindow)
            val retained = button(other)
            val retired = button(first)
            val selectedId = old.items.single { it.label == other.displayName }.id
            val result = CompletableDeferred<List<RecordingEntity>>()
            pending = result
            screen.action("library.refresh", "")
            assertTrue(retained.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            present()
            assertTrue(retained.isSelected)
            val replacement = first.copy(fileIdentity = "replacement", displayName = "Replacement.wav")
            result.complete(listOf(other, replacement))
            val changed = present()
            assertNotEquals(oldModel.revision, checkNotNull(changed.libraryWindow).revision)
            assertSame(retained, button(other))
            assertTrue(retained.isSelected)
            assertFalse(retired.isAttachedToWindow)
            val fresh = button(replacement)
            assertNotSame(retired, fresh)
            assertFalse(fresh.isSelected)
            retired.performClick()
            assertEquals(listOf(selectedId to "select"), delivered)
            oldModel.request(oldModel.revision, 1, 2)
            assertEquals(changed, present())
            fresh.performClick()
            val selected = present().items.filter { it.kind == "library-recording-selected" }
            assertEquals(listOf(other.displayName, replacement.displayName), selected.map { it.label })
            assertEquals(listOf(selectedId to "select", selected.last().id to ""), delivered)
        }
    }

    @Test fun idleEqualMembershipKeepsMountedResources() = withMount(false) {
        lateinit var row: Button
        lateinit var retained: List<Any?>
        fun resources() = listOf(row.background, row.compoundDrawablesRelative[0], row.accessibilityDelegate)
        runOnDeviceMain {
            row = button(first)
            retained = resources()
            assertTrue(retained.all { it != null })
            val page = screen.page()
            window.present("library", page.copy(items = page.items.map { it.copy() }))
        }
        instrumentation.waitForIdleSync()
        runOnDeviceMain {
            assertSame(row, button(first))
            resources().forEachIndexed { i, value -> assertSame(retained[i], value) }
            assertTrue(delivered.isEmpty())
        }
    }

    @Test fun movedBodyPressOpensPopupAtLatestPointAcrossMetadataRebind() = withMount(false) {
        runOnDeviceMain {
            val row = button(first)
            val down = SystemClock.uptimeMillis()
            val x = if (row.layoutDirection == View.LAYOUT_DIRECTION_RTL) row.width - 2f else 2f
            val y = row.height / 3f
            fun touch(action: Int, px: Float, py: Float) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, px, py, 0)
                try { row.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN, row.width / 2f, row.height / 2f)
            touch(MotionEvent.ACTION_MOVE, x, y)
            val next = first.copy(displayName = "Updated.wav")
            catalog = listOf(next, other)
            screen.action("library.refresh", "")
            val page = present()
            assertSame(row, button(next))
            val id = page.items.single { it.label == next.displayName }.id
            assertTrue(row.performLongClick())
            assertEquals(listOf(id to "long-press"), delivered)
            window.present("library", page.copy(anchoredMenu = NativeAnchoredMenuModel(id,
                listOf(NativeItem("menu.test", "Choose")), "menu.dismiss")))
            fun field(obj: Any, name: String): Any = obj.javaClass.getDeclaredField(name).run {
                isAccessible = true
                checkNotNull(get(obj))
            }
            val popup = field(field(window, "anchoredMenu"), "menu") as NativeAnchoredMenu
            assertTrue(popup.panel != null)
            val mount = field(popup, "current")
            assertSame(row, field(mount, "anchor"))
            assertEquals(android.graphics.PointF(x, y), field(mount, "origin"))
            touch(MotionEvent.ACTION_CANCEL, x, y)
        }
    }

    @Test fun disabledRetainedButtonRevokesItsAccessibilityDelegateBeforeReenable() = withMount(false) {
        runOnDeviceMain {
            val page = screen.page()
            val id = page.items.single { it.label == first.displayName }.id
            val row = button(first)
            val old = checkNotNull(row.accessibilityDelegate)
            window.present("library", page.copy(items = page.items.map { if (it.id == id) it.copy(enabled = false) else it }))
            assertSame(row, button(first))
            assertNull(row.accessibilityDelegate)
            window.present("library", page)
            assertSame(row, button(first))
            assertNotSame(old, row.accessibilityDelegate)
            assertFalse(old.performAccessibilityAction(row, AccessibilityNodeInfo.ACTION_SELECT, null))
            assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertTrue(row.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null))
            assertEquals(listOf(id to "select", id to ""), delivered)
        }
    }

    private fun checkGesture(leading: Boolean, replace: Boolean) = withMount(false) {
        val next = first.copy(displayName = "Updated.wav", fileIdentity = if (replace) "replacement" else first.fileIdentity)
        var down = 0L
        fun touch(target: Button, action: Int) {
            val now = SystemClock.uptimeMillis()
            if (action == MotionEvent.ACTION_DOWN) down = now
            val x = when {
                !leading -> target.width / 2f
                target.layoutDirection == View.LAYOUT_DIRECTION_RTL -> target.width - 1f
                else -> 1f
            }
            val event = MotionEvent.obtain(down, now, action, x, target.height / 2f, 0)
            try {
                val consumed = target.dispatchTouchEvent(event)
                if (action == MotionEvent.ACTION_DOWN) assertTrue(consumed)
            } finally { event.recycle() }
        }
        fun finish(target: Button) {
            if (leading) SystemClock.sleep(ViewConfiguration.getTapTimeout().toLong() +
                ViewConfiguration.getLongPressTimeout() + 100)
            runOnDeviceMain { touch(target, MotionEvent.ACTION_UP) }
            instrumentation.waitForIdleSync()
        }
        lateinit var previous: Button
        lateinit var current: Button
        lateinit var newId: String
        runOnDeviceMain {
            previous = button(first)
            assertTrue(previous.isAttachedToWindow)
            touch(previous, MotionEvent.ACTION_DOWN)
            val oldId = screen.page().items.single { it.label == first.displayName }.id
            catalog = listOf(next, other)
            screen.action("library.refresh", "")
            val page = screen.page()
            newId = page.items.single { it.label == next.displayName }.id
            window.present("library", page)
            current = button(next)
            if (replace) {
                assertNotEquals(oldId, newId)
                assertNotSame(previous, current)
                assertFalse(previous.isAttachedToWindow)
            } else {
                assertEquals(oldId, newId)
                assertSame(previous, current)
            }
            assertTrue(current.isAttachedToWindow)
        }
        instrumentation.waitForIdleSync()
        finish(previous)
        if (replace) {
            runOnDeviceMain {
                assertTrue(delivered.isEmpty())
                touch(current, MotionEvent.ACTION_DOWN)
            }
            finish(current)
        }
        runOnDeviceMain { assertEquals(listOf(newId to if (leading) "select" else ""), delivered) }
    }
}
