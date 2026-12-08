package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenu
import app.smallthingz.nativecomponents.reverb.NativeAnchoredMenuModel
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
            fun publish(selected: Set<Char>, blocked: Set<Char>, revision: Int, typed: Boolean = true) {
                window.present("library", page.copy(items = page.items.map { item ->
                    val key = keys[item.id] ?: return@map item
                    item.copy(kind = if (key in selected) "library-recording-selected" else "library-recording",
                        enabled = key !in blocked, value = "metadata $revision",
                        recordingSummary = if (typed) requireNotNull(item.recordingSummary).copy(subtitle = "metadata $revision") else null)
                }))
            }
            window.setDark(false)
            val selected = mutableSetOf('A', 'B', 'C')
            val blocked = mutableSetOf('D', 'E')
            publish(selected, blocked, 0, typed = false)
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
                    // Button text remains the transparent action caption; it no longer proves a painted rebind.
                    val plane = view.parent as ViewGroup
                    val faces = (0 until plane.childCount).map(plane::getChildAt)
                        .filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>()
                    val face = faces.single { (it.getChildAt(0) as android.widget.TextView).text.toString() ==
                        records.getValue(key).displayName }
                    assertTrue(face.isAttachedToWindow)
                    assertNull(view.compoundDrawablesRelative[0])
                    assertEquals("metadata $rev", (face.getChildAt(1) as android.widget.TextView).text.toString())
                    assertSame(ripples.getValue(key), view.background)
                    assertEquals(key !in wantBlocked, view.accessibilityDelegate != null)
                }
            }
            publish(selected, blocked, 0)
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
            // Observe exact released marker identities on the actual stock fallback, not hidden typed drawables.
            publish(setOf('A','B','C'), setOf('D','E'), 1, typed = false)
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
            // Observe exact released marker identities on the actual stock fallback, not hidden typed drawables.
            publish(setOf('A','C'), setOf('D','E','F'), 2, typed = false)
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

    @Test fun mountedRecordingBodyNodeTracksModeEvenOnTheUnmarkedSibling() = withMount(false) {
        runOnDeviceMain {
            val page = present()
            val id = page.items.single { it.label == first.displayName }.id
            val marked = button(first)
            val sibling = button(other)
            val click = AccessibilityNodeInfo.ACTION_CLICK
            val hold = AccessibilityNodeInfo.ACTION_LONG_CLICK
            val select = AccessibilityNodeInfo.ACTION_SELECT
            val clear = AccessibilityNodeInfo.ACTION_CLEAR_SELECTION
            fun inspect(row: Button, selected: Boolean, clickId: Int, longId: Int) {
                assertTrue(row.isAttachedToWindow && row.isShown && row.isEnabled)
                val node = row.createAccessibilityNodeInfo()
                try {
                    assertEquals(selected, node.isSelected)
                    assertFalse(node.isCheckable)
                    assertFalse(node.isChecked)
                    assertNotEquals("android.widget.CheckBox", node.className?.toString())
                    val actions = node.actionList
                    fun label(action: Int) = actions.single { it.id == action }.label?.toString()
                    assertEquals(activity.getString(clickId), label(click))
                    assertEquals(activity.getString(longId), label(hold))
                    assertEquals(1, actions.count { it.id == if (selected) clear else select })
                    assertFalse(actions.any { it.id == if (selected) select else clear })
                } finally { node.recycle() }
            }
            fun ordinary() {
                assertSame(marked, button(first)); assertSame(sibling, button(other))
                for (row in listOf(marked, sibling)) inspect(row, false,
                    R.string.recording_open_player, R.string.open_options)
            }
            ordinary()
            screen.action(id, "select") // actual marking only: never open a player or menu
            present()
            assertSame(marked, button(first)); assertSame(sibling, button(other))
            inspect(marked, true, R.string.recording_deselect, R.string.recording_deselect)
            inspect(sibling, false, R.string.recording_select, R.string.recording_select)
            screen.action(id, "select")
            val restored = present()
            ordinary()
            // Publish fallback then disabled typed data for the same id. Neither can
            // advertise labels borrowed from the now-retired live enabled lease.
            val labels = setOf(R.string.recording_open_player, R.string.open_options,
                R.string.recording_select, R.string.recording_deselect).map { activity.getString(it) }
            for (typed in listOf(false, true)) {
                window.present("library", restored.copy(items = restored.items.map {
                    if (it.id != id) it else if (typed) it.copy(enabled = false) else it.copy(recordingSummary = null)
                }))
                assertSame(marked, button(first))
                assertEquals(!typed, marked.isEnabled)
                val node = marked.createAccessibilityNodeInfo()
                try {
                    assertFalse(node.actionList.any { (it.id == click || it.id == hold) &&
                        it.label?.toString() in labels })
                } finally { node.recycle() }
            }
            assertTrue(delivered.isEmpty())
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
        lateinit var item: NativeItem
        lateinit var page: NativePage
        lateinit var ripple: android.graphics.drawable.RippleDrawable
        lateinit var delegate: View.AccessibilityDelegate
        fun face(): app.smallthingz.nativecomponents.reverb.RecordingSummary {
            val plane = row.parent as ViewGroup
            return (0 until plane.childCount).asSequence().map(plane::getChildAt)
                .filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>()
                .single { (it.getChildAt(0) as android.widget.TextView).text.toString() == first.displayName }
        }
        fun publish(next: NativeItem) = window.present("library", page.copy(items =
            page.items.map { if (it.id == item.id) next else it }))
        lateinit var initial: app.smallthingz.nativecomponents.reverb.RecordingSummary
        runOnDeviceMain {
            row = button(first)
            page = screen.page()
            item = page.items.single { it.label == first.displayName }
            initial = face()
            ripple = row.background as android.graphics.drawable.RippleDrawable
            delegate = requireNotNull(row.accessibilityDelegate)
            window.present("library", page.copy(items = page.items.map { it.copy() }))
        }
        instrumentation.waitForIdleSync()
        fun checkOwner(playing: String?, selected: Boolean) {
            assertSame(row, button(first))
            assertSame(ripple, row.background)
            assertSame(delegate, row.accessibilityDelegate)
            assertTrue(row.isEnabled && row.isClickable)
            assertEquals(selected, row.isSelected)
            assertNull(row.compoundDrawablesRelative[0])
            if (android.os.Build.VERSION.SDK_INT >= 30) assertEquals(playing, row.stateDescription?.toString())
        }
        // Compare only the actual mounted face's isolated leading slot; no Button overlay,
        // hardware, AT tree, or released pixel equivalence inferred from these samples.
        fun leading(): IntArray {
            val f = face()
            val w = (72 * f.resources.displayMetrics.density + .5f).toInt()
            check(f.isShown && f.isLaidOut && f.width >= w && f.height > 0)
            val image = android.graphics.Bitmap.createBitmap(w, f.height, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                val c = android.graphics.Canvas(image)
                if (f.layoutDirection == View.LAYOUT_DIRECTION_RTL) c.translate((w - f.width).toFloat(), 0f)
                f.draw(c)
                return IntArray(w * f.height).also {
                    image.getPixels(it, 0, w, 0, 0, w, f.height)
                    check(it.any { px -> px != 0 } && it.any { px -> px == 0 })
                }
            } finally { image.recycle() }
        }
        val playing = activity.getString(R.string.native_library_row_playing)
        lateinit var idle: IntArray
        lateinit var played: IntArray
        runOnDeviceMain {
            assertSame(initial, face())
            checkOwner(null, false)
            idle = leading()
            publish(item.copy(recordingSummary = requireNotNull(item.recordingSummary).copy(playingDescription = playing)))
        }
        instrumentation.waitForIdleSync()
        runOnDeviceMain {
            checkOwner(playing, false)
            played = leading()
            assertEquals(idle.size, played.size)
            assertFalse(idle.contentEquals(played))
            publish(item)
        }
        instrumentation.waitForIdleSync()
        runOnDeviceMain {
            checkOwner(null, false)
            assertArrayEquals(idle, leading())
            publish(item.copy(kind = "library-recording-selected"))
        }
        awaitRecordingPaint("bound selected disc at terminal paint") {
            row.isSelected && !recordingSelectionRunning(face())
        }
        runOnDeviceMain {
            checkOwner(null, true)
            val selected = leading()
            assertEquals(idle.size, selected.size)
            assertFalse(idle.contentEquals(selected))
            assertFalse(played.contentEquals(selected))
            assertTrue(row.performClick())
            assertEquals(listOf(item.id to ""), delivered)
            val fallback = item.copy(kind = "library-recording-selected", recordingSummary = null)
            publish(fallback)
            val marker = requireNotNull(row.compoundDrawablesRelative[0])
            publish(item.copy(kind = "library-recording-selected"))
            checkOwner(null, true)
            publish(fallback)
            assertSame(marker, row.compoundDrawablesRelative[0])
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

    @Test fun catalogRecordingSummaryMovesTimestampWithoutMovingActionOwnership() = withMount(false) {
        // Both publications keep real IDs, segmented catalog, membership and dispatch. Substitute only
        // the released comparison strings: not a test of the app's recording formatter.
        val texts = listOf("Captured recording with a long descriptive filename.wav", "20 seconds • 2.4 MB", "10:42 PM")
        val cases = listOf(false, true)
        lateinit var retained: Button
        lateinit var id: String
        fun descendants(v: View): Sequence<View> = sequence {
            yield(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(descendants(v.getChildAt(i)))
        }
        val expected = mutableListOf<Pair<String, String>>()
        fun hold(button: Button, x: Float, y: Float, command: String, moveY: Float? = null) {
            val down = SystemClock.uptimeMillis()
            fun dispatch(action: Int, atY: Float = y): Boolean {
                val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, atY, 0)
                return try { button.dispatchTouchEvent(e) } finally { e.recycle() }
            }
            assertTrue(dispatch(MotionEvent.ACTION_DOWN))
            try {
                if (moveY != null) dispatch(MotionEvent.ACTION_MOVE, moveY)
                assertTrue(button.performLongClick())
                if (moveY != null) {
                    // Read the actual accepted trigger, not the sampler's private coordinates.
                    fun field(target: Any, key: String): Any = target.javaClass.getDeclaredField(key).run {
                        isAccessible = true; requireNotNull(get(target))
                    }
                    val trigger = field(field(window, "anchoredMenu"), "trigger")
                    assertSame(button, field(trigger, "view"))
                    assertEquals(id, field(trigger, "id"))
                    assertEquals(android.graphics.PointF(x, moveY), field(trigger, "origin"))
                }
            } finally { dispatch(MotionEvent.ACTION_CANCEL, moveY ?: y) }
            expected += id to command
            assertEquals(expected, delivered)
        }
        for ((pass, narrow) in cases.withIndex()) {
            runOnDeviceMain {
                val page = screen.page()
                val model = requireNotNull(page.libraryWindow)
                val rows = page.items.filter { it.kind == "library-recording" }.sortedBy { model.itemRows.getValue(it.id) }
                assertEquals(2, rows.size)
                assertEquals(model.itemRows.getValue(rows.first().id) + 1, model.itemRows.getValue(rows.last().id))
                val row = rows.first()
                id = row.id
                val data = requireNotNull(row.recordingSummary)
                val fixture = row.copy(label = texts[0], recordingSummary = data.copy(
                    subtitle = texts[1], timestamp = texts[2], playingDescription = null))
                val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                val density = root.resources.displayMetrics.density
                fun dp(n: Int) = (n * density + .5f).toInt()
                root.layoutDirection = if (narrow) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
                root.layoutParams = root.layoutParams.apply { width = dp(if (narrow) 167 else 320) + 2 * dp(16) }
                window.setDark(false)
                window.present("library", page.copy(items = page.items.map { if (it.id == id) fixture else it }))
            }
            instrumentation.waitForIdleSync()
            runOnDeviceMain {
                val viewport = requireNotNull(window.libraryViewport)
                fun dp(n: Int) = (n * viewport.resources.displayMetrics.density + .5f).toInt()
                val faces = descendants(viewport).filterIsInstance<app.smallthingz.nativecomponents.reverb.RecordingSummary>()
                    .filter { it.isShown }.sortedBy { it.top }.toList()
                assertEquals(2, faces.size)
                val face = faces.first()
                val plane = face.parent as ViewGroup
                val action = (0 until plane.childCount).map { plane.getChildAt(it) }.filterIsInstance<Button>().single {
                    it.left == face.left && it.top == face.top && it.right == face.right && it.bottom == face.bottom
                }
                if (pass == 0) retained = action else assertSame(retained, action)
                assertTrue(action.isAttachedToWindow && action.isClickable && action.isEnabled)
                assertTrue(plane.indexOfChild(face) < plane.indexOfChild(action))
                assertSame(plane, faces.last().parent)
                assertEquals(face.bottom, faces.last().top) // next real collapsed catalog slot, not just local measurement
                assertEquals(dp(if (narrow) 167 else 320), face.width)
                assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS, face.importantForAccessibility)
                assertEquals(3, face.childCount)
                val leaves = (0..2).map { face.getChildAt(it) as android.widget.TextView }
                assertEquals(texts, leaves.map { it.text.toString() })
                assertTrue(leaves.all { it.isShown && it.layout != null && !it.isClickable && !it.isLongClickable && !it.isFocusable })
                val boxes = leaves.map { android.graphics.Rect(it.left, it.top, it.right, it.bottom) }
                val (title, sub, stamp) = boxes
                fun start(b: android.graphics.Rect) = if (narrow) face.width - b.right else b.left
                assertEquals(if (narrow) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR, face.layoutDirection)
                assertEquals(dp(72), start(title))
                assertEquals(dp(72), start(sub))
                assertEquals(title.bottom + dp(4), sub.top)
                if (narrow) {
                    assertEquals(dp(72), start(stamp))
                    assertEquals(sub.bottom + dp(4), stamp.top)
                    assertEquals(stamp.bottom + dp(12), face.height)
                } else {
                    assertEquals(face.width - dp(14), stamp.right)
                    assertTrue(stamp.left >= title.right + dp(12) && stamp.top < sub.bottom)
                }
                assertTrue(boxes.all { !it.isEmpty && android.graphics.Rect(0, 0, face.width, face.height).contains(it) })
                assertTrue(action.performClick())
                expected += id to ""
                assertEquals(expected, delivered) // local sink; not screen.action
                // Send DOWN through the installed sampler. Invoke the real listener without a timer,
                // then cancel the stock press so it cannot produce another click.
                val x = if (narrow) action.width - dp(60).toFloat() else dp(60).toFloat()
                hold(action, x, action.height * .5f, "select")
                if (narrow) {
                    assertTrue("fixture must expose a body strip above the centered slot", action.height > dp(68) + 2)
                    val slotTop = (action.height - dp(68) + 1) / 2
                    // DOWN half a pixel outside; a one-pixel, same-pressure MOVE enters the slot.
                    // The dispatch must remain a menu but use the later coordinate.
                    hold(action, x, slotTop - .5f, "long-press", moveY = slotTop + .5f)
                    hold(action, dp(10).toFloat(), action.height * .5f, "long-press") // physical left is logical end
                }
            }
        }
        // Same published recording and RTL Button, but without an admitted summary the old
        // stock marker and 48dp input contract must be restored.
        runOnDeviceMain {
            val page = screen.page()
            window.present("library", page.copy(items = page.items.map {
                if (it.id == id) it.copy(recordingSummary = null) else it
            }))
        }
        instrumentation.waitForIdleSync()
        runOnDeviceMain {
            val row = retained
            assertTrue(row.isAttachedToWindow && row.isEnabled)
            assertNotNull(row.compoundDrawablesRelative[0])
            val density = row.resources.displayMetrics.density
            hold(row, row.width - 60f * density, row.height * .5f, "long-press")
            hold(row, row.width - 12f * density, row.height * .5f, "select")
        }
    }

    @Test fun retainedRippleUsesCurrentCatalogEdgeAndReleasesItsClipOnUntypedBind() = withMount(false) {
        lateinit var row: Button
        lateinit var id: String
        lateinit var ripple: android.graphics.drawable.RippleDrawable
        lateinit var lease: Any
        lateinit var hotspot: android.graphics.Rect
        fun installed(): Any? = ripple.javaClass.getDeclaredField("installed").run {
            isAccessible = true; get(ripple)
        }
        fun hot() = android.graphics.Rect().also(ripple::getHotspotBounds)
        fun probe(admit: Boolean, roundedTop: Boolean = false) {
            // Exercise the same ownership + bounds admission used by this installed Drawable.draw.
            val clip = ripple.javaClass.getDeclaredMethod("clipInstalled", android.graphics.Canvas::class.java)
                .apply { isAccessible = true }
            val w = row.width
            val h = row.height
            check(w in 8..4096 && h in 8..1024)
            val image = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            try {
                val canvas = android.graphics.Canvas(image)
                canvas.clipRect(1, 1, w - 1, h - 1)
                val count = canvas.saveCount
                val bounds = canvas.clipBounds
                // Real Drawable draw must restore caller state; do not depend on a visible
                // animated ripple from a software Canvas or sample the rectangular stock mask.
                ripple.draw(canvas)
                assertEquals(count, canvas.saveCount)
                assertEquals(bounds, canvas.clipBounds)
                canvas.drawColor(android.graphics.Color.WHITE)
                assertEquals(android.graphics.Color.WHITE, image.getPixel(1,1)) // curved clip did not leak
                assertEquals(0, image.getPixel(0,0))
                image.eraseColor(0)
                assertEquals(admit, clip.invoke(ripple, canvas))
                // Paint a sentinel through the real lease's clip. This is a geometry witness only.
                canvas.drawColor(android.graphics.Color.WHITE)
                assertEquals(0, image.getPixel(0,0))
                assertEquals(android.graphics.Color.WHITE, image.getPixel(w/2,h/2))
                assertEquals(if (roundedTop) 0 else android.graphics.Color.WHITE, image.getPixel(1,1))
                if (!admit) {
                    assertEquals(count, canvas.saveCount)
                    val scan = IntArray(w)
                    for (y in 0 until h) {
                        image.getPixels(scan,0,w,0,y,w,1)
                        check(scan.indices.all { x -> scan[x] == if (x in 1 until w-1 && y in 1 until h-1)
                            android.graphics.Color.WHITE else 0 })
                    }
                }
            } finally { image.recycle() }
        }
        runOnDeviceMain {
            val page = screen.page()
            val slots = requireNotNull(page.libraryWindow).slots
            val i = slots.indexOfFirst { it.kind == "library-recording" }
            check(i > 0 && slots[i-1].kind == "heading" && slots[i+1].kind == "library-recording")
            id = slots[i].id
            val label = page.items.single { it.id == id && it.recordingSummary != null }.label
            row = button(catalog.single { it.displayName == label })
            ripple = row.background as android.graphics.drawable.RippleDrawable
            assertSame(row, ripple.callback)
            val tiny = android.graphics.Bitmap.createBitmap(1,1,android.graphics.Bitmap.Config.ARGB_8888)
            try { row.draw(android.graphics.Canvas(tiny)) } finally { tiny.recycle() }
            val full = android.graphics.Rect(0,0,row.width,row.height)
            assertEquals(full, ripple.bounds)
            lease = requireNotNull(installed())
            hotspot = android.graphics.Rect(2,3,row.width-2,row.height-3)
            ripple.setHotspotBounds(hotspot.left,hotspot.top,hotspot.right,hotspot.bottom)
            row.drawableHotspotChanged(row.width*.4f,row.height*.6f)
            assertEquals(hotspot, hot())
            probe(true, roundedTop = true)
            try {
                ripple.setBounds(1,0,row.width,row.height)
                probe(false)
            } finally { ripple.bounds = full }
            val prior = catalog.first()
            catalog = listOf(prior.copy(id = "/inserted.wav", displayName = "Inserted.wav",
                fileIdentity = "inserted", startedAtMillis = prior.startedAtMillis + 1)) + catalog
            screen.action("library.refresh","") // injected catalog only
        }
        instrumentation.waitForIdleSync()
        runOnDeviceMain { present() }
        instrumentation.waitForIdleSync()
        runOnDeviceMain {
            val page = screen.page()
            val slots = requireNotNull(page.libraryWindow).slots
            val i = slots.indexOfFirst { it.id == id }
            check(i > 0 && slots[i-1].kind == "library-recording" && slots[i+1].kind == "library-recording")
            val label = page.items.single { it.id == id }.label
            assertSame(row, button(catalog.single { it.displayName == label }))
            assertSame(ripple, row.background)
            assertSame(lease, installed())
            assertEquals(hotspot, hot())
            probe(true)
            window.present("library", page.copy(items = page.items.map { if (it.id == id)
                it.copy(recordingSummary = null) else it }))
            assertSame(ripple, row.background)
            assertSame(row, ripple.callback)
            assertNotNull(row.compoundDrawablesRelative[0])
            assertNull(installed())
            probe(false) // plain ripple: no installed callback and no change to caller clip
            assertTrue(delivered.isEmpty())
        }
    }
}

// The installed private owner, not absence of messages in the instrumentation queue.
// This test-only observation does not advance a clock or change animator settings.
internal fun recordingSelectionRunning(face: app.smallthingz.nativecomponents.reverb.RecordingSummary): Boolean =
    face.javaClass.getDeclaredField("selectionMotion").run { isAccessible = true; get(face) != null }

// Called off main. Inspect on actual delivered frames, never hold main while waiting.
internal fun awaitRecordingPaint(reason: String, reached: () -> Boolean) {
    val done = java.util.concurrent.CountDownLatch(1)
    var error: Throwable? = null
    lateinit var frames: android.view.Choreographer
    val observer = object : android.view.Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            try {
                if (!reached()) { frames.postFrameCallback(this); return }
            } catch (failure: Throwable) { error = failure }
            done.countDown()
        }
    }
    runOnDeviceMain {
        frames = android.view.Choreographer.getInstance()
        frames.postFrameCallback(observer)
    }
    try {
        assertTrue(reason, done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        error?.let { throw it }
    } finally { runOnDeviceMain { frames.removeFrameCallback(observer) } }
}
