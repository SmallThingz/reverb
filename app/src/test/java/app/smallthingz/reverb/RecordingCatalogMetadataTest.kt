package app.smallthingz.reverb

import android.app.Application
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RecordingCatalogMetadataTest {
    @Test
    fun thousandRowMetadataReadPreservesOrderingAndStoredWaveforms() = runBlocking {
        val dao = RecordingDatabase.getInstance(RuntimeEnvironment.getApplication()).recordingDao()
        val waveform = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS) { 0.5f })
        val rows = (1000 downTo 1).map { index ->
            val row = RecordingEntity("content://media/external/audio/media/$index", "$index.wav", "audio/wav",
                index.toLong(), 1000, 16000, "PCM", RecordingStorageType.MEDIASTORE,
                MEDIA_STORE_DIRECTORY_ID, "identity-$index", createdAtMillis = index.toLong())
            row.copy(waveformData = waveform, waveformRevision = recordingWaveformRevision(row))
        }
        try {
            dao.applyChanges(rows, emptyList())
            val metadata = dao.listMetadata()
            assertEquals(rows.map { it.copy(waveformData = "", waveformRevision = "") }, metadata)
            val full = dao.listAll()
            assertEquals(rows, full)
            assertEquals(683_000, full.sumOf { it.waveformData.length })
            val target = metadata.first()
            val replacement = encodeRecordingWaveform(FloatArray(RANGE_WAVEFORM_DETAIL_BUCKETS))
            val revision = recordingWaveformRevision(target)
            assertFalse(dao.updateWaveformCache(target.copy(fileIdentity = "stale"), replacement, revision))
            assertTrue(dao.updateWaveformCache(target, replacement, revision))
            assertEquals(target.copy(waveformData = replacement, waveformRevision = revision), dao.findById(target.id))
        } finally {
            dao.applyChanges(emptyList(), rows.map { it.id })
        }
    }
}
