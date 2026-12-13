package app.smallthingz.reverb

import com.sun.management.ThreadMXBean
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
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
    fun trimPlanRejectsInvalidGeometryBeforeAnyCopy() {
        assertEquals(0L, CaptureWriter.trimSuffix(12, 4, 8, 4))
        assertEquals(4L, CaptureWriter.trimSuffix(12, 0, 8, 4))
        assertEquals(4L, CaptureWriter.trimSuffix(12, 4, 4, 4))
        assertEquals(-1L, CaptureWriter.trimSuffix(12, 0, 12, 4))
        assertEquals(-1L, CaptureWriter.trimSuffix(12, 0, 0, 4))
        assertEquals(-1L, CaptureWriter.trimSuffix(12, 2, 8, 4))
        assertEquals(-1L, CaptureWriter.trimSuffix(12, 0, 3, 4))
        assertEquals(-1L, CaptureWriter.trimSuffix(11, 0, 8, 4))
        assertEquals(-1L, CaptureWriter.trimSuffix(12, 0, 8, 0))
        assertEquals(-1L, CaptureWriter.trimSuffix(12, Long.MAX_VALUE - 3, 8, 4))
    }

    @Test
    fun freshDigestExcludesStaleScratchAcrossBlockBoundaries() {
        val scratch = ByteArray(64 * 1024) { -1 }
        for (size in listOf(2 * scratch.size + 1, scratch.size - 1, scratch.size, 0, 2)) {
            val bytes = ByteArray(size) { (it * 31 + it / 251).toByte() }
            val actual = transferWithSha256(bytes.inputStream(), null, scratch)
            assertEquals(size.toLong(), actual.byteCount)
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(bytes), actual.sha256)
        }
    }

    @Test
    fun deferredLoopTrimRechecksLastByteAfterAmbiguousReplacement() {
        val root = Files.createTempDirectory("retention-ambiguous-").toFile()
        try {
            val store = PersistentAudioChunkStore(root, atomicChunkReplace = { source, target ->
                val changed = source.readBytes()
                changed[changed.lastIndex] = (changed.last().toInt() xor 1).toByte()
                target.writeBytes(changed)
                throw IOException("Ambiguous replace")
            })
            val pcm = ByteArray(2 * 65536 + 8) { it.toByte() }
            store.configure(RetentionMode.SIZE, 16L * pcm.size, 8_000, 1)
            assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
            store.configure(RetentionMode.SIZE, pcm.size - 2L, 8_000, 1, deferRetentionCleanup = true)
            val failure = assertThrows(IOException::class.java) { store.performRetentionMaintenanceStep() }
            assertTrue(failure.message.orEmpty().contains("replacement result is uncertain"))
            assertThrows(IOException::class.java) { store.hasData() }
            assertTrue(root.walk().any { it.name.endsWith(".truncate.tmp") })
            assertThrows(IOException::class.java) { store.close() }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun deferredLoopPartialTrimsReuseBoundedScratch() {
        val allocations = ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java)
        assumeTrue(allocations?.isThreadAllocatedMemoryEnabled == true)
        val root = Files.createTempDirectory("retention-partial-").toFile()
        try {
            PersistentAudioChunkStore(root).use { store ->
                val pcm = ByteArray(16 * 131072) { (it * 13).toByte() }
                store.configure(RetentionMode.SIZE, pcm.size.toLong(), 8_000, 1, deferRetentionCleanup = true)
                assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
                fun step() {
                    assertEquals(4096, store.append(pcm, 0, 4096))
                    store.syncActivePayloadToDisk()
                    val result = store.performRetentionMaintenanceStep()
                    assertTrue(result.progressed && !result.needsMore)
                    assertEquals(64 * 1024, retainedScratchBytes(store))
                }
                repeat(4) { step() }
                val before = allocations.currentThreadAllocatedBytes
                repeat(12) { step() }
                val allocated = allocations.currentThreadAllocatedBytes - before
                // A fresh generic SHA-256 buffer alone would cost 128 KiB per trim.
                assertTrue("Allocated $allocated bytes across 12 trims", allocated in 0L until 12L * 128 * 1024)
                assertEquals(pcm.size.toLong(), requireNotNull(store.peekSnapshot()).filledBytes)
            }
        } finally {
            root.deleteRecursively()
        }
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
