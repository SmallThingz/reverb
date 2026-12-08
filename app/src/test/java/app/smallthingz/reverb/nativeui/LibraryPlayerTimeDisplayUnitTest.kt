package app.smallthingz.reverb.nativeui

import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import app.smallthingz.reverb.InlineLibraryPlaybackFixture
import app.smallthingz.reverb.InlineRecordingPreviewShadow
import app.smallthingz.reverb.NativeLibraryRange
import app.smallthingz.nativecomponents.reverb.bindTimeReadout
import app.smallthingz.reverb.R
import app.smallthingz.nativecomponents.reverb.PlayerTime.nativeLibraryPlayerTimeText
import app.smallthingz.nativecomponents.reverb.PlayerTime.nativeLibraryPlayerTimeUnit
import org.junit.Assert.*
import org.junit.Test

class LibraryPlayerTimeDisplayUnitTest : InlineLibraryPlaybackFixture() {
    private fun expectedClock(seconds: Long): String {
        val hours = seconds / 3600
        return if (hours > 0) java.lang.String.format(java.util.Locale.ROOT, "%d:%02d:%02d",
            hours, seconds / 60 % 60, seconds % 60)
        else java.lang.String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
    }
    private fun expectedTenths(seconds: Double): String {
        val units = if (seconds.isFinite() && seconds > 0) kotlin.math.floor(seconds * 10).toLong() else 0L
        return expectedClock(units / 10) + "." + units % 10
    }

    private fun openLongRecording(): NativeLibraryRange {
        val row = a.copy(durationMillis = Int.MAX_VALUE.toLong())
        refreshCatalog(row)
        return open(row).also { expectStart(row) }
    }

    // The host fixture omits JNI layout. Supply its two tagged TextViews on the sibling
    // content plane, then let the range and its normal renderer binding perform every update.
    private fun mountReadouts(range: NativeLibraryRange): Pair<TextView, TextView> {
        val input = range.view.parent as FrameLayout
        val content = FrameLayout(activity)
        (input.parent as FrameLayout).addView(content)
        fun label(suffix: String): TextView {
            val item = library.page().items.single { it.id == range.id + suffix }
            assertEquals("text", item.kind)
            return TextView(activity).also {
                it.tag = item.id
                content.addView(it)
            }
        }
        val position = label(".position")
        val duration = label(".duration")
        bindTimeReadout(range.id, content)
        for (view in listOf(position, duration)) {
            assertTrue(view.isAttachedToWindow)
            val item = library.page().items.single { it.id == view.tag }
            assertEquals("", item.value)
            assertEquals(item.label, view.text.toString())
        }
        return position to duration
    }

    private fun assertLabel(view: TextView, text: String, title: Int? = null, state: String? = null) {
        assertEquals(text, view.text.toString())
        assertEquals(title?.let { activity.getString(it) }, view.contentDescription?.toString())
        assertEquals(state, ViewCompat.getStateDescription(view)?.toString())
    }

    @Test fun playbackKeysChangeAtWholeSecondsAndClampNegativePositions() {
        val range = openLongRecording()
        val (position, duration) = mountReadouts(range)
        for ((millis, unit) in listOf(Int.MIN_VALUE to 0L, 999 to 0L, 1000 to 1L, Int.MAX_VALUE to 2_147_483L)) {
            publish(retained(range.row, position = millis).copy(durationMillis = Int.MAX_VALUE))
            assertEquals(unit, nativeLibraryPlayerTimeUnit(millis, false))
            assertLabel(position, expectedClock(unit))
            assertLabel(duration, expectedClock(Int.MAX_VALUE / 1000L))
        }
        noStart()
    }

