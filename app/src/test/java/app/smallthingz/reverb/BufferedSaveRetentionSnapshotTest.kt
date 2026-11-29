package app.smallthingz.reverb

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferedSaveRetentionSnapshotTest {
    private val ownedWorkers = mutableListOf<Thread>()
    private val workerFailures = mutableMapOf<Thread, AtomicReference<Throwable>>()
    private val workerResults = mutableMapOf<Thread, Future<*>>()
    private val ownedLeases = mutableListOf<PersistentAudioChunkStore.RangeLease>()

    @Test
    fun failedSelectionPreservesExistingLeaseAndReleasesMonitorForNextReader() = withStore { store, pcm ->
        val existing = requireNotNull(store.acquireRange(0.0, 1.0)).also(ownedLeases::add)
        val failure = IOException("selection failed before acquisition")
        assertSame(failure, assertThrows(IOException::class.java) {
            store.acquireRangeFromCurrentDuration { duration ->
                assertEquals(17.0, duration, 0.0)
                throw failure
            }
        })
        assertEquals("Selection must neither consume nor add an owner", 1, activeLeases(store))
        assertArrayEquals(pcm.copyOfRange(0, RATE * FRAME_BYTES), readPcm(existing))

        // Another thread, not a reentrant read by the throwing selector, must make progress.
        val retry = FutureTask {
            requireNotNull(store.acquireRangeFromCurrentDuration { end -> store.acquireRange(end - 5.0, end) })
                .use(::readPcm)
        }
        val reader = Thread(retry, "selection-failure-retry").apply { isDaemon = true }
        ownedWorkers += reader
        workerResults[reader] = retry
        reader.start()
        assertArrayEquals(pcm.copyOfRange(12 * RATE * FRAME_BYTES, pcm.size),
            retry.get(10, TimeUnit.SECONDS))
        reader.join(10_000)
        assertFalse("Retry reader must terminate", reader.isAlive)
        assertEquals(1, activeLeases(store))
        existing.close()
        assertEquals(0, activeLeases(store))
        assertTrue("Failed selection must not leave a pin blocking retention", store.performRetentionMaintenanceStep().progressed)
        assertEquals(16.0, store.durationSeconds(), 0.0)
    }

    @Test
    fun emptySelectionDoesNotAcquireOrConsumeAnExistingLease() = withStore { store, pcm ->
        requireNotNull(store.acquireRange(12.0, 17.0)).use { existing ->
            assertEquals(null, store.acquireRangeFromCurrentDuration { end -> store.acquireRange(end, end) })
            assertEquals(1, activeLeases(store))
            assertArrayEquals(pcm.copyOfRange(12 * RATE * FRAME_BYTES, pcm.size), readPcm(existing))
        }
        assertEquals(0, activeLeases(store))
    }

    @Test
    fun selectedRangeKeepsNewestFiveSecondsAcrossConcurrentRetention() = withStore { store, pcm ->
        raceRetention(store, atomicSelection = true).use { lease ->
            val actual = readPcm(lease)
            assertEquals("Quick Save must retain all five seconds", 5 * RATE * FRAME_BYTES, actual.size)
            assertEquals(5.0, lease.durationSeconds, 0.0)
            assertArrayEquals(pcm.copyOfRange(12 * RATE * FRAME_BYTES, pcm.size), actual)
        }
    }

    @Test
    fun oldSplitAcquisitionDeterministicallyLosesExactlyOneRetainedSecond() = withStore { store, pcm ->
        raceRetention(store, atomicSelection = false).use { lease ->
            val actual = readPcm(lease)
            assertEquals(4 * RATE * FRAME_BYTES, actual.size)
            assertEquals(4.0, lease.durationSeconds, 0.0)
            assertArrayEquals(pcm.copyOfRange(13 * RATE * FRAME_BYTES, pcm.size), actual)
        }
        // The omitted second was never evicted: all five requested seconds are still readable.
        requireNotNull(store.acquireRange(11.0, 16.0)).use { lease ->
            assertArrayEquals(pcm.copyOfRange(12 * RATE * FRAME_BYTES, pcm.size), readPcm(lease))
        }
    }

    private fun raceRetention(
        store: PersistentAudioChunkStore,
        atomicSelection: Boolean,
    ): PersistentAudioChunkStore.RangeLease {
        val entered = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val step = AtomicReference<PersistentAudioChunkStore.RetentionMaintenanceStep>()
        val failure = AtomicReference<Throwable>()
        val worker = Thread({
            entered.countDown()
            try {
                // The same store operation run by ReverbService's retention executor.
                step.set(store.performRetentionMaintenanceStep())
            } catch (error: Throwable) {
                failure.set(error)
            } finally {
                finished.countDown()
            }
        }, "snapshot-retention-regression").apply { isDaemon = true }
        ownedWorkers += worker
        workerFailures[worker] = failure
        val selectAndAcquire: (Double) -> PersistentAudioChunkStore.RangeLease? = { duration ->
            assertEquals(17.0, duration, 0.0)
            val (start, end) = quickSaveRange(duration, 5)
            worker.start()
            assertTrue("Retention worker did not start", entered.await(10, TimeUnit.SECONDS))
            if (Thread.holdsLock(store)) {
                // The entered barrier plus this owned monitor prevents maintenance from
                // completing before acquisition; no scheduler-state polling is needed.
                assertEquals(1L, finished.count)
            } else {
                // Force the exact old interleaving, rather than relying on scheduler timing.
                assertTrue("Retention did not finish", finished.await(10, TimeUnit.SECONDS))
            }
            store.acquireRange(start, end)
        }
        val lease = if (atomicSelection) store.acquireRangeFromCurrentDuration(selectAndAcquire)
            else selectAndAcquire(store.durationSeconds())
        lease?.let(ownedLeases::add)
        assertTrue("Retention did not finish after acquisition", finished.await(10, TimeUnit.SECONDS))
        worker.join(10_000)
        assertFalse("Retention worker must terminate", worker.isAlive)
        failure.getAndSet(null)?.let { throw AssertionError("Retention worker failed", it) }
        assertTrue(requireNotNull(step.get()).progressed)
        assertFalse(requireNotNull(step.get()).needsMore)
        assertEquals(16.0, store.durationSeconds(), 0.0)
        return requireNotNull(lease)
    }

    private fun readPcm(lease: PersistentAudioChunkStore.RangeLease): ByteArray {
        val output = ByteArrayOutputStream()
        val result = lease.readNormalized(RATE, 2, PcmSampleFormat.PCM_16) { bytes, offset, count ->
            output.write(bytes, offset, count)
            count
        }
        assertEquals(output.size().toLong(), result.sampleBytes)
        return output.toByteArray()
    }

    private fun activeLeases(store: PersistentAudioChunkStore): Int = synchronized(store) {
        PersistentAudioChunkStore::class.java.getDeclaredField("activeRangeLeases")
            .apply { isAccessible = true }.getInt(store)
    }

    private fun withStore(test: (PersistentAudioChunkStore, ByteArray) -> Unit) {
        val root = Files.createTempDirectory("buffered-save-retention-").toFile()
        val store = PersistentAudioChunkStore(root)
        var failure: Throwable? = null
        var interrupted = false
        fun cleanup(block: () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (error is InterruptedException) interrupted = true
                val reported = if (error is ExecutionException) error.cause ?: error else error
                val primary = failure
                if (primary == null) failure = error
                else if (generateSequence(primary) { it.cause }.none { it === reported }) {
                    primary.addSuppressed(error)
                }
            }
        }
        try {
            store.configure(RetentionMode.TIME, 16L, RATE, 2, PcmSampleFormat.PCM_16,
                deferRetentionCleanup = true)
            // The stereo PCM16 pair is a unique 32-bit identity for every source frame.
            val pcm = ByteBuffer.allocate(17 * RATE * FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
                repeat(17 * RATE) { putInt((it * 0x045d9f3b) xor 0x5a1234ef) }
            }.array()
            assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
            assertEquals(17, requireNotNull(store.peekSnapshot()).chunkCount)
            test(store, pcm)
        } catch (error: Throwable) {
            failure = error
            if (error is InterruptedException) interrupted = true
        } finally {
            interrupted = Thread.interrupted() || interrupted
            ownedWorkers.forEach { worker ->
                cleanup { worker.join(8_000) }
                if (worker.isAlive) {
                    cleanup { throw AssertionError("${worker.name} exceeded its graceful join") }
                    cleanup { worker.interrupt() }
                    cleanup { worker.join(8_000) }
                }
                cleanup { check(!worker.isAlive) { "${worker.name} survived interrupt/drain; preserving $root" } }
                if (!worker.isAlive) {
                    // Consume late failures only after the worker can no longer publish.
                    cleanup { workerFailures.remove(worker)?.getAndSet(null)?.let { throw it } }
                    cleanup { workerResults.remove(worker)?.get(0, TimeUnit.SECONDS) }
                }
            }
            // Never enter a lease/store monitor while an unjoined worker can own it.
            // A failed drain is a failed test, with its filesystem evidence preserved.
            if (ownedWorkers.none { it.isAlive }) {
                ownedLeases.forEach { lease -> cleanup { lease.close() } }
                cleanup { assertEquals("Every test lease must have a terminal owner", 0, activeLeases(store)) }
                cleanup { store.close() }
                if (failure == null) cleanup { check(root.deleteRecursively()) }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
        failure?.let { throw it }
    }

    private companion object {
        const val RATE = 8_000
        const val FRAME_BYTES = 4
    }
}
