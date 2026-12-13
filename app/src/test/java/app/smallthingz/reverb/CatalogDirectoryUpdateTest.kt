package app.smallthingz.reverb

import org.junit.Assert.*
import org.junit.Test

class CatalogDirectoryUpdateTest {
    private fun row(id: String) = RecordingEntity(id, "$id.wav", "audio/wav", 11, 500, 2048, "PCM",
        RecordingStorageType.FILE, "/managed", "stat:1:2:3:4:5", createdAtMillis = 13)

    @Test fun unchangedScansKeepTheSameImmutableEntityButDoNotTrustItsWaveform() {
        val existing = row("a")
        assertSame(existing, mergeObservedRecording(existing, existing, 50))
        val valid = existing.copy(
            waveformRevision = recordingWaveformRevision(existing),
            waveformData = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.5f }))
        assertSame(valid, mergeObservedRecording(valid, valid, 50))
        for (bad in listOf(valid.copy(waveformData = ""), valid.copy(waveformRevision = ""),
            valid.copy(waveformData = "broken"), valid.copy(waveformRevision = "stale"))) {
            assertEquals(existing, mergeObservedRecording(bad, bad, 50))
        }
        val missing = existing.copy(missingSinceMillis = 33)
        assertEquals(existing.copy(lastSeenAtMillis = 50), mergeObservedRecording(missing, missing, 50))
    }

    @Test fun everyDuplicateSeesTheOriginalRowAndProbesFollowCatalogOrderWithoutHiddenSources() {
        val old = listOf("z", "b", "a", "x", "c").map(::row)
        val known = old.associateByTo(HashMap()) { it.id }
        val scanned = listOf(row("a").copy(displayName = "new.wav"),
            row("a").copy(fileIdentity = "", sizeBytes = 0), row("d"), row("b"))
        val trace = ArrayList<String>()
        val updates = catalogDirectoryUpdates(known, old, scanned, setOf("x"), 70,
            onObserved = { trace += "seen:${it.id}" },
            onGap = { trace += "probe:${it.id}"; markRecordingMissing(it, 70) })
        assertEquals(listOf("seen:a", "seen:d", "seen:b", "probe:z", "probe:c"), trace)
        assertEquals(listOf(scanned[0], scanned[2].copy(lastSeenAtMillis = 70),
            row("z").copy(missingSinceMillis = 70), row("c").copy(missingSinceMillis = 70)), updates)
    }

    @Test fun firstMissIsStableAndOnlyAConfirmedReappearanceReplacesLastSeen() {
        val original = row("a")
        val missing = markRecordingMissing(original, 500)
        assertSame(missing, markRecordingMissing(missing, 999))
        assertEquals(original.copy(lastSeenAtMillis = 700), markRecordingPresent(missing, 700))
        assertSame(original, markRecordingPresent(original, 800))
    }
}