    @Test fun trimKeysRetainTenthsAndHourBoundaries() {
        val range = openLongRecording()
        val (position, duration) = mountReadouts(range)
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(Int.MAX_VALUE)
        for ((millis, unit) in listOf(-1 to 0L, 99 to 0L, 100 to 1L, 3_599_999 to 35_999L,
                3_600_000 to 36_000L, Int.MAX_VALUE to 21_474_836L)) {
            range.seek(millis)
            assertEquals(millis.coerceAtLeast(0), range.cursor)
            assertEquals(unit, nativeLibraryPlayerTimeUnit(millis, true))
            assertLabel(position, "0:00.0", R.string.trim_start_accessibility, "0:00.0")
            assertLabel(duration, expectedTenths(Int.MAX_VALUE / 1000.0), R.string.trim_end_accessibility,
                expectedTenths(Int.MAX_VALUE / 1000.0))
        }
        noStart()
    }

    @Test fun preparingFollowsOnlyTheCurrentPlaybackOwnerAndTrimStartAttempt() {
        val row = a.copy(durationMillis = 60_000L)
        refreshCatalog(row)
        val range = open(row)
        expectStart(row)
        val ordinary = retained(row, position = 20_000).copy(durationMillis = 60_000)
        val pending = activity.getString(R.string.recording_playback_preparing)
        fun catalog(suffix: String, text: String) {
            val item = library.page().items.single { it.id == range.id + suffix }
            assertEquals("", item.value)
            assertEquals(text, item.label)
        }

        publish(ordinary.copy(wantsPlayback = true))
        catalog(".position", pending)
        val (first, last) = mountReadouts(range)
        assertLabel(first, pending)
        assertLabel(last, "1:00")
        publish(ordinary.copy(playing = true, wantsPlayback = true))
        assertLabel(first, "0:20") // Same numeric cache key, different transport phase.
        publish(ordinary.copy(recording = b, wantsPlayback = true))
        assertLabel(first, "0:20")

        action("trim")
        publish(ordinary.copy(wantsPlayback = true))
        catalog(".position", "0:00.0") // Neither service intent nor source preparation is Trim playback start.
        InlineRecordingPreviewShadow.preparations.single().ready(60_000)
        range.interval(10_000, 45_000)
        range.seek(20_000)
        catalog(".position", "0:10.0")
        catalog(".duration", "0:45.0")
        assertLabel(first, "0:10.0", R.string.trim_start_accessibility, "0:10.0")
        assertLabel(last, "0:45.0", R.string.trim_end_accessibility, "0:45.0")
        range.interval(10_000, 40_000)
        assertEquals(20_000, range.cursor)
        assertLabel(last, "0:40.0", R.string.trim_end_accessibility, "0:40.0")

        InlineRecordingPreviewShadow.deferPreviewStart = true
        range.togglePreview()
        val obsolete = InlineRecordingPreviewShadow.previews.last()
        catalog(".position", pending)
        assertLabel(first, pending, R.string.trim_start_accessibility, "0:10.0")
        range.stopPreview()
        assertLabel(first, "0:10.0", R.string.trim_start_accessibility, "0:10.0")
        range.togglePreview()
        obsolete.started()
        assertLabel(first, pending, R.string.trim_start_accessibility, "0:10.0")
        val current = InlineRecordingPreviewShadow.previews.last()
        current.started()
        catalog(".position", "0:10.0")
        assertLabel(first, "0:10.0", R.string.trim_start_accessibility, "0:10.0")
        assertLabel(last, "0:40.0", R.string.trim_end_accessibility, "0:40.0")
        range.leaveTrim()
        publish(ordinary)
        current.started()
        catalog(".position", "0:20")
        catalog(".duration", "1:00")
        assertLabel(first, "0:20")
        assertLabel(last, "1:00")
    }

