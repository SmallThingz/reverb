package app.smallthingz.reverb

import android.app.Application
import android.graphics.Color
import android.graphics.drawable.RippleDrawable
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class StateRowAllocationRegressionTest {
    @Test
    fun tileWheelOwnerTracksBothFullRangeRevisionsAndInitialZero() {
        val target = QuickSettingsTileEditorTarget()
        var previous: Pair<Long, Long>? = null
        var expectedOwner = 0L
        val revisions = listOf(
            0L to 0L, 0L to 0L, Long.MIN_VALUE to 0L, Long.MIN_VALUE to Long.MIN_VALUE,
            Long.MIN_VALUE to Long.MIN_VALUE, Long.MAX_VALUE to Long.MIN_VALUE,
            Long.MAX_VALUE to Long.MAX_VALUE, 0L to Long.MAX_VALUE, 0L to 0L,
        )
        for ((parent, edit) in revisions) {
            target.editRevision = edit
            val pair = parent to edit
            if (previous != pair) { previous = pair; expectedOwner++ }
            assertEquals(expectedOwner, target.wheelOwner(parent))
        }
    }

    @Test
    fun moveRequestDeduplicationUsesValuesAndHideStartsANewGeneration() = runBlocking {
        val scans = mutableListOf<String>()
        val owner = SettingsMoveAvailabilityOwner(this, scan = { target, mayStart ->
            assertTrue(mayStart())
            scans += target
            true
        }, publish = {})
        try {
            val first = "destination-a"
            val equalButDistinct = String(first.toCharArray())
            assertNotSame(first, equalButDistinct)
            owner.request(first, 0)
            owner.request(equalButDistinct, 0)
            yield()
            assertEquals(listOf(first), scans)
            owner.request(first, Int.MIN_VALUE)
            owner.request(first, Int.MAX_VALUE)
            owner.request("destination-b", Int.MAX_VALUE)
            yield()
            assertEquals(listOf(first, first, first, "destination-b"), scans)
            owner.hide()
            owner.request("destination-b", Int.MAX_VALUE)
            yield()
            assertEquals(listOf(first, first, first, "destination-b", "destination-b"), scans)
        } finally {
            owner.close()
        }
    }

    @Test
    fun dirtyDraftShortCircuitRetainsEqualSnapshotValidationForBothModes() {
        for (mode in RetentionMode.entries) {
            val baseline = SettingsSnapshot(retentionMode = mode)
            val normalized = SettingsUiDraft.normalized(baseline)
            for (raw in listOf("", "0", "1", "0:", "-1", "NaN", "Infinity", "12,5", "999999999999999999999")) {
                val draft = normalized.copy(
                    oneShotTimeText = raw, loopingTimeText = raw,
                    oneShotSizeText = raw, loopingSizeText = raw,
                )
                val invalid = when (mode) {
                    RetentionMode.TIME -> parseRetentionTimeSeconds(raw) == null
                    RetentionMode.SIZE -> parseRetentionSizeMib(raw)?.takeIf { it >= 0.0 } == null
                }
                assertEquals("$mode/$raw", invalid, draft.hasUnsavedChanges(baseline))
                val changed = draft.copy(snapshot = baseline.copy(quickSaveEnabled = !baseline.quickSaveEnabled))
                assertTrue("$mode/$raw", changed.hasUnsavedChanges(baseline))
            }
            val inactiveInvalid = if (mode == RetentionMode.TIME) normalized.copy(oneShotSizeText = "-")
                else normalized.copy(oneShotTimeText = "0:")
            assertFalse(inactiveInvalid.hasUnsavedChanges(baseline))
        }
    }
}

