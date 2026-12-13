package app.smallthingz.reverb

import android.app.Application
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real recovery/native-metadata cache population; no injected cached entries. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [JournalHostIoShadow::class])
class PersistentAudioChunkStoreCacheLifetimeTest {
    @Test
    fun lastUiOwnerDropsStartupOnlyHeadersWithoutChangingLivePcmOrReopen() = withFixture { f ->
        f.seed()
        val store = f.open()
        val service = ReverbService()
        val first = Any()
        val second = Any()
        val old = cache()
        val header = requireNotNull(cached(f.chunk(0)))
        service.setAppUiForeground(first, true)
        service.setAppUiForeground(second, true)
        listening(service, ready = true)
        service.setAppUiForeground(first, false)
        assertSame(header, cached(f.chunk(0)))
        service.setAppUiForeground(second, false)
        assertNotSame(old, cache())
        assertNull(cached(f.chunk(0)))
        assertNull(cached(f.chunk(1)))
        val generation = epoch()
        service.onUnbind(android.content.Intent())
        assertEquals(generation, epoch())

        val suffix = byteArrayOf(5, 7, 1, 3)
        assertEquals(suffix.size, store.append(suffix, 0, suffix.size))
        store.sealActiveChunk()
        val expected = f.parts[0] + f.parts[1] + suffix
        assertArrayEquals(expected, readPcm(store))
        assertNull(cached(f.chunk(0)))
        store.close()
        assertArrayEquals(expected, readPcm(f.open()))
        assertNotSame(header, requireNotNull(cached(f.chunk(0))))
    }

    @Test
    fun headlessAdmissionDropsLateRecoveryAfterEarlyTrimOnlyOnce() = withFixture { f ->
        f.seed()
        val service = ReverbService()
        listening(service, ready = false)
        PersistentAudioChunkStore.trimChunkHeaderCache()
        val store = f.open()
        service.onUnbind(android.content.Intent())
        assertNotNull(cached(f.chunk(0)))
        val admission = ReverbService::class.java.getDeclaredMethod("trimBackgroundCaptureHeaders")
            .apply { isAccessible = true }
        listening(service, ready = true)
        admission.invoke(service)
        assertNull(cached(f.chunk(0)))
        assertNull(cached(f.chunk(1)))
        val generation = epoch()
        admission.invoke(service)
        assertEquals(generation, epoch())
        assertArrayEquals(f.parts[0] + f.parts[1], readPcm(store))
    }

    private fun listening(service: ReverbService, ready: Boolean) {
        ReverbService::class.java.getDeclaredField("state").apply { isAccessible = true }
            .setInt(service, ReverbService.STATE_LISTENING)
        ReverbService::class.java.getDeclaredField("captureStoresReady").apply { isAccessible = true }
            .setBoolean(service, ready)
    }

    private fun epoch() = PersistentAudioChunkStore::class.java.getDeclaredField("chunkHeaderCacheEpoch")
        .apply { isAccessible = true }.getLong(null)

    @Test
    fun recoveredClearEvictsOnlyRetiredHeaderAndReopenReusesSurvivor() = withFixture { f ->
        f.seed()
        val store = f.open()
        val retired = requireNotNull(cached(f.chunk(0)))
        val survivor = requireNotNull(cached(f.chunk(1)))
        assertNotSame(retired, survivor)
        assertFalse(store.clearOneChunk().complete)
        assertFalse(f.chunk(0).exists())
        assertFalse(f.marker(0).exists())
        assertNull("Completed Clear retained the removed chunk's header", cached(f.chunk(0)))
        assertSame("Clear must keep the unrelated live header", survivor, cached(f.chunk(1)))
        assertArrayEquals(f.parts[1], readPcm(store))
        store.close()

        val reopened = f.open()
        assertSame("Unchanged surviving file must reuse its cached header on reopen", survivor, cached(f.chunk(1)))
        assertArrayEquals(f.parts[1], readPcm(reopened))
        assertNull(cached(f.chunk(0)))
    }

