package app.smallthingz.reverb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.UTFDataFormatException
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertSame
import org.junit.Test

class IncidentHistoryWireParityTest {
    private fun legacyBytes(version: Int, rows: List<RecordingIncident>): ByteArray = ByteArrayOutputStream().let { raw ->
        DataOutputStream(raw).use { out ->
            out.writeInt(0x52494831)
            out.writeByte(version)
            out.writeShort(rows.size)
            for (row in rows) {
                out.writeByte(row.kind.storageCode.toInt())
                out.writeLong(row.occurredAtMillis)
                if (version == 1) continue
                out.writeLong(row.resumedAtMillis)
                out.writeLong(row.acknowledgedAtMillis)
                out.writeInt(row.exitReason)
                out.writeInt(row.exitStatus)
                out.writeInt(row.pid)
                out.writeInt(row.importance)
                out.writeLong(row.pssKb)
                out.writeLong(row.rssKb)
                out.writeLong(row.processStartedAtMillis)
                out.writeLong(row.captureArmedAtMillis)
                out.writeUTF(row.description.orEmpty().take(384))
                if (version == 4) out.writeLong(row.observationId)
            }
        }
        raw.toByteArray()
    }

    private fun read(raw: ByteArray): List<RecordingIncident> = DataInputStream(ByteArrayInputStream(raw)).use {
        readIncidentPayloadExact(it, "test incident history", RecordingIncidentStore::readHistoryPayload)
    }

    @Test fun exactLegacyDefaultsAndCurrentBytes() {
        val random = Random(9086)
        for (version in 1..4) repeat(32) { group ->
            val rows = List(37) { i ->
                val base = RecordingIncident(i.toLong() + 1, kind = RecordingIncidentKind.entries[
                    (i + group) % if (version < 4) 2 else 3])
                if (version == 1) base else base.copy(
                    resumedAtMillis = random.nextLong(), acknowledgedAtMillis = if (i % 5 == 0) Long.MIN_VALUE else random.nextLong(),
                    exitReason = random.nextInt(), exitStatus = random.nextInt(),
                    pid = i + 1, importance = random.nextInt(),
                    pssKb = random.nextLong(), rssKb = random.nextLong(),
                    processStartedAtMillis = group.toLong() + 1, captureArmedAtMillis = random.nextLong(),
                    observationId = if (version >= 4) i.toLong() + 1 else 0,
                    description = listOf(null, "seen\u0000\uD83D\uDC7E", "\ud800", (group.toString() + "𝄞").repeat(400))[i % 4],
                )
            }
            val old = legacyBytes(version, rows)
            assertEquals(rows.map { it.copy(description = it.description?.take(384)) }, read(old))
            if (version == 4) {
                val actual = ByteArrayOutputStream()
                DataOutputStream(actual).use { RecordingIncidentStore.writeHistoryPayload(it, rows) }
                assertArrayEquals(old, actual.toByteArray())
            }
        }
    }

    @Test fun rejectsTruncatedOrCorruptRowsWithoutMakingAValidPrefixVisible() {
        val one = RecordingIncident(5L, description = "unchanged")
        val bytes = legacyBytes(4, listOf(one))
        for (cut in bytes.indices) assertThrows(IOException::class.java) { read(bytes.copyOf(cut)) }
        assertThrows(IOException::class.java) { read(bytes + 0.toByte()) }
        assertThrows(IOException::class.java) { read(bytes.copyOf().also { it[4] = 5 }) }
        assertThrows(IOException::class.java) { read(bytes.copyOf().also { it[7] = 3 }) }
        assertThrows(IOException::class.java) { read(bytes.copyOf().also { it[it.lastIndex - 7] = 0xff.toByte() }) }
        val invalidV2Count = legacyBytes(2, List(MAX_VISIBLE_RECORDING_INCIDENTS + 1) { one })
        assertThrows(IOException::class.java) { read(invalidV2Count) }
    }
    @Test fun platformModifiedUtfAndMaximumHistoryKeepExactRowsAndFailures() {
        val descriptions = listOf("   \u00A0", "NUL=\u0000", "\uD800", "\uD83D\uDC7E", "a".repeat(383) + "👾")
        val rows = List(MAX_RECORDING_INCIDENT_HISTORY_RECORDS) { i ->
            RecordingIncident(i.toLong() + 1, acknowledgedAtMillis = Long.MIN_VALUE,
                description = descriptions[i % descriptions.size])
        }
        val expected = legacyBytes(4, rows)
        val output = ByteArrayOutputStream()
        RecordingIncidentStore.writeHistoryPayload(DataOutputStream(output), rows)
        assertArrayEquals(expected, output.toByteArray())
        val fragmented = object : ByteArrayInputStream(expected) {
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, minOf(len, 9))
        }
        assertEquals(rows.map { it.copy(description = it.description?.takeIf(String::isNotBlank)?.take(384)) },
            readIncidentPayloadExact(DataInputStream(fragmented), "fragmented", RecordingIncidentStore::readHistoryPayload))
        val malformedText = legacyBytes(4, listOf(RecordingIncident(1L, description = "x")))
            .apply { this[7 + 73 + 2] = 0xff.toByte() }
        assertThrows(UTFDataFormatException::class.java) { read(malformedText) }

        val inputFailure = IOException("input failed")
        val input = DataInputStream(object : InputStream() {
            override fun read(): Int = throw inputFailure
        })
        assertSame(inputFailure, assertThrows(IOException::class.java) { RecordingIncidentStore.readHistoryPayload(input) })
        val outputFailure = IOException("output failed")
        val sink = DataOutputStream(object : OutputStream() {
            override fun write(value: Int): Unit = throw outputFailure
        })
        assertSame(outputFailure, assertThrows(IOException::class.java) {
            RecordingIncidentStore.writeHistoryPayload(sink, rows)
        })
    }

}