// The pure owner tests above can run without an Android sandbox.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MountedStateRowAllocationRegressionTest {
    @Test
    fun publishedPagesKeepTheirSelectionAndBlockedRowsAcrossLaterChanges() {
        LibraryScreenFixture().use { f ->
            val records = ('A'..'F').associateWith { f.recording(it.toString()) }
            f.catalog = records.values.toList()
            f.start()
            for (key in "ABC") f.tap(f.row(records.getValue(key)).id, "select")
            val locks = mutableListOf<RecordingOperationToken>()
            fun block(key: Char) {
                locks += checkNotNull(recordingMutations.tryBegin(records.getValue(key).id))
            }
            fun state(page: NativePage): Map<String, Pair<Boolean, Boolean>> =
                page.items.filter { it.kind.startsWith("library-recording") }.associate {
                    it.label to ((it.kind == "library-recording-selected") to !it.enabled)
                }
            fun expected(selected: String, blocked: String) = records.map { (key, row) ->
                row.displayName to ((key in selected) to (key in blocked))
            }.toMap()
            try {
                block('D')
                block('E')
                val first = f.page()
                f.tap(f.row(records.getValue('B')).id, "select")
                block('F')
                val second = f.page()
                for (token in locks) recordingMutations.finish(token)
                locks.clear()
                f.tap("library.selection.clear")
                assertEquals(expected("", ""), state(f.page()))
                assertEquals(expected("ABC", "DE"), state(first))
                assertEquals(expected("AC", "DEF"), state(second))
                assertSame(checkNotNull(first.libraryWindow).slots, checkNotNull(second.libraryWindow).slots)
            } finally {
                locks.forEach(recordingMutations::finish)
            }
        }
    }

    @Test
    fun equalMembershipRetainsRowResourcesAndOnlyChangedButtonsRebind() {
        val rows = NativeLibraryRecordingRows()
        val parent = FrameLayout(RuntimeEnvironment.getApplication())
        val buttons = listOf("A", "B", "C", "D", "E", "F").associateWith {
            Button(parent.context).also { parent.addView(it) }
        }
        val selected = mutableSetOf("A", "B", "C")
        val blocked = mutableSetOf("D", "E")
        val calls = mutableListOf<String>()
        fun bind(selection: Set<String>, unavailable: Set<String>, revision: Int) {
            rows.begin()
            for ((id, button) in buttons) {
                button.isEnabled = id !in unavailable
                rows.bind(button, id, id in selection, "select $revision", Color.BLUE + revision) { key, action ->
                    calls += "$revision/$key/$action"
                }
            }
            rows.end()
        }
        fun selectedIds() = buttons.filterValues { it.isSelected }.keys
        fun blockedIds() = buttons.filterValues { !it.isEnabled }.keys

        try {
            bind(selected, blocked, 0)
            val backgrounds = buttons.mapValues { it.value.background as RippleDrawable }
            val markers = buttons.mapValues { requireNotNull(it.value.compoundDrawablesRelative[0]) }
            val delegates = buttons.mapValues { it.value.accessibilityDelegate }
            for ((id, delegate) in delegates) assertEquals(id, id !in blocked, delegate != null)
            val equalSelected = selected.toMutableSet()
            val equalBlocked = blocked.toMutableSet()
            bind(equalSelected, equalBlocked, 1)
            equalSelected.remove("B")
            equalBlocked.add("F")
            selected.clear()
            blocked.clear()
            assertEquals(setOf("A", "B", "C"), selectedIds())
            assertEquals(setOf("D", "E"), blockedIds())
            for ((id, button) in buttons) {
                assertSame(id, backgrounds.getValue(id), button.background)
                assertSame(id, markers.getValue(id), button.compoundDrawablesRelative[0])
                assertSame(id, delegates.getValue(id), button.accessibilityDelegate)
            }
            assertTrue(buttons.getValue("A").performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLEAR_SELECTION, null))
            assertEquals(listOf("1/A/select"), calls)

            bind(equalSelected, equalBlocked, 2)
            equalSelected.clear()
            equalBlocked.clear()
            assertEquals(setOf("A", "C"), selectedIds())
            assertEquals(setOf("D", "E", "F"), blockedIds())
            for ((id, button) in buttons) {
                assertSame(id, backgrounds.getValue(id), button.background)
                assertEquals(id, id == "B", markers.getValue(id) !== button.compoundDrawablesRelative[0])
                assertEquals(id, id == "F", delegates.getValue(id) !== button.accessibilityDelegate)
            }
            val f = buttons.getValue("F")
            assertFalse(f.isLongClickable)
            assertFalse(f.performLongClick())
            assertTrue(buttons.getValue("B").performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertEquals(listOf("1/A/select", "2/B/select"), calls)

            // The same Button can occupy a different catalog slot on the next page.
            val a = buttons.getValue("A")
            rows.begin()
            rows.bind(a, "replacement", false, "select", Color.BLUE) { id, action -> calls += "$id/$action" }
            rows.end()
            assertNotSame(backgrounds.getValue("A"), a.background)
            assertNotSame(delegates.getValue("A"), a.accessibilityDelegate)
            assertTrue(a.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null))
            assertEquals("replacement/select", calls.last())
            assertFalse(buttons.getValue("B").performLongClick())
        } finally {
            rows.clear()
        }
    }
}
