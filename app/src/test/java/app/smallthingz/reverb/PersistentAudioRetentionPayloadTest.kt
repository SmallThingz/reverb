package app.smallthingz.reverb

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class PersistentAudioRetentionPayloadTest {
    private fun retainedScratchBytes(store: PersistentAudioChunkStore): Int {
        val field = store.javaClass.getDeclaredField("retentionReadBuffer")
        field.isAccessible = true
        return (field.get(store) as ByteArray?)?.size ?: 0
    }

    @Test
    fun sustainedLoopRotationBoundsPayloadVerificationAllocations() {
        val bean = ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java)
        assumeTrue(bean?.isThreadAllocatedMemoryEnabled == true)
        val allocations = checkNotNull(bean)
        val root = Files.createTempDirectory("retention-allocation-").toFile()
        try {
            PersistentAudioChunkStore(root).use { store ->
                val packet = ByteArray(1024) { it.toByte() }
                val limit = 16L * packet.size
                store.configure(RetentionMode.SIZE, limit, 8_000, 1)
                store.peekSnapshot()
                assertEquals(0, retainedScratchBytes(store))
                repeat(32) { assertEquals(packet.size, store.append(packet, 0, packet.size)) }
                assertEquals(packet.size, retainedScratchBytes(store))
                val rotations = 32
                val before = allocations.currentThreadAllocatedBytes
                repeat(rotations) {
                    assertEquals(packet.size, store.append(packet, 0, packet.size))
                    assertEquals(limit, requireNotNull(store.peekSnapshot()).filledBytes)
                }
                val allocated = allocations.currentThreadAllocatedBytes - before
                // Three fresh 64 KiB payload buffers per retirement alone exceed this budget.
                assertTrue("Allocated $allocated bytes across $rotations rotations",
                    allocated in 0L until rotations * 192L * 1024)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rotationAndPartialTrimPreserveLeasedAndRetainedPcm() {
        val root = Files.createTempDirectory("retention-payload-").toFile()
        try {
            // Each whole-chunk read ends with a short block after the first 64 KiB.
            val chunkBytes = 64 * 1024 + 6
            val limit = 16 * chunkBytes
            val pcm = ByteArray(18 * chunkBytes) { (it * 31 + it / 257).toByte() }
            PersistentAudioChunkStore(root).use { store ->
                store.configure(RetentionMode.SIZE, limit.toLong(), 8_000, 1)
                assertEquals(limit, store.append(pcm, 0, limit))
                val firstChunkSeconds = chunkBytes.toDouble() / 16_000
                requireNotNull(store.acquireRange(0.0, firstChunkSeconds)).use { lease ->
                    assertEquals(2 * chunkBytes, store.append(pcm, limit, 2 * chunkBytes))
                    val keep = limit - chunkBytes - 18
                    store.configure(RetentionMode.SIZE, keep.toLong(), 8_000, 1)
                    assertEquals(64 * 1024, retainedScratchBytes(store))
                    assertEquals(keep.toLong(), requireNotNull(store.peekSnapshot()).filledBytes)
                    assertArrayEquals(pcm.copyOfRange(0, chunkBytes), readStoreTestPcm16Mono8Khz(lease))
                    requireNotNull(store.acquireRange(0.0, store.durationSeconds())).use { live ->
                        assertArrayEquals(pcm.copyOfRange(pcm.size - keep, pcm.size), readStoreTestPcm16Mono8Khz(live))
                    }
                }
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
