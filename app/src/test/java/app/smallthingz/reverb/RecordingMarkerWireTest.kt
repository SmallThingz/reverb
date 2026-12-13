package app.smallthingz.reverb

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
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
}
