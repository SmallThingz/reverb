package app.smallthingz.reverb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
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

    @Test fun oversizedProcessQueueKeepsExactlyTheNewestValidatedOwners() {
        val random = Random(4192)
        for (count in listOf(0, 1, 31, 32, 33, 63, 64, 65, 127, 128, 129, 6_240)) {
            val owners = List(count) {
                PendingAppProcessExit(AppProcessMarker(random.nextInt(512) + 1, random.nextInt(64) + 1L),
                    random.nextInt(512) + 1L)
            }
            val bytes = ByteArrayOutputStream().let { raw ->
                DataOutputStream(raw).use {
                    it.writeInt(0x52495032)
                    it.writeByte(2)
                    it.writeInt(91)
                    it.writeLong(500)
                    it.writeInt(count)
                    owners.forEach { owner ->
                        it.writeInt(owner.marker.pid)
                        it.writeLong(owner.marker.processStartedAtMillis)
                        it.writeLong(owner.endedByMillis)
                    }
                }
                raw.toByteArray()
            }
            fun decode(raw: ByteArray) = DataInputStream(ByteArrayInputStream(raw)).use {
                readIncidentPayloadExact(it, "app process state", RecordingIncidentStore::readProcessStatePayload)
            }
            val compacted = count > MAX_PENDING_APP_PROCESSES
            val expected = if (!compacted) owners else owners.sortedWith(compareBy(
                { it.endedByMillis }, { it.marker.processStartedAtMillis }, { it.marker.pid },
            )).takeLast(MAX_PENDING_APP_PROCESSES)
            val state = decode(bytes)
            org.junit.Assert.assertEquals(expected, state.pending)
            org.junit.Assert.assertEquals(compacted, state.needsCompaction)
            org.junit.Assert.assertEquals(AppProcessMarker(91, 500), state.current)
            if (count != 0) {
                val invalid = bytes.copyOf().apply { fill(0, 21, 25) }
                org.junit.Assert.assertThrows(IOException::class.java) { decode(invalid) }
            }
            org.junit.Assert.assertThrows(IOException::class.java) { decode(bytes.copyOf(bytes.size - 1)) }
        }
    }

    @Test fun exactAndLegacyIncidentIdentityMatchPreviousRules() {
        val ids = ArrayList<LongArray>()
        for (kind in 1L..3L) for (pid in -1L..2L) for (started in -1L..2L)
            for (armed in -1L..2L) for (occurred in 5L..6L) for (observation in 0L..2L)
                ids += longArrayOf(kind, pid, started, armed, occurred, observation)
        fun identity(x: LongArray) = x[1] > 0 && x[3] > 0
        for (a in ids) for (b in ids) {
            val mismatch = a[2] > 0 && b[2] > 0 && a[2] != b[2]
            val session = a[0] != 3L && b[0] != 3L && identity(a) &&
                a[1] == b[1] && a[3] == b[3] && !mismatch
            val reference = when {
                a[0] != b[0] -> false
                a[0] == 3L -> a[1] == b[1] && a[2] == b[2] && a[5] > 0L && a[5] == b[5]
                session -> true
                a[0] == 2L && (mismatch || (a[1] > 0L && b[1] > 0L && a[1] != b[1])) -> false
                identity(a) && identity(b) -> false
                else -> a[4] == b[4]
            }
            val exact = reference && a[1] == b[1] && a[2] == b[2] && a[3] == b[3] && a[4] == b[4]
            val expected = (if (session) 1 else 0) or (if (reference) 2 else 0) or (if (exact) 4 else 0)
            org.junit.Assert.assertEquals(expected, RecordingMarkerWire.matchIncident(
                a[0].toInt(), a[1].toInt(), a[2], a[3], a[4], a[5],
                b[0].toInt(), b[1].toInt(), b[2], b[3], b[4], b[5],
            ))
        }
    }
}
