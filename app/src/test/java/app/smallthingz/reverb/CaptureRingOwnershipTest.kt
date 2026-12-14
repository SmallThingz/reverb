package app.smallthingz.reverb

import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class CaptureRingOwnershipTest {
    private fun ring() = CapturePcmRing(CapturePcmBudget(2, 8, 26, 4))
    private val identity = CaptureReadIdentity(2, 3, 4, 1, 44_100, 1, 2, 2, 0)

    @Test fun atomicSettlementUsesLivePrefixAndNeverRetiresABlockedFence() {
        val ring = ring()
        val source = ByteBuffer.allocateDirect(8)
        fun append() {
            assertTrue(ring.complete(ring.reserve(identity, 8)!!, source, 8, 0, null, 0))
        }
        append()
        val first = ring.reserveFence(false)
        append()
        assertNull(ring.retireFenceIfDrained(first))
        val packet = ring.takeForWriter(first)!!
        assertNull(ring.retireFenceIfDrained(first))
        assertTrue(ring.completePacket(packet))
        assertNull(ring.takeForWriter(first))
        assertEquals(true, ring.retireFenceIfDrained(first))
        assertEquals(1L, first.afterSequence)
        assertThrows(IllegalArgumentException::class.java) { ring.takeForWriter(first) }
        val deferred = ring.reserveFence(true, deferPauseUntilPrefixDrained = true)
        append()
        val stop = ring.reserveStopFence(false)
        assertTrue(ring.completePacket(ring.takeForWriter(deferred)!!))
        assertTrue(ring.completePacket(ring.takeForWriter(deferred)!!, control = true))
        assertEquals(true, ring.retireFenceIfDrained(deferred))
        assertEquals(3L, deferred.afterSequence)
        ring.stop(false)
        assertEquals(false, ring.retireFenceIfDrained(stop))
        assertFalse(ring.status().fence)
    }

    @Test fun startupControlAndRetryOwnExactlyOneReadPost() {
        val ring = ring()
        assertFalse(ring.claimReadKick(pending = true))
        assertFalse(ring.readPosted())
        assertTrue(ring.claimReadKick(pending = false))
        assertFalse(ring.claimReadKick(pending = false))
        assertTrue(ring.readPosted())
        val source = ByteBuffer.allocateDirect(8)
        val lease = ring.reserve(identity, 8)!!
        assertFalse(ring.readPosted())
        assertThrows(IllegalStateException::class.java) { ring.claimReadRetryMillis() }
        assertFalse(ring.complete(lease, source, 0, 0, null, 0))
        assertEquals(20L, ring.claimReadRetryMillis())
        assertEquals(-1L, ring.claimReadRetryMillis())
        assertFalse(ring.claimReadKick(pending = false))
        assertTrue(ring.readPosted())
        val pause = ring.reserveFence(true)
        assertNull(ring.reserve(identity, 8))
        assertFalse(ring.readPosted())
        assertEquals(-1L, ring.claimReadRetryMillis())
        ring.completeFence(pause)
        assertTrue(ring.claimReadKick(pending = true))
        assertTrue(ring.complete(ring.reserve(identity, 8)!!, source, 6, 0, null, 0))
        assertEquals(0L, ring.claimReadRetryMillis())
        ring.inputFailed()
        assertFalse(ring.readPosted())
        assertFalse(ring.claimFailure())
        val packet = ring.takeForWriter(Long.MAX_VALUE)!!
        assertEquals(0L, ring.processedFrames())
        ring.completePacket(packet, delivered = true)
        assertEquals(3L, ring.processedFrames())
        assertTrue(ring.claimFailure())
        assertFalse(ring.claimFailure())
        assertFalse(ring.claimReadKick(pending = false))
    }

    @Test fun forcedRetirementCancelsPostsButStillAcceptsTheLateAcknowledgement() {
        val ring = ring()
        assertFalse(ring.retireInput(matchingRecord = false))
        assertTrue(ring.claimReadKick(pending = false))
        val read = ring.reserve(identity, 8)!!
        assertThrows(IllegalStateException::class.java) { ring.retireInput(matchingRecord = true) }
        ring.revokeInput()
        assertTrue(ring.retireInput(matchingRecord = false))
        assertFalse(ring.complete(read, ByteBuffer.allocate(8), 8, 0, null, 0))
        assertEquals(-1L, ring.claimReadRetryMillis())
        assertTrue(ring.isDrained())
        val next = ring()
        assertTrue(next.claimReadKick(pending = false))
        assertTrue(next.retireInput(matchingRecord = true))
        assertFalse(next.readPosted())
        assertFalse(next.claimReadKick(pending = false))
    }

    @Test fun formatBudgetMatchesReadAndDescriptorBoundaries() {
        for (rate in listOf(7_350, 7_374, 7_375, 8_000, 11_025, 44_100, 48_000, 95_999, 96_000)) {
            for (channels in 1..2) for (sample in listOf(1, 2, 4)) {
                val budget = CapturePcmBudget.forFormat(rate, channels, sample)
                val frame = channels * sample
                assertEquals(frame, budget.frameBytes)
                assertEquals(rate * frame, budget.maxReadBytes)
                assertEquals(rate * frame * 4, budget.ringBytes)
                assertEquals(rate * frame * 6L, budget.totalPcmBytes)
                assertEquals(3 + (4 * rate - 1) / (8 * rate / 1000), budget.packetCount)
            }
        }
        for (rate in listOf(Int.MIN_VALUE, 7_349, 96_001, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { CapturePcmBudget.forFormat(rate, 1, 1) }
        }
        assertThrows(IllegalArgumentException::class.java) { CapturePcmBudget.forFormat(44_100, 3, 1) }
        assertThrows(IllegalArgumentException::class.java) { CapturePcmBudget.forFormat(44_100, 1, 3) }
    }

    @Test fun maximalSequenceGapsSurviveByteAndDescriptorWrap() {
        val ring = ring()
        val source = ByteBuffer.allocateDirect(8)
        fun publish(value: Int) {
            val ticket = ring.reserve(identity, 8)!!
            source.putLong(0, value.toLong())
            assertTrue(ring.complete(ticket, source, 8, value.toLong(), null, 0))
        }
        fun drain(value: Int) {
            val sequence = 1L + 250 * value
            assertNull(ring.takeForWriter(sequence - 1))
            val packet = ring.takeForWriter(sequence)!!
            assertEquals(sequence, packet.lease.sequence)
            assertSame(identity, packet.lease.identity)
            assertEquals(value.toLong(), ByteBuffer.wrap(ring.writerBytes(packet)).long)
            ring.completePacket(packet)
        }
        publish(0)
        repeat(30) { i ->
            repeat(249) {
                assertFalse(ring.complete(ring.reserve(identity, 8)!!, source, 0, 0, null, 0))
            }
            publish(i + 1)
            drain(i)
        }
        drain(30)
        assertEquals(16, ring.status().highWaterBytes)
        assertTrue(ring.isDrained())
    }

    @Test fun writerRetainsScratchWhileProducerReusesSlots() {
        stress(ring(), false)
    }

    @Test fun concurrentMixedAndWholePagesNeverAliasTheWriter() {
        stress(CapturePcmRing(CapturePcmBudget(2, 8, 32, 4)), false)
        stress(CapturePcmRing(CapturePcmBudget(2, 8, 32, 4)), true)
    }

    private fun stress(ring: CapturePcmRing, wholePages: Boolean) {
        fun length(n: Int) = if (wholePages) 8 else 2 + (n % 4) * 2
        val space = Semaphore(3)
        val ready = Semaphore(0)
        val pool = Executors.newFixedThreadPool(2)
        val total = 20_000
        try {
            val reader = pool.submit {
                val source = ByteBuffer.allocateDirect(8)
                repeat(total) { n ->
                    space.acquire()
                    val lease = ring.reserve(identity, 8)!!
                    val count = length(n)
                    repeat(count) { source.put(it, (n + it).toByte()) }
                    check(ring.complete(lease, source, count, n.toLong(), null, 0))
                    ready.release()
                }
            }
            val writer = pool.submit {
                repeat(total) { n ->
                    ready.acquire()
                    val packet = ring.takeForWriter(Long.MAX_VALUE)!!
                    space.release()
                    assertEquals(n + 1L, packet.lease.sequence)
                    assertEquals(length(n), packet.byteCount)
                    assertEquals(n.toLong(), packet.endedAtNanos)
                    val scratch = ring.writerBytes(packet)
                    repeat(packet.byteCount) { assertEquals((n + it).toByte(), scratch[it]) }
                    ring.completePacket(packet)
                }
            }
            reader.get(20, TimeUnit.SECONDS)
            writer.get(20, TimeUnit.SECONDS)
            assertTrue(ring.isDrained())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test fun liveCadenceUsesEachReadsFactsAndOnlyThenClampsToAvailableSpace() {
        val q = CapturePcmRing(CapturePcmBudget(4, 192_000, 384_000, 8))
        val source = ByteBuffer.allocateDirect(192_000)
        for (rate in intArrayOf(7_350, 11_025, 44_100, 48_000, 96_000, Int.MAX_VALUE)) {
            val stamp = CaptureReadStamp(1, 2, 3, 0, rate, 2, 2, 2)
            for (mode in 0..3) {
                val visual = mode and 1 != 0
                val foreground = mode and 2 != 0
                val lease = q.reserveLive(foreground, stamp, 0, if (visual) 0L else null)!!
                val millis = if (visual) 8 else if (foreground) 40 else 1000
                val bytes = (rate.toLong() * millis / 1000 * 4).coerceAtMost(192_000).toInt()
                assertEquals(bytes, lease.requestedBytes)
                assertTrue(q.complete(lease, source, bytes, 0, null, 0))
                q.completePacket(q.takeForWriter(Long.MAX_VALUE)!!)
            }
        }
        val stamp = CaptureReadStamp(1, 2, 3, 0, 48_000, 2, 2, 2)
        for (bytes in intArrayOf(192_000, 4, 191_996)) {
            val lease = q.reserveLive(false, stamp, 0, null)!!
            assertEquals(if (bytes == 4) 192_000 else bytes, lease.requestedBytes)
            assertTrue(q.complete(lease, source, bytes, 0, null, 0))
        }
        assertNull(q.reserveLive(true, stamp, 0, null))
        assertTrue("7680 bytes requested" in q.exhaustionFailure()!!.message!!)
    }

    @Test fun liveLeaseOwnsImmutableBootClockAndVisualizationAcrossHandoffsAndRetirement() {
        val q = ring()
        val source = ByteBuffer.allocateDirect(8)
        fun reserve(n: Long, visual: Long?) = requireNotNull(
            q.reserveLive(false, CaptureReadStamp(n + 10, n + 20, n + 30, (n % 2).toByte(), 44_100, 1, 2, 2),
                Long.MIN_VALUE + n, visual)
        )
        fun publish(n: Long, visual: Long?): CapturePcmRing.Lease {
            val live = reserve(n, visual)
            assertSame(live, live.identity)
            source.putLong(0, n)
            assertTrue(q.complete(live, source, 8, Long.MAX_VALUE - n, n, n))
            return live
        }
        val first = publish(1, 1000L)
        val boot = first.identity
        val second = publish(2, null)
        assertNotSame(boot, second.identity)
        val read = requireNotNull(q.takeForWriter(1))
        assertSame(first, read)
        assertTrue(boot.belongsToVisualizationEpoch(1000L))
        assertFalse(second.identity.belongsToVisualizationEpoch(1000L))
        assertEquals(1L, ByteBuffer.wrap(q.writerBytes(read)).long)
        q.completePacket(read)
        val next = requireNotNull(q.takeForWriter(2))
        assertThrows(IllegalStateException::class.java) { q.writerBytes(read) }
        assertSame(second, next)
        assertEquals(2L, ByteBuffer.wrap(q.writerBytes(next)).long)
        q.completePacket(next)
        for (n in 3L..1024L) {
            val live = publish(n, n)
            assertNotSame(boot, live.identity)
            val current = requireNotNull(q.takeForWriter(n))
            assertSame(live, current)
            assertEquals(n, ByteBuffer.wrap(q.writerBytes(current)).long)
            q.completePacket(current)
        }
        val last = reserve(1025, 44L)
        assertThrows(IllegalArgumentException::class.java) { q.complete(first, source, 8, 0, null, 0) }
        q.stop(false)
        assertFalse(q.complete(last, source, 8, 0, null, 0))
        assertTrue(q.retireInput(true))
        assertEquals(Long.MIN_VALUE + 1, boot.startedAtNanos)
        assertEquals(11L, boot.inputEpoch)
        assertEquals(21L, boot.continuityGeneration)
        assertEquals(31L, boot.commandGeneration)
        assertTrue(boot.belongsToVisualizationEpoch(1000L))
        assertFalse(boot.belongsToVisualizationEpoch(44L))
        assertEquals(1.toByte(), boot.destinationCode)
    }

    @Test fun unchangedPublicationSharesOnlyPrimitivesNotClocksOrPcmOwners() {
        val source = ByteBuffer.allocateDirect(8)
        val stamp = CaptureReadStamp(60, 61, 62, 1, 48_000, 1, 2, 2)
        val q = ring()
        fun capture(n: Long): CaptureReadIdentity {
            val lease = requireNotNull(q.reserveLive(false, stamp, n, if (n == 0L) null else n))
            source.putLong(0, n)
            assertTrue(q.complete(lease, source, 8, n, null, n))
            val packet = requireNotNull(q.takeForWriter(n + 1))
            assertSame(lease, packet)
            assertEquals(n, ByteBuffer.wrap(q.writerBytes(packet)).long)
            assertEquals(n, lease.identity.startedAtNanos)
            assertEquals(62L, lease.identity.commandGeneration)
            q.completePacket(packet)
            return lease.identity
        }
        val old = capture(0)
        var recent = old
        for (n in 1L..4096L) {
            val next = capture(n)
            assertNotSame(recent, next)
            recent = next
        }
        assertTrue(q.retireInput(true))
        assertNull(old.visualizationEpoch)
        assertEquals(0L, old.startedAtNanos)
        assertTrue(recent.belongsToVisualizationEpoch(4096))
        // An async boot callback can hold either stamp. Check the actual
        // reference graph deterministically, without forcing GC or sleeping.
        assertTrue(stamp.javaClass.declaredFields.all { it.type.isPrimitive })
        for (id in listOf(old, recent)) {
            val owners = generateSequence<Class<*>>(id.javaClass) { it.superclass }
                .flatMap { it.declaredFields.asSequence() }
                .filterNot { it.type.isPrimitive || java.lang.reflect.Modifier.isStatic(it.modifiers) }
                .mapNotNull { it.apply { isAccessible = true }.get(id) }
                .filterNot { it is Long }
                .toList()
            assertSame(stamp, owners.single())
        }
    }

    @Test fun lateAckCannotReachFreshOwnerOrOverrideStop() {
        val old = ring()
        val fresh = ring()
        val stale = old.reserve(identity, 8)!!
        val live = fresh.reserve(identity, 8)!!
        val source = ByteBuffer.allocateDirect(8)
        assertThrows(IllegalArgumentException::class.java) { fresh.complete(stale, source, 8, 0, null, 0) }
        val fence = old.reserveFence(true)
        old.stop(true)
        assertTrue(old.beginForcedStopRelease())
        old.stop(false)
        assertFalse(old.complete(stale, source, 8, 0, null, 0))
        assertFalse(old.prefixDrained(fence))
        old.finishForcedStopRelease()
        assertTrue(old.prefixDrained(fence))
        old.completeFence(fence)
        assertEquals(1L, fence.afterSequence)
        assertThrows(IllegalArgumentException::class.java) { old.completeFence(fence) }
        assertTrue(old.isDrained())
        assertTrue(fresh.complete(live, source, 8, 0, null, 0))
        val packet = fresh.takeForWriter(1)!!
        assertSame(live, packet.lease)
        fresh.completePacket(packet)
        assertTrue(fresh.isDrained())
    }
}
