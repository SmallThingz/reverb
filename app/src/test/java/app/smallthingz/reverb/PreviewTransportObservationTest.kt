package app.smallthingz.reverb

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PreviewTransportObservationTest {
    @Test fun reusedPhysicalOwnerReportsNewCounterEpochAfterCoalescedReset() {
        val owner = PreviewTrackQuietOwner(PreviewQuietCoordinator())
        val identity = owner.observationIdentity
        try {
            assertEquals(16, owner.write { 16 })
            assertEquals(0L to 16L, owner.observeTransport { it to owner.acceptedWriteBytes })
            assertTrue(owner.revokeTransport(1L))
            assertFalse(owner.revokeTransport(2L))
            assertNull(owner.observeTransport { fail("Pending reset exposed old counters"); it })
            assertTrue(owner.resetTransport({}, {}))
            assertEquals(2L to 0L, owner.observeTransport { it to owner.acceptedWriteBytes })
            assertEquals(8, owner.write(2L) { 8 })
            assertEquals(2L to 8L, owner.observeTransport { it to owner.acceptedWriteBytes })
            assertSame(identity, owner.observationIdentity)
        } finally {
            owner.release({}, {}, {}, { throw it })
        }
    }

    @Test fun revocationDuringNativeReadDiscardsSampleWithoutBlockingRevocation() {
        val owner = PreviewTrackQuietOwner(PreviewQuietCoordinator())
        val enteredRead = CountDownLatch(1)
        val returnRead = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        val cleanup = PreviewFixtureCleanup()
        try {
            val sample = workers.submit<Pair<Long, Long>?> {
                owner.observeTransport { epoch ->
                    enteredRead.countDown()
                    check(returnRead.await(5, TimeUnit.SECONDS))
                    epoch to owner.acceptedWriteBytes
                }
            }
            assertTrue(enteredRead.await(5, TimeUnit.SECONDS))
            val revoked = workers.submit<Boolean> { owner.revokeTransport(1L) }
            assertTrue("UI revocation must not wait for a native observation", revoked.get(5, TimeUnit.SECONDS))
            returnRead.countDown()
            assertNull("Old native counters escaped under a revoked epoch", sample.get(5, TimeUnit.SECONDS))
            assertTrue(owner.resetTransport({}, {}))
            assertEquals(1L, owner.observeTransport { it })
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            returnRead.countDown()
            if (cleanup.stopWorkers(listOf("transport-observation" to workers))) {
                cleanup.attempt { owner.release({}, {}, {}, { throw it }) }
            }
        }
        cleanup.throwIfFailed()
    }

    @Test fun failedResetAndTerminalRetirementNeverExposeReadySamples() {
        val owner = PreviewTrackQuietOwner(PreviewQuietCoordinator())
        val failure = IllegalStateException("flush failed")
        try {
            assertTrue(owner.revokeTransport(1L))
            assertSame(failure, assertThrows(IllegalStateException::class.java) {
                owner.resetTransport({}, { throw failure })
            })
            assertNull(owner.observeTransport { fail("Failed reset exposed counters"); it })
            owner.retire()
            assertNull(owner.observeTransport { fail("Retired owner read native state"); it })
        } finally {
            owner.release({}, {}, {}, { throw it })
        }
    }
}
