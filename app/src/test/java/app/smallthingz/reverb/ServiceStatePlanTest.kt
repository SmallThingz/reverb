package app.smallthingz.reverb

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class ServiceStatePlanTest {
    @Test fun teardownAlwaysWinsAndEvenOneStaleEpochRejectsPublication() {
        val epochs = longArrayOf(Long.MAX_VALUE, Long.MIN_VALUE, 0, 1, 1L shl 32)
        for (mask in 0..7) for (a in epochs) for (b in epochs) for (c in epochs) for (d in epochs) {
            val retiring = mask and 1 != 0
            val ready = mask and 2 != 0
            val pending = mask and 4 != 0
            val expected = when {
                retiring -> ServiceWire.UNAVAILABLE
                !ready && pending -> ServiceWire.AWAITING
                !ready -> ServiceWire.UNAVAILABLE
                a != b || c != d -> ServiceWire.RESAMPLE
                else -> ServiceWire.CURRENT
            }
            assertEquals(expected, ServiceWire.delivery(retiring, ready, pending, a, b, c, d))
        }
    }

    @Test fun failureReplacesOnlyTheFirstDifferentSuffixOrRetiresAShortenedTail() {
        for (old in 0..8) for (new in 1..8) for (equal in 0..255) {
            var i = 0
            while (i < old && i < new && equal and (1 shl i) != 0) i++
            assertEquals(if (i == old && i == new) -1 else i * 2, ServiceWire.failureSuffix(old, new, equal))
        }
    }

    @Test fun aThrowingCauseDoesNotReplaceTheLastEpisodeAndHashCollisionsNeverHideChanges() {
        val gate = RecorderStateReadErrorGate()
        fun failure(detail: String?) = IOException("wrapper", IOException(detail))
        assertEquals("Aa".hashCode(), "BB".hashCode())
        assertTrue(gate.shouldReportFailure(failure("Aa")))
        assertTrue(gate.shouldReportFailure(failure("BB")))
        val invalid = object : Throwable() {
            override val cause: Throwable? get() = error("malformed")
        }
        assertThrows(IllegalStateException::class.java) { gate.shouldReportFailure(invalid) }
        assertFalse(gate.shouldReportFailure(failure("BB")))
        assertTrue(gate.shouldReportFailure(failure(null)))
        assertTrue(gate.shouldReportFailure(failure("")))
        assertFalse(gate.shouldReportFailure(failure("")))
    }
}
