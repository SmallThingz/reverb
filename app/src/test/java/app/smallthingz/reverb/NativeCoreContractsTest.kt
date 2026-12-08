package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import app.smallthingz.nativecomponents.reverb.PlayerTime.formatRangeTimeInput
import app.smallthingz.nativecomponents.reverb.PlayerTime.recorderDurationText

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeCoreContractsTest {
    @Test fun cleanupRethrowingThePrimaryPreservesItsIdentityAndRunsOnce() {
        val primary = AssertionError("capture failed")
        var releases = 0
        val terminal = closePreservingPrimaryFailure(primary) {
            releases++
            throw primary
        }
        assertSame(primary, terminal)
        assertEquals(1, releases)
        assertTrue(primary.suppressed.isEmpty())
    }

    @Test fun durationFieldsHaveStableAsciiPaddingAtTransitionsAndLongExtremes() {
        val expected = mapOf(
            Long.MIN_VALUE to "0:00", 0L to "0:00", 59L to "0:59", 60L to "1:00",
            599L to "9:59", 600L to "10:00", 3599L to "59:59", 3600L to "1:00:00",
            36_601L to "10:10:01", Long.MAX_VALUE to "2562047788015215:30:07",
        )
        expected.forEach { (seconds, text) -> assertEquals(text, recorderDurationText(seconds)) }
    }

    @Test fun displayedTenthsStayBelowTheNextRepresentableBoundary() {
        assertEquals("59:59.9", formatRangeTimeInput(Math.nextDown(3600.0)))
        assertEquals("1:00:00.0", formatRangeTimeInput(3600.0))
        for (value in listOf(-1.0, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)) {
            assertEquals("0:00.0", formatRangeTimeInput(value))
        }
    }
}
