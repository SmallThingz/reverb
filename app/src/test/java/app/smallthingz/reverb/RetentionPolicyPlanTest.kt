package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class RetentionPolicyPlanTest {
    @Test fun completePublicationMustBeProvenBeforeSkippingEitherBarrier() {
        repeat(16) { bits ->
            val matches = bits and 1 != 0
            val current = bits and 2 != 0
            val equal = bits and 4 != 0
            val all = bits and 8 != 0
            val plan = CapturePolicy.retentionPublication(matches, current, equal, all)
            assertEquals(!matches, plan and 2 != 0)
            assertEquals(!(matches && current && equal && all), plan and 1 != 0)
        }
    }

    @Test fun frameGeometryMatchesTheStoreAcrossBothModes() {
        for (mode in RetentionMode.entries) for (frame in listOf(-1, 0, 1, 2, 3, 8, Int.MAX_VALUE)) {
            for (value in listOf(Long.MIN_VALUE, -1L, 0L, 1L, 7L, 8L, Long.MAX_VALUE)) {
                val size = mode == RetentionMode.SIZE
                val limit = CapturePolicy.retentionValue(size, if (size) 123 else value,
                    if (size) value else 456, frame)
                assertEquals(normalizeRetentionValue(mode, value, frame), limit)
            }
        }
    }

    @Test fun badJournalLeavesNoPartialOutput() {
        val bytes = encodeRetentionRecoveryConfiguration(RetentionConfiguration(RetentionMode.SIZE, 1, 2, 3, 4))
        val out = LongArray(4) { -1L }
        bytes[28] = (bytes[28].toInt() xor 1).toByte()
        assertEquals(-1, CapturePolicy.readRetention(bytes, out))
        assertTrue(out.all { it == -1L })
        assertEquals(-1, CapturePolicy.readRetention(bytes, LongArray(3)))
    }
}
