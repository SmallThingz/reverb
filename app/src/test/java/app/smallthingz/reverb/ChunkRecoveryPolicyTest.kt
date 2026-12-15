package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.Retirement
import app.smallthingz.reverb.CaptureWriter.Retirement.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import org.junit.Assert.*
import org.junit.Test

class ChunkRecoveryPolicyTest {
    private fun settlement(replay: Boolean, expected: Boolean, vararg events: Pair<Retirement, Int>) {
        var i = 0
        assertEquals(expected, CaptureWriter.retire(replay) { code ->
            val (event, outcome) = events[i++]
            assertEquals(event, Retirement.entries[code])
            outcome
        })
        assertEquals(events.size, i)
    }

    @Test fun inabilityToObserveOrSyncIsNeverAbsence() {
        val prefix = arrayOf(PINNED to 0, RECOVER to 1, PENDING_MARKER to 1)
        settlement(false, false, *prefix, FORCE_MARKER to 0, REMEMBER to 1)
        val ready = prefix + arrayOf(FORCE_MARKER to 1, CLEAR_BARRIER to 1)
        settlement(false, false, *ready, EXISTING_CLAIM to 1, FORCE_CHUNKS to 0, REMEMBER to 1)
        settlement(false, false, *ready, EXISTING_CLAIM to 0, SOURCE_STATE to 2, REMEMBER to 1, UNAVAILABLE to 0)
        settlement(false, false, *ready, EXISTING_CLAIM to 0, SOURCE_STATE to 1, FORCE_CHUNKS to 0, REMEMBER to 1)
        settlement(false, true, *ready, EXISTING_CLAIM to 0, SOURCE_STATE to 1, FORCE_CHUNKS to 1,
            REMOVE_MARKER to 1, RELEASE to 1)
    }

    @Test fun secondPinCheckAndClaimProofAreMandatory() {
        val ready = arrayOf(PINNED to 0, RECOVER to 1, PENDING_MARKER to 0, EXISTING_CLAIM to 0,
            SOURCE_STATE to 0, REGULAR to 1, PROOF to 1, ACQUIRE to 1)
        settlement(false, false, *ready, PINNED to 1, DEFER to 1)
        val claimed = arrayOf(PINNED to 0, INVALIDATE to 1, CLAIM_STATE to 0)
        for (invalid in listOf(-1, 0)) {
            settlement(false, false, *ready, *claimed, CLAIM_PROOF to invalid, PRESERVE_CLAIM to 0, REMEMBER to 1)
            settlement(true, true, *claimed, CLAIM_PROOF to invalid, PRESERVE_CLAIM to 1, FORGET_CLAIM to 1,
                REMOVE_MARKER to 1, RELEASE to 1)
        }
        settlement(false, false, *ready, *claimed, CLAIM_PROOF to 1, UNLINK to 0, REMEMBER to 1)
        settlement(true, false, *claimed, CLAIM_PROOF to 1, UNLINK to 1, FORGET_CLAIM to 1,
            REMOVE_MARKER to 0, REMEMBER to 1)
        settlement(true, true, *claimed, CLAIM_PROOF to 1, UNLINK to 1, FORGET_CLAIM to 1,
            REMOVE_MARKER to 1, RELEASE to 1)
    }

    @Test fun retirementStopsOnThrownPublicationBarrier() {
        val failure = IOException("visible rename, unavailable sync")
        val seen = mutableListOf<Retirement>()
        val error = runCatching {
            CaptureWriter.retire(false) { code ->
                val step = Retirement.entries[code]
                seen += step
                when (step) {
                    PINNED, PENDING_MARKER, EXISTING_CLAIM, SOURCE_STATE -> 0
                    ACQUIRE -> throw failure
                    else -> 1
                }
            }
        }.exceptionOrNull()
        assertSame(failure, error)
        assertEquals(ACQUIRE, seen.last())
    }

