package app.smallthingz.reverb

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Process
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess

@RunWith(org.robolectric.RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [JournalHostIoShadow::class])
class JournalContextDurabilityTest {
    private val retentionBytes = "4e52545201000000010000003930000000000000b268de3a0000000031d4000000000000b0327976000000005d0a1d61"
        .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private val retention = RetentionConfiguration(RetentionMode.TIME, 12345L, 987654322L, 54321L, 1987654320L)

    @Test fun cleanupExcludesOnlySameFileAndReleasesAfterReadFailure() = fixture { context, root ->
        val directory = getSavedRecordingsDirectory(context).apply { check(mkdirs()) }
        fun target(dir: File, name: String): RecordingOutputTarget {
            val file = File(dir, name).apply { writeBytes(byteArrayOf(1, 2, 3)) }
            return RecordingOutputTarget(file.path, name, "audio/wav", RecordingStorageType.FILE,
                dir.path, 1L, file = file, staging = true)
        }
        val first = target(directory, "first.wav")
        val other = target(directory, "other.wav")
        val outside = target(root, "outside.wav")
        val proof = requireNotNull(readStableFileOutputFingerprint(requireNotNull(first.file)))
        val otherProof = requireNotNull(readStableFileOutputFingerprint(requireNotNull(other.file)))
        val outsideProof = requireNotNull(readStableFileOutputFingerprint(requireNotNull(outside.file)))
        val record = PendingOutputCleanupRecord(first.storageType, first.id, proof.digest.byteCount,
            proof.digest.sha256.toHexString(), proof.fileKey)
        val raw = encodePendingOutputCleanupRecord(record)
        val prefs = getRecorderPreferences(context)
        check(prefs.edit().putStringSet(PrefKey.PENDING_OUTPUT_CLEANUP, mutableSetOf(raw)).commit())
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val attempt = FutureTask { suppressAndDeleteOutputTarget(context, first, proof) }
        val worker = Thread(attempt)
        JournalHostIoShadow.beforeFstat = {
            if (Thread.currentThread() == worker) {
                entered.countDown()
                check(resume.await(15, TimeUnit.SECONDS))
                throw IOException("Interrupted read")
            }
        }
        worker.start()
        try {
            assertTrue(entered.await(15, TimeUnit.SECONDS))
            assertFalse(suppressAndDeleteOutputTarget(context, first, proof))
            retryPendingOutputCleanup(context)
            assertEquals(setOf(raw), prefs.requireDurableStringSet(PrefKey.PENDING_OUTPUT_CLEANUP))
            assertTrue(requireNotNull(first.file).exists())
            assertTrue(suppressAndDeleteOutputTarget(context, other, otherProof))
            assertFalse(requireNotNull(other.file).exists())
            assertFalse(suppressAndDeleteOutputTarget(context, outside, outsideProof))
            assertTrue(requireNotNull(outside.file).exists())
        } finally {
            resume.countDown()
            worker.join(15000)
            JournalHostIoShadow.beforeFstat = {}
        }
        assertFalse(attempt.get(1, TimeUnit.SECONDS))
        assertTrue(suppressAndDeleteOutputTarget(context, first, proof))
        assertFalse(requireNotNull(first.file).exists())
        assertTrue(pendingOutputCleanupIds(context).isEmpty())
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }

