package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class CatalogRelationshipTest {
    private val row = RecordingEntity("/managed/a.wav", "a.wav", "audio/wav", 1L, 280L, 12000L, "PCM",
        RecordingStorageType.FILE, "/managed", "stat:1:2:3:4:0", createdAtMillis = 4L, lastSeenAtMillis = 7L)

    @Test fun onlyLiteralUnknownBirthAndExactStatFieldsAllowMigration() {
        val legacy = "stat:1:2:3:4:77"
        for (candidate in listOf("stat:1:2:3:4:00", "stat:1:2:3:4:+0", "stat:01:2:3:4:0",
            "stat:1:2:3:4:0:", "stat:1:2:3:4:０", "stat:1:2:3:4:5")) {
            assertFalse(recordingFileCatalogIdentityMatches(legacy, candidate))
        }
        for (device in listOf("١", "+１", "-2", Long.MIN_VALUE.toString())) {
            assertTrue(recordingFileCatalogIdentityMatches("stat:$device:2:3:4:0", "stat:$device:2:3:4:5"))
        }
        for (device in listOf("", "a", "9223372036854775808", "١a")) {
            assertFalse(recordingFileCatalogIdentityMatches("stat:$device:2:3:4:0", "stat:$device:2:3:4:5"))
        }
        assertTrue(recordingFileCatalogIdentityMatches("opaque", "opaque"))
        assertFalse(recordingFileCatalogIdentityMatches("  ", "  "))
    }

    @Test fun providerEvidenceLossMayRepairMetadataButCannotAuthorizeASelectionOrCache() {
        val old = row.copy(storageType = RecordingStorageType.DOCUMENT, fileIdentity = "provider:2:ZG9j:12000:300")
        val current = old.copy(fileIdentity = "", sizeBytes = 0, durationMillis = -1, mimeType = "", codecSummary = "",
            createdAtMillis = 300, lastSeenAtMillis = 400)
        assertFalse(sameRecordingActionTarget(old, current))
        assertFalse(observedRecordingIsSameAsset(old, current))
        assertEquals(old, mergeObservedRecording(old, current, 600))
        val replacement = current.copy(fileIdentity = "provider:2:ZG9j:12000:301")
        val merged = mergeObservedRecording(old, replacement, 600)
        assertEquals(300L, merged.createdAtMillis)
        assertEquals(600L, merged.lastSeenAtMillis)
        assertEquals(0L, merged.sizeBytes)
        assertEquals(0L, merged.durationMillis)
    }

    @Test fun healthyScanDoesNotReplaceTimestampOrAcceptUnverifiedWaveform() {
        val data = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.25f })
        val healthy = row.copy(waveformData = data, waveformRevision = recordingWaveformRevision(row))
        assertEquals(healthy, mergeObservedRecording(healthy, row, 1000))
        assertEquals(row, mergeObservedRecording(healthy.copy(waveformData = "stale"), row, 1000))
        assertEquals("", mergeObservedRecording(healthy, row.copy(sizeBytes = 450), 1000).waveformData)
        assertEquals("", mergeObservedRecording(null, healthy, 1000).waveformData)
        assertEquals(1000L, mergeObservedRecording(healthy.copy(missingSinceMillis = 120), row, 1000).lastSeenAtMillis)
        assertEquals("", mergeObservedRecording(healthy, row.copy(id = "replacement"), 1000).waveformData)
    }
}
