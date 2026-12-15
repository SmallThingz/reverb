package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.CreateChunk
import app.smallthingz.reverb.CaptureWriter.SealChunk
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.Files
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class ActiveChunkLifecycleTest {
    @Test fun reservedNameAndBothBarriersOwnPublicationAndHeaderBytes() {
        val header = ByteArray(128)
        val legacy = ByteArray(128)
        assertTrue(CaptureWriter.encodeChunkHeader(legacy, 0, 1234L, 8000, 2, 2, true, 1, 0, 0, 0))
        val plan = listOf(CreateChunk.PIN, CreateChunk.LIVE, CreateChunk.SOURCE, CreateChunk.MARKER,
            CreateChunk.FORCE_CHUNKS, CreateChunk.DELETE_MARKER, CreateChunk.TIMESTAMP, CreateChunk.PREDECESSOR,
            CreateChunk.PREPARE, CreateChunk.RESERVE, CreateChunk.OPEN, CreateChunk.HEADER_PIN,
            CreateChunk.HEADER, CreateChunk.FORCE_CHUNKS, CreateChunk.NEXT, CreateChunk.PUBLISH)
        val failure = IOException("injected stage failure")
        var index = 0
        fun run(stop: Int) = CaptureWriter.createChunk(header, 0, 0xffffffffL) { op, arg ->
            val expected = plan[index++]
            assertEquals(expected, CreateChunk.entries[op.toInt()])
            if (index == stop) throw failure
            when (expected) {
                CreateChunk.LIVE, CreateChunk.MARKER -> 0L
                CreateChunk.SOURCE -> 1L
                CreateChunk.TIMESTAMP -> 1234L
                CreateChunk.PREDECESSOR -> { assertEquals(0xffffffffL, arg); 1L }
                CreateChunk.PREPARE -> { assertEquals(1L, arg); (8000L shl 32) or (2L shl 16) or 2L }
                CreateChunk.HEADER -> { assertArrayEquals(legacy, header); 1L }
                CreateChunk.NEXT -> 0L
                CreateChunk.PUBLISH -> { assertEquals(1L, arg); 1L }
                else -> 1L
            }
        }
        assertTrue(run(0))
        for (stop in 1..plan.size) {
            index = 0
            assertSame(failure, assertThrows(IOException::class.java) { run(stop) })
            assertEquals(stop, index)
        }

        val unavailable = ArrayList<CreateChunk>()
        assertFalse(CaptureWriter.createChunk(header, 9, -1L) { step, _ ->
            val effect = CreateChunk.entries[step.toInt()]
            unavailable += effect
            when (effect) {
                CreateChunk.LIVE -> 0
                CreateChunk.SOURCE -> 2
                else -> 1
            }
        })
        assertEquals(listOf(CreateChunk.PIN, CreateChunk.LIVE, CreateChunk.SOURCE, CreateChunk.UNKNOWN_SOURCE), unavailable)
    }

    @Test fun sealUsesTheLegacySlotAndClosesBeforeClearOrPoison() {
        val bytes = ByteArray(40)
        val expected = ByteArray(40)
        val offset = CaptureWriter.encodeChunkSlot(expected, 1L, 2, -123, 8L, 4L)
        val prefix = listOf(SealChunk.GUARD, SealChunk.PREPARE, SealChunk.SLOT_PIN, SealChunk.SLOT_WRITE,
            SealChunk.CLOSE, SealChunk.CLEAR)
        for (slotFailed in listOf(false, true)) {
            val trace = ArrayList<SealChunk>()
            assertEquals(!slotFailed, CaptureWriter.sealChunk(bytes, Long.MAX_VALUE, 8L, 4L, true) { step, arg ->
                val stage = SealChunk.entries[step.toInt()]
                trace += stage
                when (stage) {
                    SealChunk.PREPARE -> -123L
                    SealChunk.SLOT_WRITE -> {
                        assertEquals(offset.toLong(), arg)
                        assertArrayEquals(expected, bytes)
                        if (slotFailed) 0L else 1L
                    }
                    else -> 1L
                }
            })
            assertEquals(prefix + if (slotFailed) SealChunk.POISON else SealChunk.CONTINUE, trace)
        }
        val empty = ArrayList<SealChunk>()
        assertTrue(CaptureWriter.sealChunk(bytes, 1L, 0L, 0L, true) { step, _ ->
            empty += SealChunk.entries[step.toInt()]
            1L
        })
        assertEquals(listOf(SealChunk.GUARD, SealChunk.CLOSE, SealChunk.DROP_EMPTY), empty)
    }

    @Test fun liveAndFrozenChecksumsRemainExactAcrossPreCheckpointPublicationAndRollover() {
        val root = Files.createTempDirectory("rvch-active-").toFile()
        val first = ByteArray(32) { (it * 11).toByte() }
        val second = ByteArray(24) { (it * 31 + 5).toByte() }
        val extra = ByteArray(16) { (it * 29 + 11).toByte() }
        fun crc(bytes: ByteArray) = CRC32().apply { update(bytes) }.value.toInt()
        fun lastChecksum(lease: PersistentAudioChunkStore.RangeLease): Int =
            requireNotNull(lease.readShuttleSegments(0.0, lease.durationSeconds) { it.last().payloadChecksumAtAcquire })
        try {
            PersistentAudioChunkStore(root).use { store ->
                store.configure(RetentionMode.SIZE, 64 * 1024L, 8000, 1)
                assertEquals(first.size, store.append(first, 0, first.size))
                store.sealCaptureGap()
                assertEquals(second.size, store.append(second, 0, second.size))
                val prefix = requireNotNull(store.acquireRange(0.0, store.durationSeconds()))
                prefix.use { pinned ->
                    assertEquals(crc(second), lastChecksum(pinned))
                    assertEquals(extra.size, store.append(extra, 0, extra.size))
                    assertEquals(crc(second), lastChecksum(pinned))
                    requireNotNull(store.acquireRange(0.0, store.durationSeconds())).use { live ->
                        assertEquals(crc(second + extra), lastChecksum(live))
                    }

                    // This writes the pending gap index before forcing the
                    // current ACTIVE payload, without sealing/checkpointing it.
                    assertEquals(40L, store.syncActivePayloadToDisk())
                    val slots = listOf(BUFFER_INDEX_A_FILE_NAME, BUFFER_INDEX_B_FILE_NAME).mapNotNull { name ->
                        File(root, name).takeIf { it.isFile }?.readBytes()?.let { ByteBuffer.wrap(it).order(LITTLE_ENDIAN) }
                    }
                    val index = slots.maxBy { it.getLong(8) }
                    assertEquals(2, index.getInt(20))
                    assertEquals(1, index.getInt(24 + 48 + 4))
                    assertEquals(crc(second + extra), index.getInt(24 + 48 + 44))
                }
                store.sealActiveChunk()
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
