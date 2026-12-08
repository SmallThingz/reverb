package app.smallthingz.reverb.nativeui

import android.app.Application
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.TextView
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import app.smallthingz.nativecomponents.reverb.LibraryTimeReadout
import app.smallthingz.nativecomponents.reverb.NativeLibraryRangeView
import app.smallthingz.nativecomponents.reverb.RangeViewSlots
import app.smallthingz.reverb.LibraryScreenFixture
import app.smallthingz.reverb.R
import app.smallthingz.reverb.reverbTypography
import app.smallthingz.reverb.update
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NativeTrimTimestampNodeTest {
    @Test fun mountedTimeLabelsUseOnlyTheCurrentPreparedTrimOwner() = CatalogWindowFixture(1).use { f ->
        val edits = mutableListOf<Pair<Boolean, Int>>()
        lateinit var stateChanged: () -> Unit
        var targetChanges = 0
        f.library.makeTestDetail = { ctx, id, duration, changed ->
            stateChanged = changed // NativeLibraryScreen.openRange supplies ::changed
            val wave = NativeLibraryRangeView(ctx, R.string.range_export_duration, R.id.native_home_timeline_controls,
                { _, _ -> error("Unexpected gesture") }, {}, { error("Unexpected finish") })
            val readout = LibraryTimeReadout(id, reverbTypography, R.string.recording_playback_preparing,
                R.string.trim_start_accessibility, R.string.trim_end_accessibility, changed)
            object : LibraryScreenFixture.Detail(id, wave, duration, { targetChanges++; changed() }) {
                init {
                    wave.timeReadout = readout
                    readout.update(this)
                    wave.tag = id
                    RangeViewSlots.publish(id, wave)
                }
                override fun boundary(isStart: Boolean, millis: Int) {
                    edits += isStart to millis
                    super.boundary(isStart, millis)
                    readout.update(this)
                    changed()
                }
                override fun trim() { super.trim(); readout.update(this) }
                override fun leaveTrim() { super.leaveTrim(); readout.update(this) }
                override fun close() {
                    try {
                        if (RangeViewSlots.published(id) === wave) RangeViewSlots.retire(id)
                    } finally { try { wave.close() } finally { super.close() } }
                }
            }
        }
        f.library.menu(f.library.catalog.single(), "trim")
        val d = f.library.details.single()
        assertTrue(d.trimming)
        assertEquals(2000, d.duration)
        val wave = d.view as NativeLibraryRangeView
        val readout = requireNotNull(wave.timeReadout)
        fun publish() {
            readout.update(d) // fake domain's paint, never bind labels, listeners or Boundaries here
            stateChanged() // clears publishedPage even when prepared alone changed, no numeric text change
            f.settle()
            // Positive real publication witness for a readiness-only flip: the mounted Save
            // must change with the model even though both timestamp strings may be identical.
            if (d.trimming) {
                val save = f.library.page().items.single { it.kind == "library-trim-button" && it.id.endsWith(".save") }
                assertEquals(d.prepared, save.enabled)
                assertEquals(d.prepared, requireNotNull(f.board.findViewWithTag<android.widget.Button>(save.id)).isEnabled)
            }
        }
        publish() // no keyboard grant yet: capture stock focus modes, including FOCUSABLE_AUTO
        fun focusModes() = listOf(".position", ".duration").map { suffix ->
            val v = requireNotNull(f.board.findViewWithTag<TextView>(d.id + suffix))
            v.getFocusable() to v.isFocusable
        }
        val stockModes = focusModes()
        assertTrue(stockModes.none { it.second })
        fun stamps() = listOf(".position", ".duration").map {
            requireNotNull(f.board.findViewWithTag<TextView>(d.id + it))
        }
        // SDK 35; the Window follows the fixture Activity's configured mode.
        val dark = (f.activity.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        val primary = f.activity.getColor(if (dark) android.R.color.system_primary_dark else android.R.color.system_primary_light)
        val ink = f.activity.getColor(if (dark) android.R.color.system_on_surface_dark else android.R.color.system_on_surface_light)
        fun checkTrimInk(startActive: Boolean) {
            val (start, end) = stamps()
            assertTrue(start.isAttachedToWindow && end.isAttachedToWindow)
            assertEquals(if (startActive) primary else ink, start.currentTextColor)
            assertEquals(if (startActive) ink else primary, end.currentTextColor)
            for (stamp in listOf(start, end)) {
                val node = stamp.createAccessibilityNodeInfo()
                try { assertFalse(node.isCheckable || node.isChecked || node.isSelected) }
                finally { node.recycle() }
            }
        }
        assertFalse(d.prepared)
        checkTrimInk(startActive = true) // entry before readiness grants either keyboard target
        val controller = f.library.owner
        assertTrue(wave.hasWindowFocus())
        controller.windowFocusChanged(false)
        assertFalse(wave.hasWindowFocus())
        assertTrue(stamps().all { it.isAttachedToWindow && !it.hasWindowFocus() })
        d.interval(400,1600)
        d.prepared = true
        publish() // mounted Save enabled, but keyboard cannot be granted on this unfocused commit
        val unfocused = stamps()
        assertTrue(unfocused.all { it.isAttachedToWindow && !it.hasWindowFocus() })
        assertEquals(stockModes, focusModes())
        controller.windowFocusChanged(true)
        // No settle/present/idle here: the committed mount needs to recover on window focus alone.
        val regained = stamps()
        regained.forEachIndexed { i, v ->
            assertSame(unfocused[i], v)
            assertTrue(v.isAttachedToWindow && v.hasWindowFocus())
        }
        assertEquals(List(2) { android.view.View.FOCUSABLE to true }, focusModes())
        assertSame(wave, RangeViewSlots.published(d.id))
        assertSame(wave, f.board.findViewWithTag<android.view.View>(d.id))
        assertTrue(wave.isAttachedToWindow && wave.isShown && wave.hasWindowFocus())
        val set = AccessibilityAction.ACTION_SET_PROGRESS.id
        val forward = AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        val backward = AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        fun leaf(start: Boolean): TextView = requireNotNull(
            f.board.findViewWithTag(d.id + if (start) ".position" else ".duration"))
        fun checkTrim(start: Boolean, enabled: Boolean, current: Float) {
            val v = leaf(start)
            assertEquals(TextView::class.java,v.javaClass)
            assertTrue(v.isAttachedToWindow)
            val controls = v.parent as android.view.ViewGroup
            val scene = controls.parent as android.view.ViewGroup
            val outer = scene.parent as android.widget.FrameLayout
            val fields = wave.parent as android.widget.FrameLayout
            assertNotSame(outer,controls)
            assertNotSame(outer,fields)
            assertSame(scene,outer.getChildAt(0))
            assertSame(controls,scene.getChildAt(1))
            assertSame(fields.parent,outer.parent)
            assertSame(v,controls.findViewWithTag<TextView>(v.tag))
            assertSame(wave,fields.findViewWithTag<android.view.View>(d.id))
            val node = v.createAccessibilityNodeInfo()
            try {
                val range = requireNotNull(node.rangeInfo)
                assertEquals("android.widget.SeekBar",node.className.toString())
                assertEquals(v.context.getString(if (start) R.string.trim_start_accessibility else R.string.trim_end_accessibility),
                    node.contentDescription.toString())
                assertEquals(v.text.toString(),AccessibilityNodeInfoCompat.wrap(node).stateDescription?.toString())
                assertEquals(AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_FLOAT,range.type)
                assertEquals(if (start) 0f else .05f,range.min,0f)
                assertEquals(if (start) 1.95f else 2f,range.max,0f)
                assertEquals(current,range.current,0f)
                assertEquals(enabled,node.isEnabled)
                val ids = node.actionList.map { it.id }
                assertEquals(enabled,set in ids)
                assertEquals(enabled && current < range.max,forward in ids)
                assertEquals(enabled && current > range.min,backward in ids)
            } finally { node.recycle() }
        }
        fun progress(sec: Float) = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE,sec) }
        checkTrim(true,true,.4f); checkTrim(false,true,1.6f)
        val start = leaf(true)
        val stale = requireNotNull(start.accessibilityDelegate)
        assertFalse(start.performAccessibilityAction(set,Bundle()))
        assertFalse(start.performAccessibilityAction(set,progress(Float.NaN)))
        assertTrue(edits.isEmpty())
        assertTrue(start.performAccessibilityAction(set,progress(.75f)))
        assertEquals(listOf(true to 750),edits)
        assertEquals(1600,d.end)
        publish()
        checkTrim(true,true,.75f)
        assertTrue(leaf(false).performAccessibilityAction(set,progress(2f)))
        publish()
        checkTrim(false,true,2f)
        val endAtLimit = leaf(false)
        val limitDelegate = requireNotNull(endAtLimit.accessibilityDelegate)
        val beforeOutward = edits.size
        // Not offered by the node at max, but an explicit request still adjusts once at max.
        assertTrue(endAtLimit.performAccessibilityAction(forward,null))
        assertEquals(listOf(false to 2000),edits.drop(beforeOutward))
        assertEquals(2000,d.end)
        publish()
        checkTrim(false,true,2f)
        assertTrue(leaf(false).performAccessibilityAction(backward,null))
        assertEquals(false,edits.last().first)
        assertTrue(d.end in 1902..1903)
        d.prepared = false
        publish()
        val count = edits.size
        checkTrim(true,false,.75f)
        assertFalse(leaf(false).performAccessibilityAction(forward,null))
        assertFalse(leaf(true).performAccessibilityAction(set,progress(.5f)))
        assertEquals(count,edits.size)
        d.prepared = true
        d.interval(0,1900)
        publish()
        checkTrim(true,true,0f); checkTrim(false,true,1.9f)
        assertNotSame(stale,leaf(true).accessibilityDelegate)
        assertNotSame(limitDelegate,leaf(false).accessibilityDelegate)
        assertFalse(limitDelegate.performAccessibilityAction(endAtLimit,forward,null))
        assertEquals(count,edits.size)
        assertTrue(leaf(true).performAccessibilityAction(set,progress(.25f)))
        assertEquals(true to 250,edits.last())
        assertFalse(stale.performAccessibilityAction(start,set,progress(.5f)))
        assertEquals(count+1,edits.size)
        assertEquals(250,d.start)

        // Keep this simplified test detail's interval valid even at the lower end limit.
        d.interval(0,1900)
        publish()
        // Actual edit watcher and screen draft; no keyboard/IME service is started here.
        fun endEdit() = f.library.page().items.single { it.kind == "edit" && it.id.endsWith(".end") }
        val edit = requireNotNull(f.board.findViewWithTag<android.widget.EditText>(endEdit().id))
        edit.setText("1.234")
        stateChanged()
        f.settle()
        assertEquals("1.234", endEdit().value)
        assertEquals(List(2) { android.view.View.FOCUSABLE to true }, focusModes())
        val keyBeforeStart = d.fineSeekKey
        val notices = targetChanges
        assertTrue(leaf(true).requestFocusFromTouch())
        assertSame(keyBeforeStart, d.fineSeekKey)
        assertEquals(notices, targetChanges) // selecting already-active start doesn't republish
        assertSame(leaf(true), f.activity.currentFocus)
        val endLabel = leaf(false)
        val selectedBefore = d.focusSelections.size
        val oldKey = d.fineSeekKey
        val beforeFocus = edits.size
        val cursorBefore = d.cursor
        assertTrue(endLabel.requestFocusFromTouch())
        assertSame(endLabel, f.activity.currentFocus)
        assertEquals(listOf(false), d.focusSelections.drop(selectedBefore))
        assertEquals(notices + 1, targetChanges)
        assertFalse(d.selectedStartBoundary)
        assertNotSame(oldKey, d.fineSeekKey)
        assertEquals(beforeFocus, edits.size)
        assertEquals(cursorBefore, d.cursor)
        assertEquals(0 to 1900, d.start to d.end)
        val selectedKey = d.fineSeekKey
        f.settle()
        assertSame(endLabel, leaf(false))
        assertSame(endLabel, f.activity.currentFocus)
        assertSame(selectedKey, d.fineSeekKey)
        checkTrimInk(startActive = false) // changed domain side has now been re-published
        assertEquals(listOf(false), d.focusSelections.drop(selectedBefore))
        assertEquals("1.234", endEdit().value)
        assertEquals("1.234", requireNotNull(f.board.findViewWithTag<android.widget.EditText>(endEdit().id)).text.toString())
        fun key(action: Int, code: Int, repeat: Int = 0): Boolean {
            val t = android.os.SystemClock.uptimeMillis()
            return f.board.dispatchKeyEvent(android.view.KeyEvent(t,t,action,code,repeat))
        }
        val up = android.view.KeyEvent.ACTION_UP
        val down = android.view.KeyEvent.ACTION_DOWN
        val left = android.view.KeyEvent.KEYCODE_DPAD_LEFT
        val right = android.view.KeyEvent.KEYCODE_DPAD_RIGHT
        assertTrue(key(up, left)) // orphan UP is handled, not an edit
        assertEquals(beforeFocus, edits.size)
        assertTrue(key(down, left))
        assertEquals(listOf(false to 900), edits.drop(beforeFocus))
        // Deliver the repeat only after a fresh actual publication, to the currently focused lease.
        publish()
        assertSame(endLabel, f.activity.currentFocus)
        assertTrue(key(down, left, 1))
        assertTrue(key(up, left))
        assertTrue(key(down, android.view.KeyEvent.KEYCODE_MOVE_END))
        assertTrue(key(down, android.view.KeyEvent.KEYCODE_MOVE_HOME))
        assertTrue(key(down, right))
        assertEquals(listOf(900,50,2000,50,1050).map { false to it }, edits.drop(beforeFocus))
        assertEquals(1050, d.end)
        d.prepared = false
        publish()
        assertEquals(stockModes, focusModes())
        val disabledCount = edits.size
        key(down, right) // a different platform focus target may handle it; no old edit is authorized
        key(up, right)
        assertEquals(disabledCount, edits.size)
        assertEquals(1050, d.end)
        d.leaveTrim()
        publish()
        assertEquals(stockModes, focusModes())
        for (v in listOf(leaf(true),leaf(false))) {
            val node = v.createAccessibilityNodeInfo()
            try {
                assertEquals(TextView::class.java.name,node.className.toString())
                assertNull(node.rangeInfo)
                assertFalse(node.actionList.any { it.id == set || it.id == forward || it.id == backward })
            } finally { node.recycle() }
        }
        assertTrue(d.seeks.isEmpty() && f.library.starts.isEmpty())
    }
}