    @Test fun tombstoneRequiresAllBoundGeometryAndV3Width() {
        val fields = longArrayOf(0xffff_ffff, Long.MIN_VALUE, 48000, 2, 3, 80, 10, -42, 33, 123)
        fun matches(wire: LongArray) = CaptureWriter.matchesRetirement(wire, 0xffff_ffff, Long.MIN_VALUE,
            48000, 2, 3, 80, 10, -42, 33)
        assertTrue(matches(fields))
        for (i in 0..8) assertFalse(matches(fields.copyOf().also { it[i]++ }))
        for (size in listOf(0, 5, 9, 11)) assertFalse(matches(fields.copyOf(size)))
    }

    private class Scan(val rest: IntArray, val retiredIds: IntArray = intArrayOf()) : ChunkRecovery {
        val projection = ByteBuffer.allocate(12 + 260 * 20).order(LITTLE_ENDIAN).apply {
            putLong(71).putInt(-2)
            repeat(260) { putInt(it - 262).putLong(9000L + it).putInt(48000).putInt(258) }
        }.array()
        var mismatch = false
        var failure: Exception? = null
        var partitioned: Boolean? = null
        var preserved: List<Int>? = null
        var published: Pair<Long, Int>? = null
        var gaps = -1
        private var row = 0
        private var position = 0
        override fun evidence(ids: IntArray, buffer: ByteArray, count: Int) {
            for (i in 0 until count) {
                val at = i * 21
                val index = row++
                assertEquals(index - 262, ids[i])
                buffer[at] = when (index) {
                    0, 127, 128, 259 -> 0
                    153 -> 1
                    else -> 2
                }
                projection.copyInto(buffer, at + 1, 12 + index * 20, 32 + index * 20)
                if (mismatch && index == 258) buffer[at + 20]++
            }
        }
        override fun partition(indexed: Boolean): IntArray {
            partitioned = indexed
            return rest.copyOf()
        }
        override fun preserve(ids: IntArray, count: Int, gaps: Int) {
            this.gaps = gaps
            preserved = ids.take(count)
            failure?.let { throw it }
        }
        override fun retired(buffer: ByteArray): Int {
            val n = minOf(retiredIds.size - position, buffer.size / 4)
            ByteBuffer.wrap(buffer).order(LITTLE_ENDIAN).asIntBuffer().put(retiredIds, position, n)
            position += n
            return n
        }
        override fun publish(ids: IntArray, generation: Long, next: Int) {
            assertNull(published)
            published = generation to next
        }
    }

    @Test fun interiorHolesCrossTileBoundariesAndRetiredTailUsesOneOrigin() {
        val retired = IntArray(1400) { it + 5 } + intArrayOf(Int.MIN_VALUE + 5, -1)
        val scan = Scan(intArrayOf(4, -1, -3, -2, Int.MAX_VALUE), retired)
        assertTrue(CaptureWriter.reconcile(scan.projection, scan))
        assertEquals(listOf(-2, -1, 4), scan.preserved)
        assertEquals(2, scan.gaps)
        assertEquals(71L to 1405, scan.published)
    }

    @Test fun mismatchInLastTileDiscardsTheWholeIndexAndNeverPreserves() {
        val scan = Scan(intArrayOf(-1, 1, 0)).apply { mismatch = true }
        assertTrue(CaptureWriter.reconcile(scan.projection, scan))
        assertEquals(false, scan.partitioned)
        assertNull(scan.preserved)
        assertEquals(0L to 2, scan.published)
    }

    @Test fun preservationFailureCannotPublishAndMalformedWidthsCannotPartition() {
        val scan = Scan(intArrayOf(-4)).apply { failure = IOException("stale quarantine sync") }
        assertSame(scan.failure, runCatching { CaptureWriter.reconcile(scan.projection, scan) }.exceptionOrNull())
        assertNull(scan.published)
        for (n in listOf(0, 11, 13, 31, 33)) {
            val empty = Scan(intArrayOf())
            assertFalse(CaptureWriter.reconcile(ByteArray(n), empty))
            assertNull(empty.partitioned)
            assertNull(empty.published)
        }
    }
}
