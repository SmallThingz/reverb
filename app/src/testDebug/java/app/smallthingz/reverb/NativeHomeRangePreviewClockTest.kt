package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.NativeHomeRangePreviewClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeHomeRangePreviewClockTest {
    @Test fun sixtyDayWaveformProjectsTheAudibleHeadAndPausesAtTheRawQueueFence() {
        val day = 86_400.0
        val identity = Any()
        val clock = NativeHomeRangePreviewClock(60 * day, 15 * day, 45 * day, identity)
        assertNull(clock.paused(1_000L, 2))

        val anchor = clock.sample(30 * day, 1_000L, 30 * day + 4, 1)
        assertSame(identity, anchor.transportIdentity)
        assertEquals(536_870_912, anchor.startMillis)
        assertEquals(1_073_741_824, anchor.positionMillis)
        assertEquals(1_073_743_481, anchor.endMillis)
        assertFalse(anchor.playing)
        assertEquals(anchor.positionMillis, anchor.positionAt(3_000L))

        val paused = requireNotNull(clock.paused(3_000L, 2))
        assertEquals(1_073_742_652, paused.positionMillis)
        assertFalse(paused.playing)
        assertEquals(2L, paused.epoch)
        assertEquals(anchor.endMillis, requireNotNull(clock.paused(20_000L, 2)).positionMillis)

        val next = clock.sample(30 * day + 3, 4_000L, 46 * day, 3)
        assertEquals(1_073_743_066, next.positionMillis)
        assertEquals(1_610_612_735, next.endMillis)
        val end = clock.finished(5_000L, 3)
        assertEquals(next.endMillis, end.positionMillis)
        assertEquals(end.positionMillis, end.positionAt(Long.MAX_VALUE))
    }

    @Test fun ordinaryWaveformInterpolatesInMillisecondsUpToTheQueuedAudio() {
        val clock = NativeHomeRangePreviewClock(12.0, 1.25, 10.75, Any())
        val anchor = clock.sample(1.5, 1_000L, 2.25, 1)
        assertTrue(anchor.playing)
        assertEquals(1_250, anchor.startMillis)
        assertEquals(1_500, anchor.positionMillis)
        assertEquals(1_875, anchor.positionAt(1_375L))
        assertEquals(2_250, anchor.positionAt(4_000L))
        assertEquals(1_875, requireNotNull(clock.paused(1_375L, 2)).positionMillis)
        assertEquals(1_500, requireNotNull(clock.paused(500L, 2)).positionMillis)
        assertEquals(10_750, clock.finished(10_000L, 2).positionMillis)
    }

    @Test fun realtimeCutoffAndReplacementQueueUseTheLatestAudibleSample() {
        for (extraMillis in 0L..1L) {
            val duration = (Int.MAX_VALUE.toLong() + extraMillis) / 1_000.0
            val identity = Any()
            val clock = NativeHomeRangePreviewClock(duration, 1.0, duration, identity)
            val first = clock.sample(2.0, -1L, 8.0, 7)
            assertEquals(extraMillis == 0L, first.playing)
            assertEquals(8_000, first.endMillis)
            // With room to advance, a missing timestamp alone freezes pause.
            assertEquals(2_000, requireNotNull(clock.paused(9_000L, 8)).positionMillis)

            val next = clock.sample(4.0, 500L, 3.0, 9)
            assertEquals(4_000, next.positionMillis)
            assertEquals(4_000, next.endMillis)
            val stopped = requireNotNull(clock.paused(9_000L, 10))
            assertSame(identity, stopped.transportIdentity)
            assertEquals(10L, stopped.epoch)
            assertEquals(next.positionMillis, stopped.positionMillis)
            assertEquals(next.endMillis, stopped.endMillis)
            assertEquals(Int.MAX_VALUE, clock.finished(9_000L, 10).positionMillis)
        }
    }
}