    @Test fun equalKeysNeverMergeDifferentReleasedTextAroundRoundingBoundaries() {
        val positions = buildList {
            add(Int.MIN_VALUE)
            for (center in listOf(0, 1_000, 60_000, 3_600_000, Int.MAX_VALUE)) {
                for (delta in -1001..1001) {
                    val position = center.toLong() + delta
                    if (position in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) add(position.toInt())
                }
            }
        }
        for (trim in listOf(false, true)) {
            val texts = HashMap<Long, String>()
            for (millis in positions) {
                val unit = nativeLibraryPlayerTimeUnit(millis, trim)
                val released = if (trim) expectedTenths(millis / 1000.0)
                    else expectedClock(millis.coerceAtLeast(0) / 1000L)
                assertEquals("millis=$millis trim=$trim", released, nativeLibraryPlayerTimeText(unit, trim))
                texts.putIfAbsent(unit, released)?.let { assertEquals("unit=$unit", it, released) }
            }
        }
    }

    @Test fun foreignAttachedPlaneWithMatchingTagsCannotStealTrimReadouts() {
        val range = openLongRecording()
        val (position, duration) = mountReadouts(range)
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(Int.MAX_VALUE)
        range.interval(10_000, 45_000)
        fun current(start: String, end: String) {
            assertLabel(position, start, R.string.trim_start_accessibility, start)
            assertLabel(duration, end, R.string.trim_end_accessibility, end)
        }
        current("0:10.0", "0:45.0")
        val correctHost = position.parent as FrameLayout
        val foreignRoot = FrameLayout(activity)
        (correctHost.parent as FrameLayout).addView(foreignRoot)
        try {
            val foreignHost = FrameLayout(activity).also { foreignRoot.addView(it) }
            fun decoy(original: TextView) = TextView(activity).also {
                it.tag = original.tag
                it.text = "foreign"
                it.contentDescription = "foreign name"
                ViewCompat.setStateDescription(it, "foreign state")
                foreignHost.addView(it)
            }
            val decoys = listOf(decoy(position), decoy(duration))
            fun unchanged() = decoys.forEach {
                assertTrue(it.isAttachedToWindow)
                assertEquals("foreign", it.text.toString())
                assertEquals("foreign name", it.contentDescription.toString())
                assertEquals("foreign state", ViewCompat.getStateDescription(it).toString())
            }
            assertTrue(range.view.isAttachedToWindow && correctHost.isAttachedToWindow)
            assertSame((range.view.parent as FrameLayout).parent, correctHost.parent)
            assertNotSame(correctHost.parent, foreignHost.parent)
            unchanged()
            assertNull(bindTimeReadout(range.id, foreignHost))
            current("0:10.0", "0:45.0")
            unchanged()
            range.interval(12_300, 41_700)
            current("0:12.3", "0:41.7")
            unchanged()
        } finally {
            (correctHost.parent as FrameLayout).removeView(foreignRoot)
        }
    }

    @Test fun retagInsideTrimTextCallbackKeepsNewOwnersAccessibility() {
        val range = openLongRecording()
        val (position, duration) = mountReadouts(range)
        action("trim")
        InlineRecordingPreviewShadow.preparations.single().ready(Int.MAX_VALUE)
        range.interval(10_000, 45_000)
        assertLabel(position, "0:10.0", R.string.trim_start_accessibility, "0:10.0")
        assertLabel(duration, "0:45.0", R.string.trim_end_accessibility, "0:45.0")
        assertTrue(position.isAttachedToWindow && duration.isAttachedToWindow)
        var callbacks = 0
        val watcher = object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                position.removeTextChangedListener(this)
                callbacks++
                assertEquals("0:12.3", s.toString())
                position.tag = "unrelated.role"
                position.contentDescription = "external name"
                ViewCompat.setStateDescription(position, "external state")
            }
        }
        position.addTextChangedListener(watcher)
        try {
            range.interval(12_300, 41_700)
            assertEquals(1, callbacks)
            assertEquals("unrelated.role", position.tag)
            assertEquals("external name", position.contentDescription.toString())
            assertEquals("external state", ViewCompat.getStateDescription(position).toString())
            assertLabel(duration, "0:41.7", R.string.trim_end_accessibility, "0:41.7")
        } finally {
            position.removeTextChangedListener(watcher)
        }
    }

}
