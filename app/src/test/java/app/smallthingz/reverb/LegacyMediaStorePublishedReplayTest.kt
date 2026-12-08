package app.smallthingz.reverb

import app.smallthingz.nativecomponents.reverb.closePreservingPrimaryFailure
import android.app.Application
import android.content.ContentProvider
import android.content.Context
import android.content.pm.ProviderInfo
import android.net.Uri
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [JournalHostIoShadow::class])
class LegacyMediaStorePublishedReplayTest {
    @Test fun unchangedLegacyDatePublishedSaveCompletesAndReleasesPins() =
        replay(generation = null, alterPayload = false)

    @Test fun differentBytesAtSameLegacyDateRetainPublishedSaveAndPins() =
        replay(generation = null, alterPayload = true)

    @Test fun unchangedLegacyGenerationPublishedSaveCompletesAndReleasesPins() =
        replay(generation = 100_000L, alterPayload = false)

    private fun replay(generation: Long?, alterPayload: Boolean) =
        DurableSaveCoordinatorAdmissionTest().withFixture { context, root, store, pcm ->
            val uri = Uri.parse("content://media/external/audio/media/41")
            val wav = PcmSampleFormat.PCM_16.wavEncoding.header(8000, 1, pcm.size.toLong()) + pcm
            val payload = File(root, "published.wav").apply { writeBytes(wav) }
            val type = RecordingStorageType.MEDIASTORE
            // Both inputs produced this exact five-field wire format before the upgrade.
            // In the date case the provider returns SQL NULL for generation and date=100s.
            val encodedUri = Base64.getUrlEncoder().withoutPadding().encodeToString(uri.toString().toByteArray())
            val legacy = "provider:${type.storageCode.toInt()}:$encodedUri:${wav.size}:100000"
            val proof = StableOutputFingerprint(sha256(wav.inputStream()), null, legacy)
            val target = RecordingOutputTarget(uri.toString(), "clip.wav", "audio/wav", type,
                MEDIA_STORE_DIRECTORY_ID, 1L, uri = uri, staging = false, publishedIdentity = legacy)
            val provider = CatalogRowProvider()
            provider.attachInfo(context, ProviderInfo().apply { authority = "media" })
            @Suppress("UNCHECKED_CAST")
            val registry = ShadowContentResolver::class.java.getDeclaredField("providers")
                .apply { isAccessible = true }.get(null) as MutableMap<String, ContentProvider>
            val previousProvider = registry["media"]
            val ownsDatabase = RecordingDatabase::class.java.getDeclaredField("instance")
                .apply { isAccessible = true }.get(null) == null
            val dao = RecordingDatabase.getInstance(context).recordingDao()
            check(runBlocking { dao.findById(target.id) } == null)
            val journal = DurableSaveJournal(durableSaveJournalRoot(context))
            var jobId: String? = null
            var failure: Throwable? = null
            try {
                ShadowContentResolver.registerProviderInternal("media", provider)
                CatalogRowProvider.reset()
                CatalogRowProvider.values = arrayOf("clip.wav", wav.size.toLong(), 100L, generation, "Music/Reverb/", 0)
                CatalogRowProvider.descriptorSource = payload
                fun coordinator() = DurableSaveCoordinator::class.java.getDeclaredConstructor(Context::class.java)
                    .apply { isAccessible = true }.newInstance(context)
                val request = DurableSaveRequest("clip", MEDIA_STORE_DIRECTORY_ID, ExportFormat.WAV,
                    ExportCodec.PCM_16, 8000, 1, PcmSampleFormat.PCM_16, 5)
                val id = checkNotNull(store.acquireRange(0.0, store.durationSeconds())).use {
                    coordinator().admit(it, request).id
                }
                jobId = id
                val queued = journal.read(id)
                journal.write(queued.copy(stage = DurableSaveStage.PUBLISHED, output = target,
                    fingerprint = proof, materializedDurationMillis = pcm.size * 1000L / 16000L))
                val prefs = getRecorderPreferences(context)
                val originalMarkers = prefs.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING)
                assertTrue(putVerifiedExportStaging(context, target.copy(staging = true), proof, id))
                val markers = prefs.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING)
                val expectedBytes = wav.copyOf()
                if (alterPayload) {
                    expectedBytes[expectedBytes.lastIndex] = (expectedBytes.last().toInt() xor 1).toByte()
                    payload.writeBytes(expectedBytes)
                }
                val recovered = coordinator()
                assertEquals(id, recovered.recover().single().id)
                val persisted = journal.read(id)
                assertEquals(DurableSaveStage.PUBLISHED, persisted.stage)
                assertEquals(legacy, persisted.fingerprint?.providerIdentity)
                val pins = persisted.source.objects.map { File(it.sourcePath) }
                assertTrue(pins.isNotEmpty() && pins.all(DurablePcmPins::isProtected))
                val opensBeforeReplay = CatalogRowProvider.openCalls
                if (alterPayload) {
                    assertThrows(IOException::class.java) {
                        recovered.materialize(id, onReady = { fail("Changed payload reached success") }, checkActive = {})
                    }
                    val retained = journal.read(id)
                    assertEquals(DurableSaveStage.PUBLISHED, retained.stage)
                    assertEquals(legacy, retained.output?.publishedIdentity)
                    assertEquals(legacy, retained.fingerprint?.providerIdentity)
                    assertNull(runBlocking { dao.findById(target.id) })
                    assertTrue(retained.error.isNotBlank())
                    assertArrayEquals(proof.digest.sha256, checkNotNull(retained.fingerprint).digest.sha256)
                    assertEquals(1, recovered.pendingCount())
                    assertTrue(pins.all(DurablePcmPins::isProtected))
                    assertEquals(markers, prefs.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING))
                } else {
                    val result = recovered.materialize(id, checkActive = {})
                    assertEquals(target.id, result.id)
                    assertEquals(result, runBlocking { dao.findById(target.id) })
                    assertFalse(journal.directory(id).exists())
                    assertTrue(pins.none(DurablePcmPins::isProtected))
                    assertEquals(0, recovered.pendingCount())
                    assertEquals(originalMarkers, prefs.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING))
                    DurableSaveJobs.acknowledgePublished(mapOf(result.id to result.fileIdentity))
                }
                assertTrue("Replay must reopen the published payload", CatalogRowProvider.openCalls > opensBeforeReplay)
                assertEquals(0, CatalogRowProvider.mutationCalls)
                assertArrayEquals(expectedBytes, payload.readBytes())
            } catch (error: Throwable) {
                failure = error
            } finally {
                jobId?.let { id ->
                    failure = closePreservingPrimaryFailure(failure) {
                        if (journal.directory(id).exists()) {
                            val cancelled = journal.read(id).copy(
                                stage = DurableSaveStage.CANCELLED, output = null, fingerprint = null,
                            )
                            journal.write(cancelled)
                            journal.retire(cancelled)
                        }
                    }
                    failure = closePreservingPrimaryFailure(failure) {
                        check(removeVerifiedExportStagingForJob(context, id, type, proof))
                        DurableSaveJobs.state.value.singleOrNull { it.id == id }?.let {
                            DurableSaveJobs.publish(it.copy(publishedRecordingId = null, publishedRecordingIdentity = null))
                            DurableSaveJobs.remove(id)
                        }
                    }
                }
                failure = closePreservingPrimaryFailure(failure) { runBlocking { dao.deleteById(target.id) } }
                failure = closePreservingPrimaryFailure(failure) { if (ownsDatabase) RecordingDatabase.resetAfterCorruption() }
                failure = closePreservingPrimaryFailure(failure) {
                    CatalogRowProvider.reset()
                    if (previousProvider == null) registry.remove("media") else registry["media"] = previousProvider
                }
            }
            failure?.let { throw it }
            Unit
        }
}
