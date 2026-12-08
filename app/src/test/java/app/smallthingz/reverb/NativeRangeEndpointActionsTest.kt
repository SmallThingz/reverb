package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.PlaybackPositionAnchor
import app.smallthingz.nativecomponents.reverb.NativeHomeRangeInput
import app.smallthingz.nativecomponents.reverb.NativeHomeDurationEdit
import android.app.Application
import android.graphics.Rect
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import androidx.lifecycle.Lifecycle
import java.time.Duration
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.getField

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h800dp-mdpi",
    shadows = [HomeClearServiceShadow::class, ServiceStateOsShadow::class],
    instrumentedPackages = ["app.smallthingz.reverb.ReverbService"])
@LooperMode(LooperMode.Mode.PAUSED)
class NativeRangeEndpointActionsTest : HomeRecorderFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private val root = FrameLayout(activity)
    private lateinit var window: NativeReverbWindow
    private lateinit var snapshot: ReverbService.TimelineSnapshot
    private lateinit var wave: NativeLibraryRangeView
    private val draft: Any get() = getField(screen, "draft")
    private val content: NativeHomeRangeContent get() = getField(draft, "content")
    private val endpoint: View get() = checkNotNull(nativeHomeTimelineControls(wave)).endpoint(true)
    private val earlierId = androidx.core.R.id.accessibility_custom_action_0
    private val laterId = androidx.core.R.id.accessibility_custom_action_1

    @Test fun visibleCustomActionsWorkWhileWindowInputFocusIsReturning() = withEndpoint {
        assertFalse(root.hasWindowFocus())
        val info = endpoint.createAccessibilityNodeInfo()
        assertTrue(info.isVisibleToUser)
        assertTrue(earlierId > 0 && laterId > 0 && earlierId != laterId)
        assertEquals(activity.getString(R.string.range_endpoint_earlier), info.actionList.single { it.id == earlierId }.label)
        assertEquals(activity.getString(R.string.range_endpoint_later), info.actionList.single { it.id == laterId }.label)
        assertCustomAction(earlierId)
        assertRange(1.0, 2.0, editingEnd = true)
        assertCustomAction(laterId)
        assertRange(1.0, 3.0, editingEnd = true)
        assertEquals(2.0, checkNotNull(item("range.duration").durationWheel).seconds, 0.0)
        assertFalse(checkNotNull(item(content.id + ".fine-seek").fineSeek).playing)
        val input = getField<NativeHomeRangeInput>(content, "input")
        assertFalse(getField<Boolean>(input, "dragging"))
        assertEquals(-1, getField<Int>(input, "pointer"))
        assertNull(getField<TimelineAudioPreviewController?>(content, "shuttle"))
        assertNull(getField<NativeHomeDurationEdit?>(draft, "durationEdit"))
    }

    @Test fun missingHiddenClippedOrDisabledEndpointCannotUseAStaleAction() = withEndpoint {
        val target = endpoint
        val layer = target.parent as View
        val previousImportance = layer.importantForAccessibility
        target.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        assertVisible(target)
        assertRejected(target)
        target.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        layer.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        assertVisible(target)
        assertRejected(target)
        layer.importantForAccessibility = previousImportance
        target.visibility = View.GONE
        assertRejected(target)
        target.visibility = View.INVISIBLE
        assertRejected(target)
        target.visibility = View.VISIBLE
        target.translationY = (root.height * 2).toFloat()
        assertFalse(target.getGlobalVisibleRect(Rect()))
        assertRejected(target)
        target.translationY = 0f
        root.visibility = View.INVISIBLE
        assertRejected(target)
        root.visibility = View.VISIBLE
        target.isEnabled = false
        assertRejected(target)
    }

    @Test fun lifecycleAndCurrentGestureRetainAdmission() = withEndpoint {
        controller.pause()
        assertEquals(Lifecycle.State.STARTED, activity.lifecycle.currentState)
        assertRejected()
        controller.resume()
        content.setCovered(true)
        assertRejected()
        content.setCovered(false)
        controller.windowFocusChanged(true)
        val edit = checkNotNull(checkNotNull(item("range.duration").durationWheel).begin())
        assertRejected()
        assertSame(edit, getField<NativeHomeDurationEdit>(draft, "durationEdit"))
        edit.finish(null)
        controller.windowFocusChanged(false)
        assertCustomAction(earlierId)
        assertRange(1.0, 2.0, editingEnd = true)
    }

    @Test fun detachedEndpointAndRetiredDelegateCannotEditTheLiveRange() = withEndpoint {
        val old = endpoint
        val retired = checkNotNull(old.accessibilityDelegate)
        window.present("home", NativePage("Home", emptyList()))
        assertFalse(old.isAttachedToWindow)
        assertRejected(old)
        present()
        val live = endpoint
        assertSame(old, live)
        assertTrue(live.isAttachedToWindow)
        assertFalse(retired.performAccessibilityAction(live, earlierId, null))
        assertRange(1.0, 3.0, editingEnd = false)
        assertCustomAction(earlierId)
        assertRange(1.0, 2.0, editingEnd = true)
    }

    @Test fun focusSelectionPhysicalKeysAndStandardProgressKeepTheirWindowFocusGuard() = withEndpoint {
        endpoint.isFocusableInTouchMode = true
        assertTrue(endpoint.requestFocus())
        assertRange(1.0, 3.0, editingEnd = false)
        pressLeft()
        assertRange(1.0, 3.0, editingEnd = false)
        val progress = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, 2f) }
        assertFalse(endpoint.performAccessibilityAction(android.R.id.accessibilityActionSetProgress, progress))
        assertRange(1.0, 3.0, editingEnd = false)
        controller.windowFocusChanged(true)
        pressLeft()
        assertRange(1.0, 2.0, editingEnd = true)
    }

    @Test fun standardClickDeliversOneEndEventOnlyWhileAdmitted() = withEndpoint {
        val end = endpoint
        val parent = end.parent as FrameLayout
        val manager = activity.getSystemService(android.view.accessibility.AccessibilityManager::class.java)!!
        val accessibility = org.robolectric.Shadows.shadowOf(manager)
        val wasEnabled = manager.isEnabled
        val previous = parent.accessibilityDelegate
        val clicks = mutableListOf<Long>()
        // Read the framework's source ID without an AccessibilityService connection.
        fun nodeId(record: Any): Long = org.robolectric.util.ReflectionHelpers.callInstanceMethod(record, "getSourceNodeId")
        try {
            accessibility.setEnabled(true)
            assertTrue(manager.isEnabled)
            val expectedSource = nodeId(end.createAccessibilityNodeInfo())
            val start = checkNotNull(nativeHomeTimelineControls(wave)).endpoint(false)
            assertNotEquals(nodeId(start.createAccessibilityNodeInfo()), expectedSource)
            // Observe the actual child's request to its direct mounted parent. Never install
            // a click listener or delegate on the endpoint, or create/send an event for it.
            parent.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onRequestSendAccessibilityEvent(host: android.view.ViewGroup, child: View,
                    event: android.view.accessibility.AccessibilityEvent): Boolean {
                    val allowed = previous?.onRequestSendAccessibilityEvent(host, child, event)
                        ?: super.onRequestSendAccessibilityEvent(host, child, event)
                    if (event.eventType == android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED) {
                        assertTrue(allowed)
                        assertSame(parent, host)
                        assertSame(end, child)
                        assertSame(host, child.parent)
                        clicks += nodeId(event)
                    }
                    return allowed
                }
            }
            fun click() = end.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null)
            assertVisible(end)
            assertRange(1.0, 3.0, editingEnd = false)
            assertFalse(root.hasWindowFocus())
            assertFalse(click())
            assertTrue(clicks.isEmpty())
            controller.windowFocusChanged(true)
            assertTrue(end.hasWindowFocus())
            assertFalse(end.createAccessibilityNodeInfo().isSelected)
            assertTrue(click())
            main.idleFor(Duration.ofMillis(50))
            assertRange(1.0, 3.0, editingEnd = true)
            assertTrue(end.createAccessibilityNodeInfo().isSelected)
            assertEquals(listOf(expectedSource), clicks)
            controller.windowFocusChanged(false)
            assertFalse(click())
            main.idleFor(Duration.ofMillis(50))
            assertRange(1.0, 3.0, editingEnd = true)
            assertEquals(listOf(expectedSource), clicks)
        } finally {
            try { parent.accessibilityDelegate = previous } finally { accessibility.setEnabled(wasEnabled) }
        }
    }

    private fun withEndpoint(check: () -> Unit) {
        val directory = temporary.newFolder()
        val previous = ServiceStateOsShadow.fixtureRoot
        ServiceStateOsShadow.fixtureRoot = directory.toPath().toAbsolutePath().normalize()
        try {
            PersistentAudioChunkStore(directory, overwriteOldest = false, directorySync = {}).use { store ->
                val bytes = ByteArray(8000 * 4 * 2)
                store.configure(RetentionMode.SIZE, 1_048_576L, 8000, 1, PcmSampleFormat.PCM_16)
                assertEquals(bytes.size, store.append(bytes, 0, bytes.size))
                store.sealActiveChunk()
                val service = recorder()
                connect(service)
                val callbacks = Shadow.extract<HomeClearServiceShadow>(service)
                callbacks.reads.last().state(1, false, ReverbService.BufferSlot.ONE_SHOT, 4f, bytes.size.toLong(),
                    0f, 0L, true, false, true, RetentionMode.TIME, false)
                screen.action("home.range.one", "")
                snapshot = ReverbService.TimelineSnapshot(checkNotNull(store.acquireRange(0.0, 4.0)))
                assertEquals(4.0, snapshot.durationSeconds, 0.0)
                callbacks.snapshotReply(snapshot)
                activity.setContentView(root)
                window = NativeReverbWindow(activity, root, blob) { id, value -> screen.action(id, value); true }
                try {
                    screen.action("range.end", "3")
                    screen.action("range.start", "1")
                    window.setStarted(true)
                    present()
                    wave = checkNotNull(window.mountedHomeRange()).second
                    assertVisible(requireNotNull(root.findViewWithTag("range.submit")))
                    assertVisible(endpoint)
                    assertSame(root.windowToken, endpoint.windowToken)
                    controller.windowFocusChanged(false)
                    check()
                } finally {
                    try { window.close() } finally {
                        screen.close()
                        // Synchronize with the background release before retiring the fixture directory.
                        snapshot.close()
                    }
                }
            }
        } finally { ServiceStateOsShadow.fixtureRoot = previous }
    }

    private fun present() {
        window.present("home", screen.page())
        main.idleFor(Duration.ofMillis(50))
    }

    private fun item(id: String) = screen.page().items.single { it.id == id }

    private fun assertRange(start: Double, end: Double, editingEnd: Boolean) {
        assertEquals(start, item("range.start").value.toDouble(), 0.0)
        assertEquals(end, item("range.end").value.toDouble(), 0.0)
        assertEquals(editingEnd, getField<Boolean>(draft, "editingEnd"))
        assertSame(snapshot, getField<ReverbService.TimelineSnapshot>(draft, "snapshot"))
        assertNull(getField<PlaybackPositionAnchor?>(content, "anchor"))
    }

    private fun assertVisible(target: View) {
        assertTrue(target.isAttachedToWindow && target.isShown && target.isEnabled)
        assertEquals(View.VISIBLE, target.windowVisibility)
        assertNotNull(target.windowToken)
        assertTrue(target.getGlobalVisibleRect(Rect()))
    }

    private fun assertCustomAction(action: Int) {
        assertVisible(endpoint)
        assertSame(root.windowToken, endpoint.windowToken)
        assertFalse(root.hasWindowFocus())
        assertEquals(Lifecycle.State.RESUMED, activity.lifecycle.currentState)
        assertTrue(content.menuInputReady)
        assertTrue(endpoint.createAccessibilityNodeInfo().isVisibleToUser)
        assertTrue(endpoint.performAccessibilityAction(action, null))
    }

    private fun assertRejected(target: View = endpoint) {
        assertFalse(target.performAccessibilityAction(earlierId, null))
        assertRange(1.0, 3.0, editingEnd = false)
    }

    private fun pressLeft() {
        val target = endpoint
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            target.dispatchKeyEvent(KeyEvent(1L, 1L, action, KeyEvent.KEYCODE_DPAD_LEFT, 0))
        }
    }
}
