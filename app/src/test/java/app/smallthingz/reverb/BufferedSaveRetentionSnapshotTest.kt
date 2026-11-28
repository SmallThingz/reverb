package app.smallthingz.reverb

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferedSaveRetentionSnapshotTest {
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
        var lease: PersistentAudioChunkStore.RangeLease? = null
        try {
            val selectAndAcquire: (Double) -> PersistentAudioChunkStore.RangeLease? = { duration ->
                assertEquals(17.0, duration, 0.0)
                val (start, end) = quickSaveRange(duration, 5)
                worker.start()
                assertTrue("Retention worker did not start", entered.await(10, TimeUnit.SECONDS))
                if (Thread.holdsLock(store)) {
                    // Atomic selection must let this caller finish before maintenance can enter.
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while (worker.state != Thread.State.BLOCKED && finished.count != 0L &&
                        System.nanoTime() < deadline) {
                        Thread.yield()
                    }
                    assertEquals("Maintenance must contend for the store monitor", Thread.State.BLOCKED, worker.state)
                } else {
                    // Force the exact old interleaving, rather than relying on scheduler timing.
                    assertTrue("Retention did not finish", finished.await(10, TimeUnit.SECONDS))
                }
                store.acquireRange(start, end)
            }
            lease = if (atomicSelection) store.acquireRangeFromCurrentDuration(selectAndAcquire)
                else selectAndAcquire(store.durationSeconds())
            assertTrue("Retention did not finish after acquisition", finished.await(10, TimeUnit.SECONDS))
            failure.get()?.let { throw AssertionError("Retention worker failed", it) }
            assertTrue(requireNotNull(step.get()).progressed)
            assertFalse(requireNotNull(step.get()).needsMore)
            assertEquals(16.0, store.durationSeconds(), 0.0)
            return requireNotNull(lease)
        } catch (error: Throwable) {
            try { lease?.close() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        } finally {
            worker.join(10_000)
            assertFalse("Retention worker must terminate", worker.isAlive)
        }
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

    private fun withStore(test: (PersistentAudioChunkStore, ByteArray) -> Unit) {
        val root = Files.createTempDirectory("buffered-save-retention-").toFile()
        try {
            PersistentAudioChunkStore(root).use { store ->
                store.configure(RetentionMode.TIME, 16L, RATE, 2, PcmSampleFormat.PCM_16,
                    deferRetentionCleanup = true)
                // The stereo PCM16 pair is a unique 32-bit identity for every source frame.
                val pcm = ByteBuffer.allocate(17 * RATE * FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN).apply {
                    repeat(17 * RATE) { putInt((it * 0x045d9f3b) xor 0x5a1234ef) }
                }.array()
                assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
                assertEquals(17, requireNotNull(store.peekSnapshot()).chunkCount)
                test(store, pcm)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private companion object {
        const val RATE = 8_000
        const val FRAME_BYTES = 4
    }
}
