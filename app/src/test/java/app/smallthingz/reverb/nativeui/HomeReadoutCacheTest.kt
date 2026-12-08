package app.smallthingz.reverb.nativeui

import app.smallthingz.nativecomponents.reverb.NativeHomeReadouts
import app.smallthingz.reverb.ReverbBufferReadoutRows
import app.smallthingz.reverb.NativeItem
import app.smallthingz.reverb.CaptureBufferReadout
import app.smallthingz.reverb.CaptureBufferReadoutItems
import app.smallthingz.reverb.RetentionMode
import app.smallthingz.reverb.captureBufferReadout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class HomeReadoutCacheTest {
    private fun assertReadout(expected: CaptureBufferReadout, items: CaptureBufferReadoutItems) {
        assertEquals(NativeItem("home.primary", expected.primary, kind = "text"), items.primary)
        assertEquals(expected.secondary?.let { NativeItem("home.secondary", it, kind = "text") }, items.secondary)
    }

    @Test fun unchangedFlipFramesReuseTheSameReadoutUntilItsDisplayedInputsChange() {
        val cache = NativeHomeReadouts(ReverbBufferReadoutRows)
        val first = cache.items(RetentionMode.SIZE, false, 61f, 1_048_576L, "Off")
        repeat(120) {
            assertSame(first, cache.items(RetentionMode.SIZE, false, 61f, 1_048_576L, "Off"))
        }
        val second = cache.items(RetentionMode.SIZE, false, 95f, 2_097_152L, "Off")
        assertNotSame(first, second)
        repeat(120) {
            assertSame(second, cache.items(RetentionMode.SIZE, false, 95f, 2_097_152L, "Off"))
        }
        assertReadout(captureBufferReadout(RetentionMode.SIZE, false, 95f, 2_097_152L, "Off"), second)
    }

    @Test fun everyReadoutInputAndEnvironmentInvalidationReformatsWithoutChangingOutput() {
        val cache = NativeHomeReadouts(ReverbBufferReadoutRows)
        var previous = cache.items(null, false, 0f, 0L, "Off")
        fun changed(mode: RetentionMode?, disabled: Boolean, seconds: Float, bytes: Long, label: String) {
            val next = cache.items(mode, disabled, seconds, bytes, label)
            assertNotSame(previous, next)
            assertReadout(captureBufferReadout(mode, disabled, seconds, bytes, label), next)
            previous = next
        }
        changed(RetentionMode.TIME, false, 0f, 0L, "Off")
        changed(RetentionMode.TIME, false, 61f, 0L, "Off")
        changed(RetentionMode.TIME, false, 61f, 1_048_576L, "Off")
        changed(RetentionMode.SIZE, false, 61f, 1_048_576L, "Off")
        changed(RetentionMode.SIZE, true, 61f, 1_048_576L, "Off")
        changed(RetentionMode.SIZE, true, 61f, 1_048_576L, "Aus")
        cache.invalidate()
        changed(RetentionMode.SIZE, true, 61f, 1_048_576L, "Aus")
    }

    @Test fun cachedResultsEqualTheReleasedFormatterAcrossBoundaryAndNonFiniteInputs() {
        val cache = NativeHomeReadouts(ReverbBufferReadoutRows)
        val times = floatArrayOf(-1f, -0f, 0f, .999f, 1f, 59.999f, 60f, 3599.999f,
            3600f, Float.MAX_VALUE, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NaN)
        val sizes = longArrayOf(Long.MIN_VALUE, -1L, 0L, 1L, 1_048_575L, 1_048_576L,
            55_663_544L, Long.MAX_VALUE)
        for (mode in listOf(null, RetentionMode.TIME, RetentionMode.SIZE)) {
            for (disabled in listOf(false, true)) {
                for (seconds in times) for (bytes in sizes) {
                    val expected = captureBufferReadout(mode, disabled, seconds, bytes, "Off")
                    val actual = cache.items(mode, disabled, seconds, bytes, "Off")
                    assertReadout(expected, actual)
                    assertSame(actual, cache.items(mode, disabled, seconds, bytes, "Off"))
                }
            }
        }
    }

    @Test fun nanPayloadsShareTheDisplayedRowsButSignedZeroAndChangedLocaleInvalidateThem() {
        val cache = NativeHomeReadouts(ReverbBufferReadoutRows)
        val label = "Off"
        fun rows(s: Float, l: String = label) = cache.items(RetentionMode.TIME, false, s, 1024L, l)
        val a = rows(Float.fromBits(0x7fc00001))
        val b = rows(Float.fromBits(0x7fc98765), String(label.toCharArray()))
        assertSame(a, b)
        assertReadout(captureBufferReadout(RetentionMode.TIME, false, Float.NaN, 1024L, label), b)
        val plus = rows(0f)
        val minus = rows(-0f)
        assertEquals(plus, minus)
        assertNotSame(plus, minus)
        val localized = cache.items(null, true, -0f, 1024L, "Désactivé")
        assertReadout(CaptureBufferReadout("Désactivé", null), localized)
        assertSame(localized, cache.items(null, true, -0f, 1024L, String("Désactivé".toCharArray())))
        cache.invalidate()
        assertNotSame(localized, cache.items(null, true, -0f, 1024L, "Désactivé"))
    }
}
