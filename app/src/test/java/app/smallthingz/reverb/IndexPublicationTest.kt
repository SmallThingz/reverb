package app.smallthingz.reverb

import app.smallthingz.reverb.CaptureWriter.Publish
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test

class IndexPublicationTest {
    @Test fun oldWireAndNewPublicationAgreeAcrossEveryBlockBoundaryAndGenerationWrap() = withSlots { even, odd ->
        for (count in listOf(0, 1, 1363, 1364, 1365, 1366, 2729, 2730, 4000)) {
            for (previous in listOf(0L, 1L, Long.MAX_VALUE - 1, Long.MAX_VALUE)) {
                val generation = if (previous == Long.MAX_VALUE) 1L else previous + 1
                val reuse = ByteArray(65_536) { 0x7f }
                val target = if ((generation and 1L) == 0L) even else odd
                assertEquals(generation, writer(even, odd).publish(count, previous, 17, reuse))
                assertArrayEquals(legacy(count, generation), target.readBytes())
            }
        }
    }

    @Test fun failedMoveNeverReopensAbandonedInodeAndRetryReusesTheSameSlot() = withSlots { even, odd ->
        assertEquals(1L, writer(even, odd).publish(4, 0L, 17, null))
        val stage = File(even.parentFile, even.name + ".tmp")
        val exactFailure = IOException("destination unavailable")
        val attempts = mutableListOf<Boolean>()
        assertSame(exactFailure, assertThrows(IOException::class.java) {
            writer(even, odd) { source, destination, atomic ->
                attempts += atomic
                assertEquals(stage, source)
                assertEquals(even, destination)
                assertArrayEquals(legacy(7, 2L), source.readBytes())
                if (atomic) throw AtomicMoveNotSupportedException(source.path, destination.path, "injected")
                throw exactFailure
            }.publish(7, 1L, 17, null)
        })
        assertEquals(listOf(true, false), attempts)
        assertArrayEquals(legacy(4, 1L), odd.readBytes())
        assertFalse(even.exists())
        stage.inputStream().use { abandoned ->
            assertEquals(2L, writer(even, odd).publish(9, 1L, 17, null))
            assertArrayEquals(legacy(7, 2L), abandoned.readBytes())
        }
        assertArrayEquals(legacy(9, 2L), even.readBytes())
        assertFalse(stage.exists())
    }

    @Test fun nonRegularStagingAndAnExistingGoodSlotRemainUntouched() = withSlots { even, odd ->
        assertEquals(1L, writer(even, odd).publish(4, 0L, 17, null))
        val stale = File(even.parentFile, even.name + ".tmp")
        Files.createSymbolicLink(stale.toPath(), odd.toPath())
        assertThrows(FileAlreadyExistsException::class.java) {
            writer(even, odd).publish(7, 1L, 17, null)
        }
        assertTrue(Files.isSymbolicLink(stale.toPath()))
        assertArrayEquals(legacy(4, 1L), odd.readBytes())
        assertFalse(even.exists())
    }

    @Test fun orderedEffectsAndExceptionIdentityAcrossTwoBlocks() {
        val error = IOException("injected effect failure")
        val phases = listOf(Publish.OPEN, Publish.INSPECT, Publish.DELETE, Publish.REOPEN,
            Publish.PACK, Publish.CHECKSUM, Publish.WRITE, Publish.PACK, Publish.CHECKSUM, Publish.WRITE,
            Publish.FORCE, Publish.CLOSE, Publish.ATOMIC, Publish.REPLACE)
        val checksum = CRC32()
        for (failing in 0..phases.size) {
            var cursor = 0
            checksum.reset()
            val operation = {
                CaptureWriter.publishIndex(1500, Long.MAX_VALUE, 17, null) { bytes, step, arg ->
                    val phase = Publish.entries[step]
                    assertEquals(phases[cursor++], phase)
                    if (cursor == failing) throw error
                    when (phase) {
                        Publish.OPEN -> { assertEquals(1L, arg); 0 }
                        Publish.ATOMIC -> 0
                        Publish.CHECKSUM -> {
                            checksum.update(requireNotNull(bytes), 0, arg.toInt())
                            checksum.value.toInt()
                        }
                        else -> 1
                    }
                }
            }
            if (failing == 0) {
                assertEquals(1L, operation())
                assertEquals(phases.size, cursor)
            } else {
                assertSame(error, assertThrows(IOException::class.java) { operation() })
                assertEquals(failing, cursor)
            }
        }
        val cap = assertThrows(IOException::class.java) {
            CaptureWriter.publishIndex(Int.MAX_VALUE, 0L, 17, null) { _, step, bytes ->
                assertEquals(Publish.TOO_BIG, Publish.entries[step])
                assertEquals(103_079_215_084L, bytes)
                throw error
            }
        }
        assertSame(error, cap)
    }

    private fun writer(even: File, odd: File, move: ((File, File, Boolean) -> Unit)? = null): ChunkIndexOutput {
        var row = 0
        val pack = { bytes: ByteBuffer, rows: Int ->
            repeat(rows) {
                val id = -2000 + row++
                bytes.putInt(id).putInt(2 or (1 shl 8)).putLong(1000L - id).putLong(8L)
                    .putLong(4L).putInt(8000).putInt((id * 561) xor 0x9918)
            }
        }
        return if (move == null) ChunkIndexOutput(even, odd, packRows = pack)
            else ChunkIndexOutput(even, odd, move, pack)
    }

    private fun legacy(count: Int, generation: Long): ByteArray {
        val out = ByteBuffer.allocate(28 + 48 * count).order(LITTLE_ENDIAN)
        out.putInt(0x52564958).putInt(2).putLong(generation).putInt(17).putInt(count)
        repeat(count) { row ->
            val id = -2000 + row
            out.putInt(id).putInt(2).putLong(1000L - id).putLong(8L).putLong(4L)
                .putInt(8000).putInt(1).putInt(0).putInt((id * 561) xor 0x9918)
        }
        return out.putInt(CRC32().apply { update(out.array(), 0, out.position()) }.value.toInt()).array()
    }

    private fun withSlots(block: (File, File) -> Unit) {
        val root = Files.createTempDirectory("rvix-publish-").toFile()
        try {
            block(File(root, "index.a"), File(root, "index.b"))
        } finally {
            root.deleteRecursively()
        }
    }
}