    @Test fun cleanupRevalidatesReplayAfterSnapshotAndCanRetireProvenAbsence() = fixture { context, root ->
        val directory = getSavedRecordingsDirectory(context).apply { check(mkdirs()) }
        val file = File(directory, "partial.wav").apply { writeBytes(byteArrayOf(9, 8, 7)) }
        val target = RecordingOutputTarget(file.path, "clip.wav", "audio/wav", RecordingStorageType.FILE,
            directory.path, 1L, file = file, staging = true)
        val proof = requireNotNull(readStableFileOutputFingerprint(file))
        val raw = encodePendingOutputCleanupRecord(PendingOutputCleanupRecord(
            target.storageType, target.id, proof.digest.byteCount, proof.digest.sha256.toHexString(), proof.fileKey))
        val prefs = getRecorderPreferences(context)
        fun install() = check(prefs.edit().putStringSet(PrefKey.PENDING_OUTPUT_CLEANUP, mutableSetOf(raw)).commit())
        install()
        var retired = false
        val stale = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getExternalFilesDir(type: String?): File {
                // Retire the selected row after the scan but before replay can own this ID.
                check(prefs.edit().remove(PrefKey.PENDING_OUTPUT_CLEANUP).commit())
                retired = true
                return root
            }
        }
        retryPendingOutputCleanup(stale)
        assertTrue(retired)
        assertArrayEquals(byteArrayOf(9, 8, 7), file.readBytes())
        install()
        check(file.delete())
        assertTrue(suppressAndDeleteOutputTarget(context, target, proof))
        assertTrue(pendingOutputCleanupIds(context).isEmpty())
    }

    @Test fun cleanupReplaysFailedClaimBarrierWithoutDeletingReusedPath() = fixture { context, _ ->
        val directory = getSavedRecordingsDirectory(context).apply { check(mkdirs()) }
        val original = byteArrayOf(1, 2, 3)
        val file = File(directory, "partial.wav").apply { writeBytes(original) }
        val target = RecordingOutputTarget(file.path, "clip.wav", "audio/wav", RecordingStorageType.FILE,
            directory.path, 1L, file = file, staging = true)
        val fingerprint = requireNotNull(readStableFileOutputFingerprint(file))
        assertTrue(putVerifiedExportStaging(context, target, fingerprint))

        JournalHostIoShadow.failDirectorySyncs = 1
        assertFalse(suppressAndDeleteOutputTarget(context, target, fingerprint))
        val prefs = getRecorderPreferences(context)
        assertTrue(prefs.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING).isEmpty())
        val raw = prefs.requireDurableStringSet(PrefKey.PENDING_OUTPUT_CLEANUP).single()
        val record = requireNotNull(decodePendingOutputCleanupRecord(raw))
        val claim = requireNotNull(deletionClaimFile(requireNotNull(pendingOutputCleanupFileIntent(record))))
        assertFalse(file.exists())
        assertArrayEquals(original, claim.readBytes())

        // A second direct cancellation sees no source, but the hidden claim still needs its owner.
        assertFalse(suppressAndDeleteOutputTarget(context, target, fingerprint))
        assertEquals(setOf(raw), prefs.requireDurableStringSet(PrefKey.PENDING_OUTPUT_CLEANUP))
        assertTrue(pendingOutputCleanupOwnsClaimPath(context, claim.absolutePath))
        assertArrayEquals(original, claim.readBytes())

        // Neither a second, legacy-token claim nor a different caller proof can erase the first.
        val legacy = outputCleanupClaimTokens(record).map {
            requireNotNull(deletionClaimFile(requireNotNull(pendingOutputCleanupFileIntent(record, it))))
        }.single { it != claim }
        legacy.writeBytes(byteArrayOf(9))
        assertFalse(suppressAndDeleteOutputTarget(context, target, fingerprint.copy(fileKey = "other")))
        assertEquals(setOf(raw), prefs.requireDurableStringSet(PrefKey.PENDING_OUTPUT_CLEANUP))
        assertArrayEquals(byteArrayOf(9), legacy.readBytes())
        check(legacy.delete())

        val replacement = byteArrayOf(3, 2, 1)
        file.writeBytes(replacement)
        retryPendingOutputCleanup(context)
        assertArrayEquals(replacement, file.readBytes())
        assertFalse(claim.exists())
        assertTrue(pendingOutputCleanupIds(context).isEmpty())
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }

    @Test fun cleanupKeepsBothProofsUntilAbsenceIsDurableAndNeverDeletesReusedBytes() = fixture { context, _ ->
        val root = getSavedRecordingsDirectory(context).apply { check(mkdirs()) }
        val file = File(root, "partial.wav").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val target = RecordingOutputTarget(file.path, "clip.wav", "audio/wav", RecordingStorageType.FILE,
            root.path, 1L, file = file, staging = true)
        val fingerprint = requireNotNull(readStableFileOutputFingerprint(file))
        assertTrue(putVerifiedExportStaging(context, target, fingerprint))
        val prefs = getRecorderPreferences(context)
        val staging = prefs.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING)
        assertTrue(staging.isNotEmpty())

        (context as IsolatedContext).preferences.failNextCommit = true
        assertFalse(suppressAndDeleteOutputTarget(context, target, fingerprint))
        assertNotNull(context.preferences.failedCommitValues)
        assertTrue(pendingOutputCleanupIds(context).isEmpty())
        assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())
        assertTrue(suppressFileOutputWithoutDeletion(context, target.id, fingerprint.digest))
        val replacement = byteArrayOf(3, 2, 1)
        file.writeBytes(replacement)
        assertFalse(suppressAndDeleteOutputTarget(context, target, fingerprint))
        assertArrayEquals(replacement, file.readBytes())

        check(file.delete())
        JournalHostIoShadow.failDirectorySyncs = 1
        assertFalse(suppressAndDeleteOutputTarget(context, target, fingerprint))
        assertEquals(staging, prefs.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING))
        assertEquals(setOf(target.id), pendingOutputCleanupIds(context))
        assertTrue(suppressAndDeleteOutputTarget(context, target, fingerprint))
        assertTrue(prefs.requireDurableStringSet(PrefKey.VERIFIED_EXPORT_STAGING).isEmpty())
        assertTrue(pendingOutputCleanupIds(context).isEmpty())
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }

    @Test fun actualKnownStopPublishesOnlyDisarmedSameSessionAfterDirectoryBarrier() = fixture { context, root ->
        val bytes = currentSession()
        val session = File(root, "recording-session.bin").apply { writeBytes(bytes) }
        val token = RecordingIncidentStore.beginKnownCaptureStop(context)
        assertTrue(token.armed)
        assertEquals(DeferredKnownCaptureStopResult.DURABLE,
            RecordingIncidentStore.completeKnownCaptureStop(context, token))
        val disarmed = bytes.copyOf().also { it[5] = 0 }
        assertArrayEquals(disarmed, session.readBytes())
        assertTrue(JournalHostIoShadow.directorySyncAttempts > 0)
        assertEquals(setOf("recording-session.bin"), root.list()!!.toSet())
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }

    @Test fun failedDisarmDirectoryBarrierUsesDurableAbsenceFallback() = fixture { context, root ->
        File(root, "recording-session.bin").writeBytes(currentSession())
        val token = RecordingIncidentStore.beginKnownCaptureStop(context)
        JournalHostIoShadow.failDirectorySyncs = 1
        assertEquals(DeferredKnownCaptureStopResult.DURABLE,
            RecordingIncidentStore.completeKnownCaptureStop(context, token))
        assertTrue(root.list()!!.isEmpty())
        assertTrue(JournalHostIoShadow.directorySyncAttempts >= 2)
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }

    @Test fun actualRetentionWriteAndReadBindPublishedBytesAndCloseEveryOwner() = fixture { context, root ->
        assertTrue(writeRetentionRecoveryConfiguration(context, retention))
        assertArrayEquals(retentionBytes, File(root, "retention-config.v1").readBytes())
        assertEquals(RetentionRecoveryRead(RetentionRecoveryReadState.VALID, retention), readRetentionRecovery(context))
        assertTrue(JournalHostIoShadow.directorySyncAttempts > 0)
        assertEquals(setOf("retention-config.v1"), root.list()!!.toSet())
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }

    @Test fun retentionPublicationRejectsAnEqualByteReplacement() = fixture { context, root ->
        var published: RetentionRecoveryPublication? = null
        assertTrue(writeRetentionRecoveryConfiguration(context, retention) { published = it })
        val publication = requireNotNull(published)
        assertTrue(readRetentionRecovery(context, publication).matchesPublication)

        val base = File(root, "retention-config.v1")
        val replacement = File(root, "replacement").apply { writeBytes(retentionBytes) }
        Files.move(replacement.toPath(), base.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)

        assertEquals(RetentionRecoveryRead(RetentionRecoveryReadState.VALID, retention),
            readRetentionRecovery(context, publication))
        assertArrayEquals(retentionBytes, base.readBytes())
        assertEquals(1, JournalHostIoShadow.directorySyncAttempts)
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }

    @Test fun retentionPublicationRejectsPendingAtomicFileStateEvenWhenBaseStillMatches() = fixture { context, root ->
        var published: RetentionRecoveryPublication? = null
        assertTrue(writeRetentionRecoveryConfiguration(context, retention) { published = it })
        val publication = requireNotNull(published)
        assertTrue(readRetentionRecovery(context, publication).matchesPublication)
        File(root, "retention-config.v1.new").writeBytes(retentionBytes)

        assertFalse(readRetentionRecovery(context, publication).matchesPublication)
        assertEquals(1, JournalHostIoShadow.directorySyncAttempts)
    }

    @Test fun settingsSaveBaselineRequiresEveryRetentionFieldBeforeOfferingReuse() = fixture { context, _ ->
        val configuration = defaultRetentionConfiguration()
        val preferences = getRecorderPreferences(context)
        assertTrue(restoreRetentionConfigurationToPreferences(preferences, configuration))
        assertTrue(writeRetentionRecoveryConfiguration(context, configuration))
        assertEquals(configuration, readRetentionSettingsBaseline(context).matchingConfiguration)

        assertTrue(preferences.edit().remove(PrefKey.ONE_SHOT_RETENTION_SECONDS).commit())
        val baseline = readRetentionSettingsBaseline(context)
        assertEquals(configuration, baseline.rollbackConfiguration)
        assertNull(baseline.matchingConfiguration)
    }

    @Test fun settingsSaveBaselineRejectsTwoValidButConflictingRetentionCopies() = fixture { context, _ ->
        val configuration = defaultRetentionConfiguration()
        assertTrue(restoreRetentionConfigurationToPreferences(getRecorderPreferences(context), configuration))
        assertTrue(writeRetentionRecoveryConfiguration(context, configuration.copy(oneShotSeconds = 0L)))

        val baseline = readRetentionSettingsBaseline(context)
        assertEquals(configuration, baseline.rollbackConfiguration)
        assertNull(baseline.matchingConfiguration)
    }

    @Test fun postPublicationRetentionBarrierFailureReportsFalseAndPreservesPublishedNewBytes() = fixture { context, root ->
        val file = File(root, "retention-config.v1").apply { writeBytes(retentionBytes) }
        JournalHostIoShadow.failDirectorySyncs = 1
        val changed = retention.copy(oneShotSeconds = 0)
        var published: RetentionRecoveryPublication? = null
        assertFalse(writeRetentionRecoveryConfiguration(context, changed) { published = it })
        assertNull(published)
        assertEquals(RetentionRecoveryRead(RetentionRecoveryReadState.VALID, changed), readRetentionRecovery(context))
        val expectedNewBytes = "4e52545201000000010000000000000000000000b268de3a0000000031d4000000000000b032797600000000e919cabd"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expectedNewBytes, file.readBytes())
        assertEquals(setOf("retention-config.v1"), root.list()!!.toSet())
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }

    @Test fun actualOnboardingFalseCommitRestoresRawPreferencesAndPublishedRecovery() = fixture { context, root ->
        val isolated = context as IsolatedContext
        seedMalformedPreferences(isolated)
        File(root, "retention-config.v1").writeBytes(retentionBytes)
        val before = isolated.preferences.all.toMap()
        isolated.preferences.failNextCommit = true
        assertFalse(finishOnboarding(context, false, true,
            OnboardingAudioSelection(false, false), OnboardingAudioSelection(false, false)))
        assertEquals(true, isolated.preferences.failedCommitValues!![PrefKey.ONBOARDING_SHOWN.name])
        assertEquals(before, isolated.preferences.all)
        assertArrayEquals(retentionBytes, File(root, "retention-config.v1").readBytes())
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }

    @Test fun actualOnboardingThrownCommitKeepsPrimaryAndRestoresBothDurableSides() = fixture { context, root ->
        val isolated = context as IsolatedContext
        seedMalformedPreferences(isolated)
        File(root, "retention-config.v1").writeBytes(retentionBytes)
        val before = isolated.preferences.all.toMap()
        val primary = IOException("preferences transport failed after process map update")
        isolated.preferences.throwNextCommit = primary
        val thrown = assertThrows(IOException::class.java) {
            finishOnboarding(context, false, true,
                OnboardingAudioSelection(false, false), OnboardingAudioSelection(false, false))
        }
        assertSame(primary, thrown)
        assertEquals(true, isolated.preferences.failedCommitValues!![PrefKey.ONBOARDING_SHOWN.name])
        assertEquals(before, isolated.preferences.all)
        assertArrayEquals(retentionBytes, File(root, "retention-config.v1").readBytes())
        assertEquals(0, JournalHostIoShadow.outstandingOwners)
    }

    private fun seedMalformedPreferences(context: IsolatedContext) {
        check(context.preferences.edit()
            .putString(PrefKey.ONBOARDING_SHOWN.name, "malformed-boolean")
            .putString(PrefKey.RETENTION_MODE.name, "malformed-mode")
            .putInt(PrefKey.RETENTION_CONFIG_DIGEST.name, 7)
            .putString("unrelated-key", "retained")
            .commit())
    }

    private fun currentSession(): ByteArray =
        "5249533103010000002a000000000000006400000000000000c80000000000000096000000000000000700000009"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray().also { bytes ->
                ByteBuffer.wrap(bytes).apply {
                    putInt(6, Process.myPid())
                    putLong(10, Process.getStartElapsedRealtime())
                }
            }

    private class CommitFaultPreferences(private val actual: SharedPreferences) : SharedPreferences by actual {
        var failNextCommit = false
        var throwNextCommit: IOException? = null
        var failedCommitValues: Map<String, *>? = null
        override fun edit(): SharedPreferences.Editor {
            val target = actual.edit()
            return object : SharedPreferences.Editor by target {
                override fun putString(key: String, value: String?): SharedPreferences.Editor { target.putString(key, value); return this }
                override fun putStringSet(key: String, value: MutableSet<String>?): SharedPreferences.Editor { target.putStringSet(key, value); return this }
                override fun putInt(key: String, value: Int): SharedPreferences.Editor { target.putInt(key, value); return this }
                override fun putLong(key: String, value: Long): SharedPreferences.Editor { target.putLong(key, value); return this }
                override fun putFloat(key: String, value: Float): SharedPreferences.Editor { target.putFloat(key, value); return this }
                override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor { target.putBoolean(key, value); return this }
                override fun remove(key: String): SharedPreferences.Editor { target.remove(key); return this }
                override fun clear(): SharedPreferences.Editor { target.clear(); return this }
                override fun commit(): Boolean {
                    val result = target.commit()
                    check(result)
                    val thrown = throwNextCommit
                    if (failNextCommit || thrown != null) {
                        failNextCommit = false
                        throwNextCommit = null
                        failedCommitValues = actual.all.toMap()
                        if (thrown != null) throw thrown
                        return false
                    }
                    return result
                }
            }
        }
    }

    private class IsolatedContext(base: Context, private val root: File, val preferences: CommitFaultPreferences) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getNoBackupFilesDir(): File = root
        override fun getFilesDir(): File = root
        override fun getExternalFilesDir(type: String?): File = root
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = preferences
    }

    private fun fixture(test: (Context, File) -> Unit) {
        val root = Files.createTempDirectory("journal-context-durability-").toFile()
        val base = RuntimeEnvironment.getApplication() as Context
        val preferenceName = "journal-fixture-${root.name}"
        val preferences = CommitFaultPreferences(base.getSharedPreferences(preferenceName, Context.MODE_PRIVATE))
        val previousPid = Process.myPid()
        val previousRoot = ServiceStateOsShadow.fixtureRoot
        var failure: Throwable? = null
        var ownsFixture = false
        fun record(error: Throwable) {
            val first = failure
            if (first == null) failure = error else if (first !== error) first.addSuppressed(error)
        }
        fun cleanup(action: () -> Unit) {
            try { action() } catch (error: Throwable) { record(error) }
        }
        try {
            check(previousRoot == null)
            JournalHostIoShadow.reset()
            ownsFixture = true
            ShadowProcess.setPid(4242)
            ServiceStateOsShadow.fixtureRoot = root.toPath()
            test(IsolatedContext(base, root, preferences), root)
        } catch (error: Throwable) { failure = error }
        finally {
            if (ownsFixture) cleanup { JournalHostIoShadow.finishFixture()?.let(::record) }
            cleanup { ServiceStateOsShadow.fixtureRoot = previousRoot }
            cleanup { ShadowProcess.setPid(previousPid) }
            if (failure == null) {
                cleanup { check(base.deleteSharedPreferences(preferenceName)) }
                cleanup { check(root.deleteRecursively()) }
            }
        }
        failure?.let { throw it }
    }
}
