package app.smallthingz.reverb

import com.sun.management.ThreadMXBean
import java.lang.management.ManagementFactory
import java.util.Base64
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class RecordingWaveformCacheUpgradeTest {
    @Test
    fun revisionMatchesLegacyRawTextAndSignedNumbers() {
        val identity = "| raw\u0000\uD800 \uDFFF τέλος"
        val source = recording("wav").copy(fileIdentity = identity, sizeBytes = Long.MIN_VALUE, durationMillis = Long.MAX_VALUE)
        val revision = "2|${source.storageType.storageCode}|$identity|${Long.MIN_VALUE}|${Long.MAX_VALUE}"
        assertEquals(revision, recordingWaveformRevision(source))
        val waveform = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS))
        assertTrue(isValidRecordingWaveformCache(source, waveform, revision))
        assertFalse(isValidRecordingWaveformCache(source, waveform, revision.replace('\uD800', '\uFFFD')))
        assertFalse(isValidRecordingWaveformCache(source.copy(missingSinceMillis = 1L), waveform, revision))
        assertEquals("", recordingWaveformRevision(source.copy(fileIdentity = "\u00A0\u2007\u202F")))
        assertTrue(recordingWaveformRevision(source.copy(fileIdentity = "\u0085")).isNotEmpty())
    }

    @Test
    fun refreshConsumesMixedProofTilesInOriginalOrderWithoutChangingPayloadTrust() {
        val longId = "x".repeat(8200) + "\uD800"
        val source = recording("wav")
        val names = List(70) { i -> source.copy(id = "test:$i", fileIdentity = if (i == 25) longId else "|:$i\u0000") }
        val cached = names.mapIndexed { i, row ->
            val revision = recordingWaveformRevision(if (i == 33) row.copy(sizeBytes = row.sizeBytes + 1) else row)
            // Refresh formerly checked the proof only; payload validation remains at use.
            row.copy(waveformData = "synthetic", waveformRevision = revision)
        }
        val observed = names.filterIndexed { index, _ -> index != 3 }
            .associate { it.id to RecordingWaveformObservation(it) }
        val result = retainObservedRecordingWaveforms(cached, observed)
        assertEquals(cached.map { it.id }, result.map { it.id })
        for (index in result.indices) {
            if (index == 3 || index == 33) assertEmptyCache(result[index])
            else assertSame(cached[index], result[index])
        }
        assertSame(result, retainObservedRecordingWaveforms(result, observed))
    }

    @Test
    fun byteValidationPreservesEveryQuantizedSampleValue() {
        val random = Random(1483L)
        val payloads = listOf(
            ByteArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { it.toByte() },
            ByteArray(RANGE_WAVEFORM_DETAIL_BUCKETS),
            ByteArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { -1 },
        ) + List(32) { ByteArray(RANGE_WAVEFORM_DETAIL_BUCKETS).also(random::nextBytes) }
        for (bytes in payloads) {
            val encoded = Base64.getEncoder().withoutPadding().encodeToString(bytes)
            assertTrue(isValidRecordingWaveformData(encoded))
            val decoded = requireNotNull(decodeRecordingWaveform(encoded))
            assertEquals(bytes.size, decoded.size)
            for (index in bytes.indices) {
                assertEquals((bytes[index].toInt() and 0xff) / 255f, decoded[index], 0f)
            }
        }
    }

    @Test
    fun malformedPayloadCannotSurviveValidationMergeOrRebind() {
        val source = recording("wav")
        val valid = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.25f })
        val payloads = listOf(
            "", valid.dropLast(1), valid + "=", "A".repeat(100_000),
            valid.replaceRange(0, 1, "!"),
            valid.replaceRange(valid.length / 2, valid.length / 2 + 1, " "),
            valid.replaceRange(valid.lastIndex, valid.length, "?"),
            valid.dropLast(2) + "==",
        )
        for (payload in payloads) {
            assertFalse(isValidRecordingWaveformData(payload))
            assertNull(decodeRecordingWaveform(payload))
            val cached = source.copy(waveformData = payload, waveformRevision = recordingWaveformRevision(source))
            assertFalse(isValidRecordingWaveformCache(cached, payload, cached.waveformRevision))
            assertEmptyCache(mergeObservedRecording(cached, source, 20L))
            assertEmptyCache(rebindRecordingWaveformCache(cached, movedTarget(source)))
        }
    }

    @Test
    fun fixedLengthValidationAgreesWithBasicDecoderOnAlphabetAndTail() {
        val encoder = Base64.getEncoder().withoutPadding()
        val decoder = Base64.getDecoder()
        val encoded = encoder.encodeToString(ByteArray(RANGE_WAVEFORM_DETAIL_BUCKETS))
        val characterValues = (0..255) + listOf(0x100, 0xff21)
        for (index in (0..3) + (encoded.length - 4 until encoded.length)) {
            for (value in characterValues) {
                val candidate = encoded.replaceRange(index, index + 1, value.toChar().toString())
                val acceptedByDecoder =
                    runCatching { decoder.decode(candidate).size == RANGE_WAVEFORM_DETAIL_BUCKETS }.getOrDefault(false)
                assertEquals("character $value at $index", acceptedByDecoder, isValidRecordingWaveformData(candidate))
            }
        }
    }

    @Test
    fun validatingCachedWaveformsDoesNotAllocateDecodedBuffers() {
        val bean = ManagementFactory.getPlatformMXBean(ThreadMXBean::class.java)
        assumeTrue("Host JVM must report thread allocations", bean?.isThreadAllocatedMemoryEnabled == true)
        val allocations = checkNotNull(bean)
        val encoded = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { it % 17 / 16f })
        repeat(64) { assertTrue(isValidRecordingWaveformData(encoded)) }
        val count = 128
        var accepted = 0
        val before = allocations.currentThreadAllocatedBytes
        repeat(count) { if (isValidRecordingWaveformData(encoded)) accepted++ }
        val allocated = allocations.currentThreadAllocatedBytes - before
        assertEquals(count, accepted)
        // Leave room for incidental JVM allocations while detecting one decoded array per check.
        assertTrue("Allocated $allocated bytes for $count validations", allocated in 0L until count * 32L)
    }

    @Test
    fun legacyEnvelopeIsRejectedAndCannotBePromotedByMergeOrRebind() {
        for (extension in listOf("flac", "wav")) {
            val source = recording(extension)
            val payload = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.25f })
            // The persisted version-1 format is intentionally independent of today's revision builder.
            val legacy = source.copy(
                waveformData = payload,
                waveformRevision = "1|${source.storageType.storageCode.toInt()}|${source.fileIdentity}|" +
                    "${source.sizeBytes}|${source.durationMillis}",
            )
            assertNotNull(decodeRecordingWaveform(legacy.waveformData))
            assertFalse(isValidRecordingWaveformCache(legacy, legacy.waveformData, legacy.waveformRevision))

            val merged = mergeObservedRecording(legacy, legacy, 20L)
            assertEmptyCache(merged)
            assertEmptyCache(mergeObservedRecording(null, legacy, 20L))
            assertEmptyCache(rebindRecordingWaveformCache(legacy, movedTarget(source)))
            assertEmptyCache(rebindRecordingWaveformCache(merged, movedTarget(source)))
        }
    }

    @Test
    fun rebuiltEnvelopeSurvivesObservationAndVerifiedRebind() {
        val source = recording("flac")
        val payload = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.75f })
        val rebuilt = source.copy(waveformData = payload, waveformRevision = recordingWaveformRevision(source))
        assertTrue(isValidRecordingWaveformCache(rebuilt, rebuilt.waveformData, rebuilt.waveformRevision))
        val observed = source.copy(displayName = "renamed.flac")
        val merged = mergeObservedRecording(rebuilt, observed, 20L)
        assertEquals(payload, merged.waveformData)
        assertEquals(rebuilt.waveformRevision, merged.waveformRevision)

        val target = movedTarget(source)
        val rebound = rebindRecordingWaveformCache(merged, target)
        assertEquals(payload, rebound.waveformData)
        assertEquals(recordingWaveformRevision(target), rebound.waveformRevision)
        assertTrue(isValidRecordingWaveformCache(rebound, rebound.waveformData, rebound.waveformRevision))
    }

    private fun recording(extension: String) = RecordingEntity(
        id = "old", displayName = "clip.$extension", mimeType = "audio/$extension",
        startedAtMillis = 1L, durationMillis = 2_000L, sizeBytes = 4_000L,
        codecSummary = extension.uppercase(), storageType = RecordingStorageType.FILE,
        directoryId = "old-dir", fileIdentity = "stat:old",
    )

    private fun movedTarget(source: RecordingEntity) = source.copy(
        id = "content://media/9", storageType = RecordingStorageType.MEDIASTORE,
        directoryId = MEDIA_STORE_DIRECTORY_ID, fileIdentity = "provider:MEDIASTORE:new",
    )

    private fun assertEmptyCache(recording: RecordingEntity) {
        assertEquals("", recording.waveformData)
        assertEquals("", recording.waveformRevision)
    }
}
