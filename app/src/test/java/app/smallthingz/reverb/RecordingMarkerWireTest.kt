package app.smallthingz.reverb

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingMarkerWireTest {
    @Test fun matchesLegacyAndCurrentMarkerLayouts() {
        val rng = Random(431)
        val wire = ByteArray(RecordingMarkerWire.CURRENT)
        val output = LongArray(RecordingMarkerWire.FIELDS)
        repeat(4096) { i ->
            val armed = i and 1 == 0
            val pid = i + 1
            val process = rng.nextLong().ushr(1)
            val started = rng.nextLong().ushr(1).coerceAtLeast(1L)
            val elapsed = rng.nextLong().ushr(1)
            val update = rng.nextLong()
            val boot = i - 1
            val expected = ByteArrayOutputStream().also { sink ->
                DataOutputStream(sink).use {
                    it.writeBoolean(armed)
                    it.writeInt(pid)
                    it.writeLong(process)
                    it.writeLong(started)
                    it.writeLong(elapsed)
                    it.writeLong(update)
                    it.writeInt(boot)
                }
            }.toByteArray()
            assertTrue(RecordingMarkerWire.encode(wire, armed, pid, process, started, elapsed, update, boot))
            assertArrayEquals(expected, wire)
            for (hasBoot in listOf(true, false)) {
                assertTrue(RecordingMarkerWire.decode(wire, hasBoot, output))
                assertArrayEquals(longArrayOf(if (armed) 1 else 0, pid.toLong(), process, started, elapsed, update,
                    if (hasBoot) boot.toLong() else -1L), output)
            }
        }
    }

    @Test fun rejectsInvalidMarkersWithoutPublishingFields() {
        val wire = ByteArray(RecordingMarkerWire.CURRENT)
        val output = LongArray(RecordingMarkerWire.FIELDS) { 8 }
        assertTrue(RecordingMarkerWire.encode(wire, true, 14, 0, 1, 0, 0, -2))
        assertFalse(RecordingMarkerWire.decode(wire, true, output))
        assertArrayEquals(LongArray(RecordingMarkerWire.FIELDS) { 8 }, output)
        assertTrue(RecordingMarkerWire.decode(wire, false, output))
        assertTrue(RecordingMarkerWire.encode(wire, true, 0, 0, 1, 0, 0, 0))
        assertFalse(RecordingMarkerWire.decode(wire, true, output))
        assertFalse(RecordingMarkerWire.decode(wire.copyOf(RecordingMarkerWire.LEGACY), false, output))
    }

    @Test fun oversizedProcessQueueKeepsExactlyTheNewestValidatedOwners() {
        val random = Random(4192)
        val blockRows = RecordingMarkerWire.PROCESS_OWNERS_PER_BLOCK
        val bytes = ByteBuffer.allocate(RecordingMarkerWire.PROCESS_OWNER_BYTES * blockRows)
        val retained = LongArray(MAX_PENDING_APP_PROCESSES * 3)
        val expected = ArrayList<Triple<Int, Long, Long>>()
        var count = 0
        repeat(192) { block ->
            val rows = 1 + block % blockRows
            bytes.clear()
            repeat(rows) {
                val owner = Triple(random.nextInt(512) + 1, random.nextInt(64) + 1L, random.nextInt(512) + 1L)
                expected += owner
                bytes.putInt(owner.first).putLong(owner.second).putLong(owner.third)
            }
            count = RecordingMarkerWire.selectProcessOwners(bytes.array(), rows, retained, count)
            val newest = expected.sortedWith(compareBy({ it.third }, { it.second }, { it.first }))
                .takeLast(MAX_PENDING_APP_PROCESSES)
            org.junit.Assert.assertEquals(newest.size, count)
            org.junit.Assert.assertEquals(newest, List(count) {
                Triple(retained[it * 3].toInt(), retained[it * 3 + 1], retained[it * 3 + 2])
            })
        }
        bytes.clear()
        bytes.putInt(0).putLong(1L).putLong(2L)
        val before = retained.copyOf()
        org.junit.Assert.assertEquals(-1, RecordingMarkerWire.selectProcessOwners(bytes.array(), 1, retained, count))
        assertArrayEquals(before, retained)
    }
}