    @Test
    fun failedChunkUnlinkBarrierPreservesRetirementAuthorityUntilRetry() = withFixture { f ->
        f.seed()
        val store = f.open()
        assertNotNull(cached(f.chunk(0)))
        val survivor = requireNotNull(cached(f.chunk(1)))
        f.failUnlinkBarrier = true
        assertFalse(store.clearOneChunk().complete)
        assertEquals("Must reach the post-unlink directory barrier", 1, f.failedBarriers)
        assertFalse(f.chunk(0).exists())
        assertTrue(f.marker(0).exists())
        assertTrue(f.claims().isEmpty())
        // Cache-only eviction before a mutation is safe even if its durability barrier fails.
        // The tombstone/pending-claim owner, not this derived cache, must remain retryable.
        assertSame(survivor, cached(f.chunk(1)))
        assertArrayEquals(f.parts[1], readPcm(store))

        f.failUnlinkBarrier = false
        assertTrue(store.performRetentionMaintenanceStep().progressed)
        assertFalse(f.marker(0).exists())
        assertNull("Missing-claim retry must retire the numeric cache key", cached(f.chunk(0)))
        assertSame(survivor, cached(f.chunk(1)))
        assertArrayEquals(f.parts[1], readPcm(store))
    }

    @Test
    fun eagerRecoveryRetirementEvictsNumericHeaderAndPreservesLiveCache() = withFixture { f ->
        f.seed()
        val previous = f.retireFirstWithAbandonedLease()
        val survivor = requireNotNull(cached(f.chunk(1)))
        assertNotNull(cached(f.chunk(0)))
        assertTrue(f.chunk(0).exists())
        assertTrue(f.marker(0).exists())

        val recovered = f.open(deferred = false)
        assertFalse(f.chunk(0).exists())
        assertFalse(f.marker(0).exists())
        assertNull("Batched startup retirement retained the numeric header", cached(f.chunk(0)))
        assertSame(survivor, cached(f.chunk(1)))
        assertArrayEquals(f.parts[1], readPcm(recovered))
        recovered.close()
        // The prior lease models process-death ownership and cannot mutate during recovery.
        previous.close()
    }

    @Test
    fun recoveredHiddenClaimEvictsClaimAndNumericHeadersAfterRetirement() = withFixture { f ->
        f.seed()
        val previous = f.retireFirstWithAbandonedLease()
        val survivor = requireNotNull(cached(f.chunk(1)))
        val claim = File(f.chunk(0).parentFile, ".reverb-retired-delete-${UUID.randomUUID()}.pending")
        Files.move(f.chunk(0).toPath(), claim.toPath())
        forceRecordingDirectoryDurable(claim.parentFile)

        val recovered = f.open()
        assertTrue(claim.exists())
        assertTrue(f.marker(0).exists())
        assertNotNull("Recovery must populate the actual hidden-claim cache key", cached(claim))
        assertNotNull(cached(f.chunk(0)))
        assertTrue(recovered.performRetentionMaintenanceStep().progressed)
        assertFalse(claim.exists())
        assertFalse(f.marker(0).exists())
        assertNull("Recovered claim retained its parsed header", cached(claim))
        assertNull("Recovered claim retirement retained its old numeric key", cached(f.chunk(0)))
        assertSame(survivor, cached(f.chunk(1)))
        assertArrayEquals(f.parts[1], readPcm(recovered))
        recovered.close()
        previous.close()
    }

    @Test
    fun pressureDropsDerivedHeadersWithoutRevokingExistingRangeOrFutureRecovery() = withFixture { f ->
        f.seed()
        val before = f.open()
        val first = requireNotNull(cached(f.chunk(0)))
        val second = requireNotNull(cached(f.chunk(1)))
        PersistentAudioChunkStore.trimChunkHeaderCache()
        assertNull(cached(f.chunk(0)))
        assertNull(cached(f.chunk(1)))
        assertArrayEquals(f.parts[0] + f.parts[1], readPcm(before))
        before.close()

        val after = f.open()
        assertNotSame(first, requireNotNull(cached(f.chunk(0))))
        assertNotSame(second, requireNotNull(cached(f.chunk(1))))
        assertArrayEquals(f.parts[0] + f.parts[1], readPcm(after))
    }

    private class Fixture(val root: File) {
        val stores = mutableListOf<PersistentAudioChunkStore>()
        val leases = mutableListOf<PersistentAudioChunkStore.RangeLease>()
        val parts = List(2) { part -> ByteArray(512) { (it * 29 + part * 53).toByte() } }
        var failUnlinkBarrier = false
        var failedBarriers = 0

