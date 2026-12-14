package app.smallthingz.reverb

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class CapturePcmRingTest {
    private fun identity(destination: Byte = 0) = CaptureReadIdentity(1, 2, 3, destination, 44_100, 1, 2, 2, 0)
    private fun ring() = CapturePcmRing(CapturePcmBudget(2, 8, 32, 8))
    @Suppress("UNCHECKED_CAST")
    private fun pages(q: CapturePcmRing) = CapturePcmRing::class.java
        .getDeclaredField("pages").apply { isAccessible = true }.get(q) as Array<ByteArray>

    private fun append(q: CapturePcmRing, bytes: ByteArray, requested: Int = bytes.size): CapturePcmRing.Lease {
        val lease = requireNotNull(q.reserve(identity(), requested))
        assertTrue(q.complete(lease, ByteBuffer.wrap(bytes), bytes.size, 4, null, 5))
        return lease
    }
    private fun consume(q: CapturePcmRing): ByteArray {
        val packet = requireNotNull(q.poll())
        return q.transferToWriter(packet).copyOf(packet.byteCount).also { q.completePacket(packet) }
    }

    @Test fun idleEmptyPumpKeepsRetryPacingWithoutWriterGrantsUntilActualFailure() {
        val q = ring()
        val commands = CaptureControlMailbox<Unit>()
        val source = ByteBuffer.allocateDirect(8)
        fun ack(lease: CapturePcmRing.Lease, bytes: Int = 0) =
            commands.withPump { q.publish(it, lease, source, bytes, 2, null, 0) }
        assertTrue(q.claimReadKick(false))
        repeat(2) { round ->
            repeat(CapturePcmRing.MAX_CONSECUTIVE_EMPTY_READS - 1) {
                val plan = ack(requireNotNull(q.reserve(identity(), 8)))
                assertEquals(CapturePcmRing.POST_READER or (20 shl 13), plan)
                assertFalse(commands.enterWriter())
                assertFalse(q.claimReadKick(false))
                assertEquals(-1L, q.claimReadRetryMillis())
                assertTrue(q.isDrained())
            }
            val last = requireNotNull(q.reserve(identity(), 8))
            if (round == 0) {
                val plan = ack(last, 8)
                assertTrue(plan and CapturePcmRing.POST_WRITER != 0)
                assertTrue(plan and CapturePcmRing.POST_READER != 0)
                assertTrue(plan and CapturePcmRing.INLINE_READER != 0)
                assertEquals(0, (plan and CapturePcmRing.INLINE_READER.inv()) ushr 13)
                val pcm = requireNotNull(commands.withPump { q.takeDispatched(it) })
                assertSame(last, pcm.lease)
                assertFalse(q.completePacket(pcm))
            } else {
                assertThrows(java.io.IOException::class.java) { ack(last) }
                assertTrue(q.isReading())
                q.inputFailed()
                assertFalse(q.complete(last, source, 0, 0, null, 0))
                assertFalse(q.readPosted())
                assertTrue(q.claimFailure())
                assertFalse(q.claimFailure())
            }
        }
    }

    @Test fun zeroAckLeavesBlockedFenceBacklogCloseAndRetirementOnOriginalDispatchPath() {
        for (case in 0..6) {
            val q = ring()
            val commands = CaptureControlMailbox<Unit>()
            assertTrue(q.claimReadKick(false))
            if (case == 0 || case == 1) append(q, byteArrayOf(1, 2))
            if (case == 1) assertNotNull(q.takeForWriter(Long.MAX_VALUE))
            if (case == 0 || case == 1) assertTrue(q.claimReadKick(false))
            val lease = requireNotNull(q.reserve(identity(), 8))
            when (case) {
                2 -> q.reserveFence(false)
                3 -> assertEquals(CaptureControlMailbox.Admission.ACCEPTED,
                    commands.offer(CaptureControlMailbox.Kind.NORMAL, {}, {}, {}))
                4 -> commands.closeAdmission()
                5 -> q.stop(false)
                6 -> { q.revokeInput(); assertTrue(q.retireInput(false)) }
            }
            val plan = commands.withPump { q.publish(it, lease, ByteBuffer.allocate(0), 0, 0, null, 0) }
            assertEquals("case=$case", 0, plan)
            assertFalse(q.isReading())
            assertFalse(q.readPosted())
            assertEquals(CaptureControlMailbox.Wake.POST, commands.requestWriter())
        }
    }

    @Test fun dispatchedPumpKeepsExactlyOnePostAndWrapsSlotsAndPcmTogether() {
        val q = CapturePcmRing(CapturePcmBudget(2, 8, 26, 4))
        val commands = CaptureControlMailbox<Unit>()
        val source = ByteBuffer.allocateDirect(8)
        val identity = identity()
        assertTrue(q.claimReadKick(false))
        fun consume(sequence: Long, more: Boolean) {
            val packet = requireNotNull(commands.withPump { q.takeDispatched(it) })
            assertEquals(sequence, packet.lease.sequence)
            assertEquals(sequence, ByteBuffer.wrap(q.writerBytes(packet)).long)
            assertFalse(commands.enterWriter())
            assertEquals(more, q.completePacket(packet, delivered = true))
            if (more) assertEquals(CaptureControlMailbox.Wake.POST, commands.requestWriter())
        }
        for (n in 1L..512L) {
            val lease = requireNotNull(q.reserve(identity, 8))
            source.putLong(0, n)
            val plan = commands.withPump { q.publish(it, lease, source, 8, n, null, 0) }
            assertEquals(n == 1L, plan and CapturePcmRing.POST_WRITER != 0)
            assertTrue(plan and CapturePcmRing.POST_READER != 0)
            assertFalse(q.claimReadKick(false))
            if (n >= 3) consume(n - 2, true)
        }
        consume(511, true)
        consume(512, false)
        assertTrue(q.isDrained())
        assertEquals(2048L, q.processedFrames())
    }

    @Test fun dispatchedPumpPreservesPendingControlAndWriterGrantAcrossFastMiss() {
        val q = ring()
        val commands = CaptureControlMailbox<CapturePcmRing.Fence>()
        assertTrue(q.claimReadKick(false))
        val lease = requireNotNull(q.reserve(identity(), 8))
        assertEquals(CaptureControlMailbox.Admission.ACCEPTED, commands.offer(
            CaptureControlMailbox.Kind.NORMAL, { q.reserveFence(true) }, {}, {}))
        assertEquals(CaptureControlMailbox.Wake.POST, commands.requestWriter())
        val plan = commands.withPump { q.publish(it, lease, ByteBuffer.allocate(8), 8, 2, null, 0) }
        assertEquals(0, plan and (CapturePcmRing.POST_READER or CapturePcmRing.POST_WRITER))
        assertNull(commands.withPump { q.takeDispatched(it) })
        assertTrue(commands.enterWriter())
        assertFalse(commands.enterWriter())
        val ticket = requireNotNull(commands.claim())
        val packet = requireNotNull(q.takeForWriter(ticket.boundary))
        assertSame(lease, packet.lease)
        assertTrue(q.completePacket(packet, control = true))
        assertTrue(commands.begin(ticket))
        q.completeFence(ticket.boundary)
        commands.finish(ticket)
        assertTrue(q.claimReadKick(false))
        assertEquals(CaptureControlMailbox.Wake.POST, commands.requestWriter())
        assertNull(commands.withPump { q.takeDispatched(it) })
        assertTrue(commands.enterWriter())
    }

    @Test fun failedPostRevokesFusedRetryAndClearsQueuedAudio() {
        val q = ring()
        val commands = CaptureControlMailbox<Unit>()
        assertTrue(q.claimReadKick(false))
        val lease = requireNotNull(q.reserve(identity(), 8))
        val plan = commands.withPump { q.publish(it, lease, ByteBuffer.allocate(8), 8, 2, null, 0) }
        assertTrue(plan and CapturePcmRing.POST_READER != 0 && q.readPosted())
        q.writerFailed()
        assertTrue(commands.failDispatch())
        assertFalse(q.readPosted())
        assertNull(commands.withPump { q.takeDispatched(it) })
        assertFalse(commands.enterWriter())
        assertTrue(q.isDrained())
    }

    @Test fun directReadStagesOnlyIdlePacketsAndKeepsSequenceAndCapacityAcrossSwitch() {
        val q = ring()
        val source = ByteBuffer.allocateDirect(8)
        val lease = requireNotNull(q.reserve(identity(0), 8))
        val fence = q.reserveFence(false)
        source.put(byteArrayOf(4, 5, 6, 7)).limit(4)
        assertTrue(q.complete(lease, source, 4, 4, null, 5))
        assertEquals(4, q.status().occupiedBytes)
        val next = requireNotNull(q.reserve(identity(1), 8))
        source.clear()
        source.put(ByteArray(8) { 2 })
        assertTrue(q.complete(next, source, 8, 6, null, 7))
        val first = requireNotNull(q.poll(fence.afterSequence))
        val pages = pages(q)
        assertArrayEquals(ByteArray(4), pages[0].copyOf(4)) // No idle packet copy into the FIFO.
        assertArrayEquals(ByteArray(4) { 2 }, pages[0].copyOfRange(4, 8))
        assertArrayEquals(ByteArray(4) { 2 }, pages[1].copyOf(4))
        assertSame(lease, first.lease)
        assertEquals(12, q.status().occupiedBytes)
        val scratch = q.transferToWriter(first)
        assertEquals(12, q.status().occupiedBytes)
        assertFalse(q.prefixDrained(fence))
        assertArrayEquals(byteArrayOf(4, 5, 6, 7), scratch.copyOf(4))
        q.completePacket(first)
        assertTrue(q.prefixDrained(fence))
        assertNull(q.poll(fence.afterSequence))
        q.completeFence(fence)
        val busy = requireNotNull(q.poll())
        assertSame(next, busy.lease)
        assertSame(scratch, q.transferToWriter(busy))
        assertArrayEquals(ByteArray(8) { 2 }, scratch)
        q.completePacket(busy)
        append(q, ByteArray(8) { 3 })
        q.stop(preserveInFlight = false)
        val final = requireNotNull(q.poll())
        assertArrayEquals(ByteArray(4), pages[0].copyOf(4))
        assertSame(scratch, q.transferToWriter(final))
        assertArrayEquals(ByteArray(8) { 3 }, scratch)
        q.completePacket(final)
        assertTrue(q.isDrained())
    }

    @Test fun alignedBacklogHandsOffTheOriginalPageAndProducerCanReuseItsSlotImmediately() {
        val q = ring()
        val original = pages(q).copyOf()
        assertEquals(4, original.size)
        fun send(n: Int) { append(q, ByteArray(8) { n.toByte() }) }
        for (n in 1..4) send(n)
        val first = checkNotNull(q.takeForWriter(1))
        val initialScratch = q.writerBytes(first)
        val pool = (original.toSet() + setOf(initialScratch))
        assertEquals(5, pool.size)
        send(5)
        q.completePacket(first)
        for (n in 2..1024) {
            val page = (n - 1) % 4
            val ready = pages(q)[page]
            val packet = checkNotNull(q.takeForWriter(n.toLong()))
            val scratch = q.writerBytes(packet)
            assertSame(ready, scratch)
            assertFalse(pages(q).any { it === scratch })
            assertEquals(pool, pages(q).toSet() + setOf(scratch))
            send(n + 4) // Reuses the page just handed off, while the writer still owns its bytes.
            assertArrayEquals(ByteArray(8) { n.toByte() }, scratch)
            q.completePacket(packet)
        }
        for (n in 1025..1028) assertArrayEquals(ByteArray(8) { n.toByte() }, consume(q))
        assertTrue(q.isDrained())
    }

    @Test fun fullBacklogUsesPreparedBackingThroughExhaustionAndDrain() {
        val q = CapturePcmRing(CapturePcmBudget(2, 8, 26, 8))
        val prepared = pages(q).single()
        assertEquals(26, prepared.size)
        val packets = listOf(6, 8, 8, 4).mapIndexed { index, count ->
            ByteArray(count) { (index * 8 + it).toByte() }.also {
                append(q, it)
                assertSame(prepared, pages(q).single())
            }
        }
        assertNull(q.reserve(identity(), 8))
        assertEquals(CapturePcmRing.Terminal.EXHAUSTED, q.status().terminal)
        packets.forEach { assertArrayEquals(it, consume(q)) }
        assertTrue(q.isDrained())
        assertSame(prepared, pages(q).single())
    }

    @Test fun writerOwnedPrefixAndWrappedPacketsKeepTheirBytes() {
        val q = ring()
        append(q, ByteArray(8) { 1 })
        val fence = q.reserveFence(false)
        append(q, ByteArray(8) { 2 })
        val first = requireNotNull(q.poll())
        append(q, ByteArray(8) { 3 }); append(q, ByteArray(8) { 4 })
        val firstBytes = q.transferToWriter(first)
        append(q, ByteArray(8) { 5 }) // Reuse offset zero while the writer still owns packet one.
        assertArrayEquals(ByteArray(8) { 1 }, firstBytes)
        assertFalse(q.prefixDrained(fence))
        q.completePacket(first)
        assertTrue(q.prefixDrained(fence)); q.completeFence(fence)
        for (value in 2..5) assertArrayEquals(ByteArray(8) { value.toByte() }, consume(q))
        assertTrue(q.isDrained())
    }

    @Test fun nativeReadUsesRemainingWholeFramesAndWriterCanCatchUp() {
        val q = ring()
        repeat(3) { append(q, ByteArray(8) { it.toByte() }) }
        append(q, byteArrayOf(21, 22, 23, 24, 25, 26))
        val tail = requireNotNull(q.reserve(identity(), 8))
        assertEquals(2, tail.requestedBytes)
        assertTrue(q.complete(tail, ByteBuffer.wrap(byteArrayOf(31, 32)), 2, 4, null, 5))
        repeat(3) { assertArrayEquals(ByteArray(8) { it.toByte() }, consume(q)) }
        assertArrayEquals(byteArrayOf(21, 22, 23, 24, 25, 26), consume(q))
        assertArrayEquals(byteArrayOf(31, 32), consume(q))
        assertNull(q.status().terminal)
        assertEquals(8, requireNotNull(q.reserve(identity(), 8)).requestedBytes)
    }

    @Test fun packetStraddlingEndOfRingCopiesExactly() {
        val q = ring()
        append(q, ByteArray(6) { 1 }); append(q, ByteArray(8) { 2 })
        assertArrayEquals(ByteArray(6) { 1 }, consume(q))
        append(q, ByteArray(8) { 3 }); append(q, ByteArray(8) { 4 })
        assertArrayEquals(ByteArray(8) { 2 }, consume(q))
        append(q, byteArrayOf(5, 6, 7, 8, 9, 10, 11, 12))
        assertArrayEquals(ByteArray(8) { 3 }, consume(q))
        assertArrayEquals(ByteArray(8) { 4 }, consume(q))
        assertArrayEquals(byteArrayOf(5, 6, 7, 8, 9, 10, 11, 12), consume(q))
    }

    @Test fun shortNativeReadReturnsUnusedTailWithoutLeavingFalseBackpressure() {
        val q = ring()
        repeat(4) { append(q, byteArrayOf(1, 2), requested = 8) }
        assertEquals(8, q.status().occupiedBytes)
        repeat(3) { append(q, ByteArray(8) { 3 }) }
        assertEquals(32, q.status().occupiedBytes)
        assertNull(q.reserve(identity(), 2))
        assertEquals(CapturePcmRing.Terminal.EXHAUSTED, q.status().terminal)
        repeat(4) { assertArrayEquals(byteArrayOf(1, 2), consume(q)) }
        repeat(3) { assertArrayEquals(ByteArray(8) { 3 }, consume(q)) }
        assertTrue(q.isDrained())
    }

    @Test fun twoHundredForegroundReadsUseActualPayloadBudgetNotTwoHundredSecondSizedSlots() {
        val budget = CapturePcmBudget.forFormat(44_100, 1, 2)
        val q = CapturePcmRing(budget)
        val bytes = ByteArray(704) { 7 }
        repeat(200) { append(q, bytes) }
        assertEquals(140_800, q.status().occupiedBytes)
        assertEquals(529_200L, budget.totalPcmBytes)
        assertNull(q.status().terminal)
        repeat(200) { assertArrayEquals(bytes, consume(q)) }
    }

    @Test fun foregroundToBackgroundCadenceKeepsOneFifoWithoutAllocationOrFormatRestart() {
        val q = CapturePcmRing(CapturePcmBudget.forFormat(44_100, 1, 2))
        append(q, ByteArray(704) { 1 })
        append(q, ByteArray(88_200) { 2 })
        append(q, ByteArray(3528) { 3 })
        assertArrayEquals(ByteArray(704) { 1 }, consume(q))
        assertArrayEquals(ByteArray(88_200) { 2 }, consume(q))
        assertArrayEquals(ByteArray(3528) { 3 }, consume(q))
    }

    @Test fun fullBytePoolStillHasIndependentOrderedControlCapacity() {
        val q = ring()
        repeat(4) { append(q, ByteArray(8) { it.toByte() }) }
        assertNull(q.reserve(identity(), 2))
        val fences = List(66) { q.reserveFence(pauseAdmission = it % 2 == 0) }
        fences.forEach { assertFalse(q.prefixDrained(it)) }
        repeat(4) { consume(q) }
        assertNull(q.poll())
        fences.forEach { fence ->
            assertTrue(q.prefixDrained(fence)); assertFalse(q.fenceMayExecute(fence)); q.completeFence(fence)
        }
        assertFalse(q.status().fence)
        assertTrue(q.isDrained())
    }

    @Test fun fenceIncludesInflightReservationAndSeparatesSubsequentNonpausingPacket() {
        val q = ring()
        val first = requireNotNull(q.reserve(identity(1), 8))
        val fence = q.reserveFence(pauseAdmission = false)
        assertEquals(first.sequence, fence.afterSequence)
        assertFalse(q.prefixDrained(fence))
        assertTrue(q.complete(first, ByteBuffer.wrap(ByteArray(8) { 1 }), 8, 4, 3, 5))
        append(q, ByteArray(8) { 2 })
        assertArrayEquals(ByteArray(8) { 1 }, consume(q))
        assertTrue(q.prefixDrained(fence)); assertTrue(q.fenceMayExecute(fence))
        append(q, ByteArray(8) { 3 })
        q.completeFence(fence)
        assertArrayEquals(ByteArray(8) { 2 }, consume(q))
        assertArrayEquals(ByteArray(8) { 3 }, consume(q))
    }

    @Test fun writerFailureDiscardsLaterPacketsButNeverReusesNativeOrWriterReservationEarly() {
        val q = ring()
        append(q, ByteArray(8) { 1 })
        val writer = requireNotNull(q.poll())
        append(q, ByteArray(8) { 2 })
        val reader = requireNotNull(q.reserve(identity(), 8))
        val fence = q.reserveFence(true)
        q.writerFailed(); q.writerFailed()
        assertEquals(2, q.status().occupiedPackets)
        assertFalse(q.prefixDrained(fence))
        q.completePacket(writer)
        assertFalse(q.prefixDrained(fence))
        assertFalse(q.complete(reader, ByteBuffer.allocate(8), 8, 4, null, 5))
        assertNull(q.poll())
        assertTrue(q.prefixDrained(fence)); assertFalse(q.fenceMayExecute(fence)); q.completeFence(fence)
        assertTrue(q.isDrained())
    }

    @Test fun multipleAcceptedFencesRetainTheirOwnPrefixes() {
        val q = ring()
        val first = append(q, ByteArray(8) { 1 })
        val beforeSecond = q.reserveFence(false)
        val second = append(q, ByteArray(8) { 2 })
        val beforeThird = q.reserveFence(false)
        append(q, ByteArray(8) { 3 })
        assertEquals(first.sequence, beforeSecond.afterSequence)
        assertEquals(second.sequence, beforeThird.afterSequence)
        assertFalse(q.prefixDrained(beforeSecond))
        assertFalse(q.prefixDrained(beforeThird))
        assertArrayEquals(ByteArray(8) { 1 }, consume(q))
        assertTrue(q.prefixDrained(beforeSecond))
        assertFalse(q.prefixDrained(beforeThird))
        q.completeFence(beforeSecond)
        assertArrayEquals(ByteArray(8) { 2 }, consume(q))
        assertTrue(q.prefixDrained(beforeThird))
        q.completeFence(beforeThird)
        assertArrayEquals(ByteArray(8) { 3 }, consume(q))
    }

    @Test fun pausingFenceBlocksNewAdmissionUntilEveryPausingOwnerCompletes() {
        val q = ring()
        val native = requireNotNull(q.reserve(identity(), 8))
        val first = q.reserveFence(true)
        val second = q.reserveFence(true)
        val nonpausing = q.reserveFence(false)
        assertNull(q.reserve(identity(), 8))
        assertTrue(q.complete(native, ByteBuffer.allocate(8), 8, 4, null, 5))
        consume(q)
        assertTrue(q.prefixDrained(first)); assertTrue(q.prefixDrained(second))
        q.completeFence(first)
        assertNull(q.reserve(identity(), 8))
        q.completeFence(second)
        val next = requireNotNull(q.reserve(identity(), 8))
        assertTrue(q.prefixDrained(nonpausing))
        q.completeFence(nonpausing)
        assertTrue(q.complete(next, ByteBuffer.allocate(8), 8, 4, null, 5))
        consume(q)
        assertFalse(q.status().fence)
    }

    @Test fun zeroNativeAcknowledgementResolvesAcceptedPrefixWithoutInventingPacket() {
        val q = ring()
        val native = requireNotNull(q.reserve(identity(), 8))
        val fence = q.reserveFence(true)
        assertFalse(q.prefixDrained(fence))
        assertFalse(q.complete(native, ByteBuffer.allocate(0), 0, 4, null, 5))
        assertTrue(q.prefixDrained(fence))
        assertNull(q.poll())
        q.completeFence(fence)
        assertNotNull(q.reserve(identity(), 8))
    }

    @Test fun returnedPcmResetsEmptyReadStreakAndRemainsDrainableAfterFailure() {
        val q = ring()
        val empty = ByteBuffer.allocate(0)
        fun emptyRead() = q.complete(requireNotNull(q.reserve(identity(), 8)), empty, 0, 4, null, 5)
        repeat(CapturePcmRing.MAX_CONSECUTIVE_EMPTY_READS - 1) { assertFalse(emptyRead()) }
        val quietPcm = byteArrayOf(0, 0)
        append(q, quietPcm)
        repeat(CapturePcmRing.MAX_CONSECUTIVE_EMPTY_READS - 1) { assertFalse(emptyRead()) }
        val last = requireNotNull(q.reserve(identity(), 8))
        try {
            q.complete(last, empty, 0, 4, null, 5)
            fail("A permanently empty blocking input stayed active")
        } catch (expected: java.io.IOException) {
            assertTrue(expected.message.orEmpty().contains("consecutive blocking reads"))
        }
        assertEquals(CapturePcmRing.Terminal.INPUT_FAILURE, q.status().terminal)
        assertFalse(q.complete(last, empty, 0, 4, null, 5))
        assertNull(q.reserve(identity(), 8))
        assertArrayEquals(quietPcm, consume(q))
        assertTrue(q.isDrained())
    }

    @Test fun terminalBoundaryOwnsFinalEmptyRead() {
        for (preserve in listOf(false, true)) {
            val q = ring()
            val empty = ByteBuffer.allocate(0)
            repeat(CapturePcmRing.MAX_CONSECUTIVE_EMPTY_READS - 1) {
                q.complete(requireNotNull(q.reserve(identity(), 8)), empty, 0, 4, null, 5)
            }
            val last = requireNotNull(q.reserve(identity(), 8))
            q.stop(preserve)
            assertFalse(q.complete(last, empty, 0, 4, null, 5))
            assertEquals(if (preserve) CapturePcmRing.Terminal.TEARDOWN else CapturePcmRing.Terminal.STOP,
                q.status().terminal)
        }
    }

    @Test fun releasedPauseKeepsControlFenceWhileNewPcmArrives() {
        val q = ring()
        append(q, byteArrayOf(1, 2))
        val control = q.reserveFence(true)
        assertArrayEquals(byteArrayOf(1, 2), consume(q))
        q.releaseFencePause(control)
        q.releaseFencePause(control)
        assertTrue(q.status().fence)
        append(q, byteArrayOf(3, 4))
        assertTrue(q.prefixDrained(control))
        q.completeFence(control)
        assertArrayEquals(byteArrayOf(3, 4), consume(q))
        assertFalse(q.status().fence)
    }

    @Test fun deferredPauseKeepsReadsFlowingUntilOriginalWriterPrefixDrains() {
        val q = ring()
        append(q, byteArrayOf(1, 2))
        val writer = requireNotNull(q.poll())
        q.transferToWriter(writer)
        val settings = q.reserveFence(true, deferPauseUntilPrefixDrained = true)
        append(q, byteArrayOf(3, 4))
        val native = requireNotNull(q.reserve(identity(), 8))
        assertFalse(q.prepareFenceForExecution(settings))
        assertNull(q.status().terminal)
        q.completePacket(writer)

        assertFalse(q.prepareFenceForExecution(settings))
        assertEquals(native.sequence, settings.afterSequence)
        assertNull(q.reserve(identity(), 8))
        assertArrayEquals(byteArrayOf(3, 4), consume(q))
        assertFalse(q.prepareFenceForExecution(settings))
        assertTrue(q.complete(native, ByteBuffer.wrap(byteArrayOf(5, 6)), 2, 4, null, 5))
        assertArrayEquals(byteArrayOf(5, 6), consume(q))
        assertTrue(q.prepareFenceForExecution(settings))
        q.releaseFencePause(settings)
        append(q, byteArrayOf(7, 8))
        assertTrue(q.prepareFenceForExecution(settings)) // Must never reactivate the released pause.
        val resumed = requireNotNull(q.reserve(identity(), 2))
        q.completeFence(settings)
        assertTrue(q.complete(resumed, ByteBuffer.wrap(byteArrayOf(9, 10)), 2, 4, null, 5))
        assertArrayEquals(byteArrayOf(7, 8), consume(q))
        assertArrayEquals(byteArrayOf(9, 10), consume(q))
        assertTrue(q.isDrained())
    }

    @Test fun laterSnapshotFreezesDeferredSettingsBeforeSamplingItsOwnPrefix() {
        val q = ring()
        append(q, byteArrayOf(1, 2))
        val settings = q.reserveFence(true, deferPauseUntilPrefixDrained = true)
        val native = requireNotNull(q.reserve(identity(), 8))
        val snapshot = q.reserveFence(false)
        assertEquals(native.sequence, settings.afterSequence)
        assertEquals(settings.afterSequence, snapshot.afterSequence)
        assertNull(q.reserve(identity(), 2))
        assertTrue(q.complete(native, ByteBuffer.wrap(byteArrayOf(3, 4)), 2, 4, null, 5))
        assertArrayEquals(byteArrayOf(1, 2), consume(q))
        assertFalse(q.prepareFenceForExecution(settings))
        assertArrayEquals(byteArrayOf(3, 4), consume(q))
        assertTrue(q.prepareFenceForExecution(settings))
        q.releaseFencePause(settings)
        append(q, byteArrayOf(5, 6))
        q.completeFence(settings)
        assertTrue(q.prepareFenceForExecution(snapshot))
        assertNull(q.poll(snapshot.afterSequence)) // The snapshot cannot consume post-boundary PCM.
        q.completeFence(snapshot)
        assertArrayEquals(byteArrayOf(5, 6), consume(q))
    }

    @Test fun overlappingDeferredSettingsAndMandatoryPauseKeepIndependentOwnership() {
        val q = ring()
        val first = q.reserveFence(true, deferPauseUntilPrefixDrained = true)
        val second = q.reserveFence(true, deferPauseUntilPrefixDrained = true)
        assertNull(q.reserve(identity(), 2)) // Second admission activated first.
        assertTrue(q.prepareFenceForExecution(first))
        q.releaseFencePause(first)
        append(q, byteArrayOf(1, 2))
        val mandatory = q.reserveFence(true) // Freezes second before taking its own prefix.
        q.completeFence(first)
        assertNull(q.reserve(identity(), 2))
        assertArrayEquals(byteArrayOf(1, 2), consume(q))
        assertTrue(q.prepareFenceForExecution(second))
        q.releaseFencePause(second)
        q.completeFence(second)
        assertNull(q.reserve(identity(), 2)) // Never release the mandatory owner's pause.
        q.stop(false)
        q.completeFence(mandatory)
        assertNull(q.reserve(identity(), 2))
        assertEquals(CapturePcmRing.Terminal.STOP, q.status().terminal)
    }

    @Test fun stopCanUnblockNativeReadIncludedByLaterAdmission() {
        val q = ring()
        append(q, byteArrayOf(1, 2))
        val settings = q.reserveFence(true, deferPauseUntilPrefixDrained = true)
        val native = requireNotNull(q.reserve(identity(), 8))
        val stop = q.reserveStopFence(onlyIfReading = false)
        assertEquals(native.sequence, settings.afterSequence)
        assertFalse(q.stopCanUnblockFence(stop, settings))
        assertArrayEquals(byteArrayOf(1, 2), consume(q))
        assertTrue(q.stopCanUnblockFence(stop, settings))
        q.stop(false)
        assertTrue(q.beginForcedStopRelease())
        assertFalse(q.complete(native, ByteBuffer.allocate(8), 8, 4, null, 5))
        assertFalse(q.prepareFenceForExecution(settings))
        q.finishForcedStopRelease()
        assertTrue(q.prepareFenceForExecution(settings))
        assertFalse(q.fenceMayExecute(settings))
        q.completeFence(stop)
        q.completeFence(settings)
        assertTrue(q.isDrained())
    }

    @Test fun retiringUnactivatedDeferredFenceDoesNotPauseReplacementWork() {
        val q = ring()
        val settings = q.reserveFence(true, deferPauseUntilPrefixDrained = true)
        q.completeFence(settings)
        val snapshot = q.reserveFence(false)
        append(q, byteArrayOf(1, 2))
        assertTrue(q.prepareFenceForExecution(snapshot))
        q.completeFence(snapshot)
        assertArrayEquals(byteArrayOf(1, 2), consume(q))
        assertFalse(q.status().fence)
    }

    @Test fun earlyPauseReleaseNeverReleasesAnotherControlOrTerminalBoundary() {
        for (terminal in listOf(false, true)) {
            val q = ring()
            val first = q.reserveFence(true)
            val second = q.reserveFence(true)
            q.releaseFencePause(first)
            q.completeFence(first)
            assertNull(q.reserve(identity(), 2))
            if (terminal) q.stop(false)
            q.releaseFencePause(second)
            q.completeFence(second)
            if (terminal) assertNull(q.reserve(identity(), 2)) else assertNotNull(q.reserve(identity(), 2))
        }
    }

    @Test fun earlyPauseReleaseRequiresDrainedNativePrefix() {
        val q = ring()
        requireNotNull(q.reserve(identity(), 2))
        val fence = q.reserveFence(true)
        try { q.releaseFencePause(fence); fail() } catch (_: IllegalStateException) { }
        assertTrue(q.status().reading)
    }

    @Test fun shortReadDescriptorExhaustionIsExplicitEvenWithFreePcmBytes() {
        val q = CapturePcmRing(CapturePcmBudget(2, 8, 32, 2))
        append(q, byteArrayOf(1, 2), requested = 8)
        append(q, byteArrayOf(3, 4), requested = 8)
        assertEquals(4, q.status().occupiedBytes)
        assertNull(q.reserve(identity(), 2))
        assertEquals(CapturePcmRing.Terminal.EXHAUSTED, q.status().terminal)
        assertArrayEquals(byteArrayOf(1, 2), consume(q))
        assertArrayEquals(byteArrayOf(3, 4), consume(q))
        assertTrue(q.isDrained())
    }

    @Test fun stopAndGenericTeardownHaveDifferentInflightDisposition() {
        for (preserve in listOf(false, true)) {
            val q = ring()
            val reader = requireNotNull(q.reserve(identity(), 8))
            q.stop(preserve)
            assertEquals(preserve, q.complete(reader, ByteBuffer.allocate(8), 8, 4, null, 5))
            if (preserve) consume(q)
            assertTrue(q.isDrained())
        }
    }

    @Test fun invalidReturnRetainsLeaseUntilExplicitZeroAcknowledgement() {
        val q = ring(); val reader = requireNotNull(q.reserve(identity(), 8))
        try { q.complete(reader, ByteBuffer.allocate(8), 7, 0, null, 0); fail() }
        catch (_: IllegalArgumentException) { }
        assertTrue(q.status().reading)
        q.inputFailed()
        assertFalse(q.complete(reader, ByteBuffer.allocate(0), 0, 0, null, 0))
        assertTrue(q.isDrained())
    }

    @Test fun supportedFormatsFitExplicitPcmAndDescriptorCeilings() {
        val rates = listOf(96_000, 88_200, 64_000, 48_000, 44_100, 32_000, 24_000, 22_050,
            16_000, 12_000, 11_025, 8_000, 7_350)
        for (rate in rates) for (channels in 1..2) for (sample in listOf(1, 2, 4)) {
            val b = CapturePcmBudget.forFormat(rate, channels, sample)
            assertTrue(b.totalPcmBytes <= 4_608_000)
            assertTrue(b.packetCount <= 509)
            assertEquals(0, b.ringBytes % (channels * sample))
        }
        assertEquals(4_608_000L, CapturePcmBudget.forFormat(96_000, 2, 4).totalPcmBytes)
    }

    @Test fun malformedBudgetCannotOverflowIntoSmallOrNegativeAllocation() {
        try { CapturePcmBudget(2, 1_073_741_824, Int.MIN_VALUE, 3); fail() }
        catch (_: IllegalArgumentException) { }
        try { CapturePcmBudget.forFormat(Int.MAX_VALUE, 2, 4); fail() }
        catch (_: IllegalArgumentException) { }
    }
}
