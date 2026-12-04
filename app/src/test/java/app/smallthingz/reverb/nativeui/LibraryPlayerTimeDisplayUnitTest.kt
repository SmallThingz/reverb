package app.smallthingz.reverb.nativeui

import android.widget.FrameLayout
import android.widget.TextView
import app.smallthingz.reverb.InlineLibraryPlaybackFixture
import app.smallthingz.reverb.InlineRecordingPreviewShadow
import app.smallthingz.reverb.NativeLibraryRange
import app.smallthingz.reverb.NativeLibraryRangeSlots
import app.smallthingz.reverb.R
import app.smallthingz.reverb.formatRangeTimeInput
import app.smallthingz.reverb.nativeLibraryPlayerTimeText
import app.smallthingz.reverb.nativeLibraryPlayerTimeUnit
import app.smallthingz.reverb.recorderDurationText
import org.junit.Assert.*
import org.junit.Test

class LibraryPlayerTimeDisplayUnitTest : InlineLibraryPlaybackFixture() {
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
        NativeLibraryRangeSlots.bindTimeReadout(range.id, content)
        for (view in listOf(position, duration)) {
            assertTrue(view.isAttachedToWindow)
            val item = library.page().items.single { it.id == view.tag }
            assertEquals(item.label + "\n" + item.value, view.text.toString())
        }
        return position to duration
    }

    private fun assertLabel(view: TextView, title: Int, time: String) {
        assertEquals(activity.getString(title) + "\n" + time, view.text.toString())
    }

    @Test fun playbackKeysChangeAtWholeSecondsAndClampNegativePositions() {
        val range = openLongRecording()
        val (position, duration) = mountReadouts(range)
        for ((millis, unit) in listOf(Int.MIN_VALUE to 0L, 999 to 0L, 1000 to 1L, Int.MAX_VALUE to 2_147_483L)) {
            publish(retained(range.row, position = millis).copy(durationMillis = Int.MAX_VALUE))
            assertEquals(unit, nativeLibraryPlayerTimeUnit(millis, false))
            assertLabel(position, R.string.native_library_seek_time, recorderDurationText(unit))
            assertLabel(duration, R.string.recording_details_duration, recorderDurationText(Int.MAX_VALUE / 1000L))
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
            assertLabel(position, R.string.native_library_seek_time, formatRangeTimeInput(millis / 1000.0))
            assertLabel(duration, R.string.recording_details_duration, formatRangeTimeInput(Int.MAX_VALUE / 1000.0))
        }
        noStart()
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
                val released = if (trim) formatRangeTimeInput(millis / 1000.0)
                    else recorderDurationText(millis.coerceAtLeast(0) / 1000L)
                assertEquals("millis=$millis trim=$trim", released, nativeLibraryPlayerTimeText(unit, trim))
                texts.putIfAbsent(unit, released)?.let { assertEquals("unit=$unit", it, released) }
            }
        }
    }
}