        fun chunk(id: Int) = File(root, "$BUFFER_CHUNKS_FOLDER_NAME/$id")
        fun marker(id: Int) = File(root, "retired/$id")
        fun claims(): List<File> = requireNotNull(chunk(0).parentFile.listFiles()).filter {
            it.name.startsWith(".reverb-retired-delete-") && it.name.endsWith(".pending")
        }

        fun open(deferred: Boolean = true): PersistentAudioChunkStore {
            val store = PersistentAudioChunkStore(root, directorySync = { directory ->
                if (failUnlinkBarrier && directory == chunk(0).parentFile &&
                    !chunk(0).exists() && claims().isEmpty()) {
                    failedBarriers++
                    throw IOException("Injected post-unlink directory barrier failure")
                }
                forceRecordingDirectoryDurable(directory)
            }).also(stores::add)
            store.configure(RetentionMode.SIZE, 65_536L, 8_000, 1, PcmSampleFormat.PCM_16,
                deferRetentionCleanup = deferred)
            return store
        }

        fun seed() {
            open().use { store ->
                parts.forEach { pcm ->
                    assertEquals(pcm.size, store.append(pcm, 0, pcm.size))
                    store.sealActiveChunk()
                }
            }
            assertNull("Fresh capture must not masquerade as cached recovery", cached(chunk(0)))
            assertNull(cached(chunk(1)))
        }

        fun retireFirstWithAbandonedLease(): PersistentAudioChunkStore.RangeLease {
            val store = open()
            val lease = requireNotNull(store.acquireRange(0.0, parts[0].size / 16_000.0)).also(leases::add)
            assertFalse(store.clearOneChunk().complete)
            store.close()
            assertTrue(chunk(0).exists())
            assertTrue(marker(0).exists())
            return lease
        }
    }

    private fun withFixture(body: (Fixture) -> Unit) {
        check(ServiceStateOsShadow.fixtureRoot == null) { "Prior OS fixture still owns its root" }
        JournalHostIoShadow.reset()
        val app = RuntimeEnvironment.getApplication()
        val root = Files.createTempDirectory(app.cacheDir.toPath(), "header-cache-lifetime-").toFile()
        val fixture = Fixture(root)
        var failure: Throwable? = null
        var cleanupFailed = false
        fun cleanup(action: () -> Unit) {
            try { action() } catch (error: Throwable) {
                cleanupFailed = true
                val first = failure
                if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
            }
        }
        ServiceStateOsShadow.fixtureRoot = root.toPath().toAbsolutePath().normalize()
        try { body(fixture) } catch (error: Throwable) { failure = error }
        finally {
            fixture.failUnlinkBarrier = false
            // The recovered store finishes before the abandoned prior-process lease is released.
            fixture.stores.asReversed().forEach { store -> cleanup { store.close() } }
            fixture.leases.asReversed().forEach { lease -> cleanup { lease.close() } }
            cleanup { JournalHostIoShadow.finishFixture()?.let { throw it } }
            if (!cleanupFailed) {
                // Test-only singleton hygiene, scoped to this fixture's unique paths. This runs
                // after all assertions/owners; it cannot turn stale-cache assertions green.
                synchronized(cache()) {
                    cache().keys.removeAll { File(it).toPath().startsWith(root.toPath()) }
                }
                ServiceStateOsShadow.fixtureRoot = null
                if (failure == null) cleanup { check(root.deleteRecursively()) }
            }
        }
        failure?.let { throw it }
    }

    private companion object {
        @Suppress("UNCHECKED_CAST")
        fun cache(): MutableMap<String, Any> = PersistentAudioChunkStore::class.java
            .getDeclaredField("chunkHeaderCache").apply { isAccessible = true }
            .get(null) as MutableMap<String, Any>

        fun cached(file: File): Any? = synchronized(cache()) { cache()[file.absolutePath] }

        fun readPcm(store: PersistentAudioChunkStore): ByteArray = ByteArrayOutputStream().also { output ->
            requireNotNull(store.acquireRange(0.0, store.durationSeconds())).use { lease ->
                lease.readNormalized(8_000, 1, PcmSampleFormat.PCM_16) { bytes, offset, count ->
                    output.write(bytes, offset, count)
                    count
                }
            }
        }.toByteArray()
    }
}
