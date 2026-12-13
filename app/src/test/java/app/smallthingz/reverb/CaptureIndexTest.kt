package app.smallthingz.reverb

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class CaptureIndexTest {
    @Test fun dirtyRetentionScratchCannotLeakIntoFailedOrRetriedCheckpoint() {
        val root = Files.createTempDirectory("rvix-retry-").toFile()
        try {
            PersistentAudioChunkStore(root).use { store ->
                val pcm = ByteArray(65540) { (it * 37).toByte() }
                store.configure(RetentionMode.SIZE, 16L * pcm.size, 8000, 1)
                assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
                store.configure(RetentionMode.SIZE, pcm.size - 2L, 8000, 1)
                val scratch = store.javaClass.getDeclaredField("retentionReadBuffer")
                    .apply { isAccessible = true }.get(store) as ByteArray
                assertEquals(65536, scratch.size)
                val slots = listOf(BUFFER_INDEX_A_FILE_NAME, BUFFER_INDEX_B_FILE_NAME).map { File(root, it) }
                fun generation(file: File) = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).getLong(8)
                val live = slots.maxBy(::generation)
                val prior = live.readBytes()
                assertEquals(28 + 48, prior.size)
                val target = slots.first { it != live }
                val expected = prior.clone()
                ByteBuffer.wrap(expected).order(ByteOrder.LITTLE_ENDIAN).apply {
                    putLong(8, generation(live) + 1)
                    val crc = CRC32().apply { update(expected, 0, expected.size - 4) }
                    putInt(expected.size - 4, crc.value.toInt())
                }

                // Fail the move after every byte has been written and forced.
                Files.delete(target.toPath())
                Files.createDirectory(target.toPath())
                scratch.fill(0x45)
                assertThrows(IOException::class.java) { store.checkpoint() }
                assertArrayEquals(prior, live.readBytes())
                assertArrayEquals(expected, File(root, target.name + ".tmp").readBytes())
                Files.delete(target.toPath())
                scratch.fill(0x23)
                store.checkpoint()
                assertArrayEquals(expected, target.readBytes())
                assertArrayEquals(expected, scratch.copyOf(expected.size))
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun recoveryOrderingMatchesUnsignedGapAndOrphanHalfRingRules() {
        val random = kotlin.random.Random(9131)
        fun verify(ids: List<UInt>) {
            val sorted = ids.sorted()
            var largest = -1L
            var start = 0
            for (i in sorted.indices) {
                val next = (i + 1) % sorted.size
                val gap = (sorted[next] - sorted[i]).toLong()
                if (gap > largest) {
                    largest = gap
                    start = next
                }
            }
            for (origin in listOf(null, 0u, UInt.MAX_VALUE, random.nextInt().toUInt())) {
                val expected = if (origin == null) sorted.drop(start) + sorted.take(start)
                    else ids.filter { it - origin < 0x80000000u }.sortedBy { it - origin }
                val packet = IntArray(ids.size) { ids[it].toInt() }
                val live = CaptureWriter.orderRecovered(packet, origin?.toLong() ?: -1L)
                assertEquals(expected.size, live)
                assertArrayEquals(IntArray(live) { expected[it].toInt() }, packet.copyOf(live))
            }
        }
        verify(emptyList())
        verify(listOf(1u))
        verify(listOf(0x80000000u, 0u))
        verify(listOf(0xC0000000u, 0u, 0x80000000u, 0x40000000u))
        verify(listOf(UInt.MAX_VALUE, 0u, 0x7FFFFFFFu, 1u))
        repeat(300) { verify(List(random.nextInt(500)) { random.nextInt().toUInt() }.distinct()) }
        verify(List(16384) { (it - 8192).toUInt() }.shuffled(random))
    }

    @Test fun encodeInPlacePreservesEveryWireFieldAndLeavesTheTrailerForCrc() {
        val actual = ByteBuffer.allocate(28 + 48 * 6).order(ByteOrder.LITTLE_ENDIAN)
        val wire = ByteBuffer.allocate(actual.capacity()).order(ByteOrder.LITTLE_ENDIAN)
        wire.putInt(0x52564958).putInt(2).putLong(Long.MAX_VALUE).putInt(3).putInt(6)
        repeat(6) { i ->
            val id = i - 3
            val state = 1 + i % 2
            val channels = 2 - i % 2
            val format = 1 + i % 3
            val timestamp = Long.MIN_VALUE + i
            val crc = Int.MIN_VALUE + i
            actual.putInt(id).putInt(state or (channels shl 8) or (format shl 16))
                .putLong(timestamp).putLong(1024).putLong(128).putInt(48000).putInt(crc)
            wire.putInt(id).putInt(state).putLong(timestamp).putLong(1024).putLong(128)
                .putInt(48000).putInt(channels).putInt(format).putInt(crc)
        }
        val end = wire.position()
        actual.putInt(end, 1234)
        wire.putInt(end, 1234)
        assertEquals(end, CaptureWriter.encodeIndex(actual.array(), 0, 6, Long.MAX_VALUE, 3))
        assertArrayEquals(wire.array(), actual.array())
    }

    @Test fun malformedEncoderRequestsCannotPublishPartialHeaders() {
        for (size in listOf(0, 1, 27, 28, 75, 65537)) {
            val bytes = ByteArray(size) { 17 }
            val original = bytes.copyOf()
            assertEquals(-1, CaptureWriter.encodeIndex(bytes, 0, 1, 1L, 1))
            assertArrayEquals(original, bytes)
        }
        val empty = ByteArray(28)
        assertEquals(-1, CaptureWriter.encodeIndex(empty, -1, 0, 1L, 0))
        assertEquals(-1, CaptureWriter.encodeIndex(empty, 1, 0, 1L, 0))
        assertEquals(-1, CaptureWriter.encodeIndex(empty, 0, 0, 0L, 0))
        assertEquals(24, CaptureWriter.encodeIndex(empty, 0, 0, 1L, 0))
    }

    @Test fun originalWireRowsValidateAcrossBlockAndIdBoundaries() {
        val root = Files.createTempDirectory("rvix-").toFile()
        try {
            PersistentAudioChunkStore(root).use { store ->
                val file = File(root, "fixture")
                val read = store.javaClass.getDeclaredMethod("readIndex", File::class.java, Long::class.javaObjectType).apply { isAccessible = true }
                fun expect(valid: Boolean, ids: IntArray, edit: ByteBuffer.() -> Unit = {}) {
                    val bytes = ByteBuffer.allocate(28 + 48 * ids.size).order(ByteOrder.LITTLE_ENDIAN)
                    val next = (ids.lastOrNull() ?: -1) + 1
                    bytes.putInt(0x52564958).putInt(2).putLong(1).putInt(next).putInt(ids.size)
                    for (id in ids) {
                        bytes.putInt(id).putInt(1).putLong(-2).putLong(16).putLong(4)
                            .putInt(44100).putInt(2).putInt(2).putInt(33)
                    }
                    bytes.edit()
                    val crc = CRC32().apply { update(bytes.array(), 0, bytes.capacity() - 4) }
                    bytes.putInt(bytes.capacity() - 4, crc.value.toInt())
                    file.writeBytes(bytes.array())
                    assertEquals(valid, read.invoke(store, file, null) != null)
                }

                for (count in listOf(0, 1, 1363, 1364, 1365, 2728, 2729)) {
                    expect(true, IntArray(count) { it - 1364 })
                }
                val ids = IntArray(1365) { it }
                val boundary = 24 + 1364 * 48
                expect(false, ids) { putInt(boundary, 1363) }
                expect(false, ids) { putInt(boundary, 1363 + Int.MIN_VALUE) }
                expect(false, ids) { putInt(boundary + 40, 4) }
                expect(false, ids) { putLong(boundary + 16, 1048577) }
                expect(false, ids) { putInt(16, 1364) }
                expect(false, ids) { putLong(8, 0) }
                expect(false, ids) { putInt(20, Int.MAX_VALUE) }

                // Every adjacent step is legal, but only the second timeline repeats a row ID.
                expect(true, intArrayOf(0, 0x60000000, -0x40000000, 1))
                expect(false, intArrayOf(0, 0x60000000, -0x40000000, 0))
                expect(false, intArrayOf(0, 1, 0x60000000, -0x40000000, 1))

                // Step 2^30 revisits the first ID after four rows. Step 2^30+1
                // instead visits all 2^32 IDs. Neither stream has an illegal step.
                for (count in listOf(1364, 1365, 2729, 65536)) {
                    expect(true, IntArray(count) { it * 0x40000001 })
                    expect(false, IntArray(count) { it * 0x40000000 })
                    val distant = IntArray(count) { it * 0x40000001 }
                    // The next legal step wraps back to an ID from the first tile.
                    distant[count - 1] = (count - 1) % 4 * 0x40000001
                    expect(false, distant)
                }

                file.writeBytes(file.readBytes().copyOf(29))
                assertEquals(null, read.invoke(store, file, null))
                expect(true, ids)
                file.writeBytes(file.readBytes().also { it[68] = 1 })
                assertEquals(null, read.invoke(store, file, null))
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
