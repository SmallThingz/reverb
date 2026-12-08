package app.smallthingz.reverb.nativeui

import app.smallthingz.reverb.reverbTypography

import android.app.Application
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.TextView
import app.smallthingz.nativecomponents.reverb.PlayerTimestampMeasure
import app.smallthingz.reverb.R
import app.smallthingz.nativecomponents.reverb.ReverbNativeLibraries
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@LooperMode(LooperMode.Mode.PAUSED)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class TimestampProbeTest {
    @Test fun failedFirstBindRetainsDetachedProbeForChangedMeasuredText() {
        ReverbNativeLibraries.loadRenderer()
        val plane = FrameLayout(RuntimeEnvironment.getApplication())
        val tag = R.id.native_timestamp_measure
        val failure = IllegalStateException("first bind")
        var probe: TextView? = null
        try {
            PlayerTimestampMeasure.measure(plane, "0:00", 200, false, tag) { v ->
                probe = v
                assertSame(v, plane.getTag(tag))
                throw failure
            }
            fail("lost bind exception")
        } catch (caught: IllegalStateException) { assertSame(failure, caught) }
        val v = checkNotNull(probe)
        for (label in listOf("0:00", "2:34:56")) {
            val size = reverbTypography.measureTimestamp(plane, label, 200, false)
            assertSame(v, plane.getTag(tag))
            assertEquals(label, v.text.toString())
            assertEquals(WRAP_CONTENT, v.layoutParams.width)
            assertEquals(WRAP_CONTENT, v.layoutParams.height)
            assertNull(v.parent)
            assertEquals(0, plane.childCount)
            assertTrue((size ushr 32) in 1L..200L)
            assertTrue(size.toInt() > 0)
        }
    }

    @Test fun dateMeasurementReturnsBorrowedTimestampProbeWithoutChangingItsPolicy() {
        ReverbNativeLibraries.loadRenderer()
        val plane = FrameLayout(RuntimeEnvironment.getApplication())
        val tag = R.id.native_timestamp_measure
        val port = reverbTypography
        val before = port.measureTimestamp(plane, "1:23", 180, false)
        val probe = plane.getTag(tag) as TextView
        // Use non-default policies, so a reset to guessed framework defaults cannot pass.
        probe.breakStrategy = android.text.Layout.BREAK_STRATEGY_BALANCED
        probe.hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_FULL
        val date = port.measureLibraryDateHeader(plane, "Wednesday, September 23", 72, true)
        assertSame(probe, plane.getTag(tag))
        assertEquals(android.text.Layout.BREAK_STRATEGY_SIMPLE, probe.breakStrategy)
        assertEquals(android.text.Layout.HYPHENATION_FREQUENCY_NONE, probe.hyphenationFrequency)
        assertEquals(android.view.View.LAYOUT_DIRECTION_RTL, probe.layoutDirection)
        assertTrue((date ushr 32) in 1L..72L)
        assertTrue(date.toInt() > 0)
        val after = port.measureTimestamp(plane, "1:23", 180, false)
        assertSame(probe, plane.getTag(tag))
        assertNull(probe.parent)
        assertEquals(0, plane.childCount)
        assertEquals(android.text.Layout.BREAK_STRATEGY_BALANCED, probe.breakStrategy)
        assertEquals(android.text.Layout.HYPHENATION_FREQUENCY_FULL, probe.hyphenationFrequency)
        assertEquals(android.view.View.LAYOUT_DIRECTION_LTR, probe.layoutDirection)
        assertEquals(before, after)
    }
}
