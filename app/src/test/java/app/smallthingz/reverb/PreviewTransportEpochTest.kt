package app.smallthingz.reverb

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class PreviewTransportEpochTest {
    private fun CountDownLatch.reached() = assertTrue(await(5, TimeUnit.SECONDS))

    @Test fun coalescedResetJoinsOldWriteBeforeFlushAndRejectsOldPlayAfterReprime() {
        val owner = PreviewTrackQuietOwner(PreviewQuietCoordinator())
        val events = CopyOnWriteArrayList<String>()
        val entered = CountDownLatch(1)
        val returnWrite = CountDownLatch(1)
        val paused = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(3)
        val cleanup = PreviewFixtureCleanup()
        try {
            val writing = workers.submit<Int?> {
                owner.write(0L) {
                    entered.countDown()
                    returnWrite.reached()
                    events += "write-return"
                    32
                }
            }
            entered.reached()
            assertTrue(owner.revokeTransport(1L))
            val reset = workers.submit<Boolean> {
                owner.resetTransport({ events += "pause"; paused.countDown() }, { events += "flush" })
            }
            paused.reached()
            for (epoch in 2L..40L) assertFalse(owner.revokeTransport(epoch))
            assertFalse(owner.transportReady(0L))
            assertFalse(owner.transportReady(40L))
            assertEquals(listOf("pause"), events.toList())
            assertFalse(reset.isDone)
            val stalePlay = workers.submit<Boolean> { owner.play(0L) { fail("Old epoch replayed") } }
            returnWrite.countDown()
            assertEquals(32, writing.get(5, TimeUnit.SECONDS))
            assertTrue(reset.get(5, TimeUnit.SECONDS))
            assertFalse(stalePlay.get(5, TimeUnit.SECONDS))
            assertEquals(listOf("pause", "write-return", "flush"), events.toList())
            assertEquals(0L, owner.acceptedWriteBytes)
            assertNull(owner.write(0L) { fail("Old tail wrote after reset"); 4 })
            assertTrue(owner.transportReady(40L))
            assertEquals(8, owner.write(40L) { 8 })
            assertTrue(owner.play(40L) { events += "new-play" })
            assertEquals(8L, owner.acceptedWriteBytes)
            assertTrue("A later contraction needs a fresh reset dispatch", owner.revokeTransport(41L))
            assertFalse(owner.play(40L) { fail("Superseded epoch replayed") })
            assertTrue(owner.resetTransport({}, {}))
            assertTrue(owner.transportReady(41L))
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            returnWrite.countDown()
            if (cleanup.stopWorkers(listOf("transport-test" to workers))) {
                cleanup.attempt { owner.release({}, {}, {}, { throw it }) }
            }
        }
        cleanup.throwIfFailed()
    }

    @Test fun terminalRetirementDuringResetJoinCannotBeClearedByResetCompletion() {
        val registry = PreviewQuietCoordinator()
        val owner = PreviewTrackQuietOwner(registry)
        val entered = CountDownLatch(1)
        val returnWrite = CountDownLatch(1)
        val paused = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        val cleanup = PreviewFixtureCleanup()
        var releases = 0
        try {
            val writing = workers.submit<Int?> {
                owner.write { entered.countDown(); returnWrite.reached(); 32 }
            }
            entered.reached()
            assertTrue(owner.revokeTransport(1L))
            val reset = workers.submit<Boolean> {
                owner.resetTransport({ paused.countDown() }, { fail("Terminal cleanup owns the final flush") })
            }
            paused.reached()
            owner.retire()
            assertFalse(owner.revokeTransport(2L))
            returnWrite.countDown()
            assertEquals(32, writing.get(5, TimeUnit.SECONDS))
            assertFalse(reset.get(5, TimeUnit.SECONDS))
            assertTrue(owner.isRetired)
            assertFalse(owner.transportReady(1L))
            assertFalse(owner.play(1L) { fail("Terminal owner rearmed") })
            assertNull(owner.write(1L) { fail("Terminal owner wrote"); 4 })
            assertEquals("Reset cannot satisfy the terminal quiet ticket", 1, registry.retiringCount())
            assertTrue(owner.release({}, {}, { releases++ }, { throw it }))
            assertFalse(owner.release({}, {}, { releases++ }, { throw it }))
            assertEquals(1, releases)
            assertEquals(0, registry.retiringCount())
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            returnWrite.countDown()
            if (cleanup.stopWorkers(listOf("transport-test" to workers))) {
                cleanup.attempt { owner.release({}, {}, { releases++ }, { throw it }) }
            }
        }
        cleanup.throwIfFailed()
    }

    @Test fun retirementDuringNativeFlushCannotPublishAReusableEpoch() {
        val owner = PreviewTrackQuietOwner(PreviewQuietCoordinator())
        val flushing = CountDownLatch(1)
        val returnFlush = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val cleanup = PreviewFixtureCleanup()
        try {
            assertTrue(owner.revokeTransport(1L))
            val reset = worker.submit<Boolean> {
                owner.resetTransport({}, { flushing.countDown(); returnFlush.reached() })
            }
            flushing.reached()
            owner.retire()
            returnFlush.countDown()
            assertFalse(reset.get(5, TimeUnit.SECONDS))
            assertFalse(owner.transportReady(1L))
            assertFalse(owner.play(1L) { fail("Flush resurrected terminal ownership") })
        } catch (error: Throwable) {
            cleanup.record(error)
        } finally {
            returnFlush.countDown()
            if (cleanup.stopWorkers(listOf("transport-test" to worker))) {
                cleanup.attempt { owner.release({}, {}, {}, { throw it }) }
            }
        }
        cleanup.throwIfFailed()
    }

    @Test fun resetFailureDoesNotAdmitNewEpochAndTerminalCleanupStillOwnsRelease() {
        for (failPause in listOf(true, false)) {
            val owner = PreviewTrackQuietOwner(PreviewQuietCoordinator())
            val expected = IllegalStateException("native reset failed")
            try {
                assertTrue(owner.revokeTransport(1L))
                assertSame(expected, assertThrows(IllegalStateException::class.java) {
                    owner.resetTransport({ if (failPause) throw expected }, { throw expected })
                })
                assertFalse(owner.transportReady(1L))
                assertFalse(owner.play(1L) { fail("Failed reset played") })
                assertNull(owner.write(1L) { fail("Failed reset accepted PCM"); 4 })
                // The controller's failure path retires and dispatches terminal cleanup.
                owner.retire()
                var releases = 0
                assertTrue(owner.release({}, {}, { releases++ }, { throw it }))
                assertEquals(1, releases)
                assertFalse(owner.resetTransport({ fail("Retired owner paused again") }, {}))
            } finally {
                owner.release({}, {}, {}, { throw it })
            }
        }
    }
}
