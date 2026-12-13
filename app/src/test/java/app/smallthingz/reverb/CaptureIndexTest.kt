package app.smallthingz.reverb

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Test

class CaptureIndexTest {
    @Test fun originalWireRowsValidateAcrossBlockAndIdBoundaries() {
        val root = Files.createTempDirectory("rvix-").toFile()
        try {
            PersistentAudioChunkStore(root).use { store ->
                val file = File(root, "fixture")
                val read = store.javaClass.getDeclaredMethod("readIndex", File::class.java).apply { isAccessible = true }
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
                    assertEquals(valid, read.invoke(store, file) != null)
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

                file.writeBytes(file.readBytes().copyOf(29))
                assertEquals(null, read.invoke(store, file))
                expect(true, ids)
                file.writeBytes(file.readBytes().also { it[68] = 1 })
                assertEquals(null, read.invoke(store, file))
            }
        } finally {
            root.deleteRecursively()
        }
    }
}
